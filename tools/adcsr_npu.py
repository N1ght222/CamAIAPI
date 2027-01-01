"""Заранее компилирует AdcSR под Hexagon v73 (Snapdragon 8 Gen 2) прямо на Linux-сервере."""
import glob
import hashlib
import json
import os
import sys
import time
import urllib.request

import numpy as np
import onnx
import onnxruntime as ort
import onnxruntime_qnn as qnn_ep

URL = "https://huggingface.co/skillsafe-ai/adcsr-x4-onnx-webgpu/resolve/main/adcsr_x4_mixed.onnx"
SHA256 = "51e1f862b793e43f094ba9b980127635b41a1069b7fd981bd0f465367688eb40"
MODEL = "adcsr.onnx"
PROVIDER = "QNNExecutionProvider"
PARTS = 4  # одним куском в гигабайт модель не помещается в память NPU


def say(text):
    print(f"\n=== {text}", flush=True)


def download():
    say("Скачиваю модель (914 МБ)")
    if not os.path.exists(MODEL):
        urllib.request.urlretrieve(URL, MODEL)
    digest = hashlib.sha256()
    with open(MODEL, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    if digest.hexdigest() != SHA256:
        sys.exit("Файл модели повреждён")


def split():
    """Режет граф на PARTS частей с примерно равными весами там, где между ними меньше всего тензоров."""
    model = onnx.load(MODEL)
    inferred = onnx.shape_inference.infer_shapes(model)
    kinds = {v.name: v.type.tensor_type.elem_type for v in inferred.graph.value_info}
    del inferred
    graph = model.graph
    weights = {t.name: t for t in graph.initializer}
    constants = {n.output[0]: n for n in graph.node if n.op_type == "Constant"}
    nodes = [n for n in graph.node if n.op_type != "Constant"]
    feeds = [i for i in graph.input if i.name not in weights]
    results = [o.name for o in graph.output]

    cost, seen, last_use = [], set(), {}
    for i, node in enumerate(nodes):
        size = 0
        for name in node.input:
            last_use[name] = i
            if name not in seen:
                seen.add(name)
                if name in weights:
                    size += weights[name].ByteSize()
                elif name in constants:
                    size += constants[name].ByteSize()
        cost.append(size)
    for name in results:
        last_use[name] = len(nodes)

    # live[c] — что надо передать, если резать перед узлом c
    live, current = [], set()
    for i, node in enumerate(nodes):
        live.append(sorted(current))
        current.update(o for o in node.output if o in last_use)
        current = {name for name in current if last_use[name] > i}

    allowed = {0, onnx.TensorProto.FLOAT, onnx.TensorProto.FLOAT16}
    total, before = sum(cost), np.cumsum([0] + cost)
    cuts = [0]
    for k in range(1, PARTS):
        target = total * k / PARTS
        found = [c for c in range(cuts[-1] + 1, len(nodes))
                 if abs(before[c] - target) < total / PARTS / 3
                 and all(kinds.get(name, 0) in allowed for name in live[c])]
        if not found:
            sys.exit(f"Не нашёл, где разрезать модель (часть {k}): пришли этот лог")
        cuts.append(min(found, key=lambda c: (len(live[c]), abs(before[c] - target))))
    cuts.append(len(nodes))

    # пробный прогон: настоящие типы и размеры тензоров на стыках и эталонный ответ
    border = sorted({name for c in cuts[1:-1] for name in live[c]})
    probe = onnx.ModelProto()
    probe.CopyFrom(model)
    probe.graph.output.extend(onnx.ValueInfoProto(name=name) for name in border)
    onnx.save(probe, "probe.onnx")
    del probe
    shape = [d.dim_value for d in feeds[0].type.tensor_type.shape.dim]
    image = np.random.default_rng(0).uniform(-1, 1, shape).astype(np.float32)
    session = ort.InferenceSession("probe.onnx", providers=["CPUExecutionProvider"])
    names = [o.name for o in session.get_outputs()]
    values = dict(zip(names, session.run(names, {feeds[0].name: image})))
    del session
    os.remove("probe.onnx")

    def info(name):
        kind = onnx.helper.np_dtype_to_tensor_dtype(values[name].dtype)
        return onnx.helper.make_tensor_value_info(name, kind, values[name].shape)

    os.makedirs("parts", exist_ok=True)
    paths = []
    for k in range(PARTS):
        body = nodes[cuts[k]:cuts[k + 1]]
        used = {name for n in body for name in n.input}
        made = {name for n in body for name in n.output}
        inputs = [f for f in feeds if f.name in used]
        inputs += [info(name) for name in live[cuts[k]] if name in used] if k else []
        later = live[cuts[k + 1]] if k < PARTS - 1 else results
        outputs = [info(name) for name in later if name in made]
        # то, что проходит часть насквозь, приложение берёт по имени, передавать не нужно
        part = onnx.helper.make_model(
            onnx.helper.make_graph(
                [constants[name] for name in used if name in constants] + body, f"part{k}", inputs, outputs,
                initializer=[weights[name] for name in used if name in weights]),
            opset_imports=model.opset_import, functions=model.functions)
        part.ir_version = model.ir_version
        paths.append(f"parts/part{k}.onnx")
        onnx.save(part, paths[-1])
        print(f"часть {k}: {os.path.getsize(paths[-1]) / 1e6:.0f} МБ, входов {len(inputs)}, выходов {len(outputs)}")

    say("Проверяю, что части вместе дают тот же ответ")
    have = {feeds[0].name: image}
    for path in paths:
        session = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
        names = [o.name for o in session.get_outputs()]
        have.update(zip(names, session.run(names, {i.name: have[i.name] for i in session.get_inputs()})))
    difference = float(np.abs(have[results[0]] - values[results[0]]).max())
    print("наибольшее расхождение:", difference)
    if not difference < 0.02:
        sys.exit("Части считают не так, как целая модель: пришли этот лог")
    return paths


def compile_model(devices, strict, source, result):
    options = ort.SessionOptions()
    options.log_severity_level = 2
    options.add_session_config_entry("ep.context_enable", "1")
    options.add_session_config_entry("ep.context_file_path", result)
    options.add_session_config_entry("ep.context_embed_mode", "0")
    if strict:  # все операции обязаны уйти на NPU
        options.add_session_config_entry("session.disable_cpu_ep_fallback", "1")
    options.add_provider_for_devices(devices, {
        "backend_path": qnn_ep.get_qnn_htp_path(),
        "soc_model": "43",  # SM8550
        "htp_arch": "73",
        "htp_performance_mode": "burst",
        "htp_graph_finalization_optimization_mode": "3",
        "fp16_clamp_overflow": "1",  # иначе эта модель в FP16 может выдавать NaN
        "enable_htp_prepare_only": "1",
        "enable_framework_op_trace": "1",
        "framework_op_trace_dir": "out",
    })
    started = time.time()
    ort.InferenceSession(source, sess_options=options)
    print(f"Скомпилировано за {time.time() - started:.0f} с")


def report():
    say("Что получилось")
    for path in sorted(glob.glob("out/*")):
        print(f"{path}: {os.path.getsize(path) / 1e6:.1f} МБ")
    for path in glob.glob("out/*op_trace*.json"):
        with open(path) as f:
            trace = json.load(f)
        print("сводка:", json.dumps(trace.get("summary"), ensure_ascii=False))
        print("не поддержано NPU:", json.dumps(trace.get("unsupported_nodes"), ensure_ascii=False)[:3000])


def main():
    download()
    print("onnxruntime", ort.__version__, "| onnxruntime-qnn", qnn_ep.__version__)
    ort.register_execution_provider_library(PROVIDER, qnn_ep.get_library_path())
    found = [d for d in ort.get_ep_devices() if d.ep_name == PROVIDER]
    if not found:
        sys.exit("QNN не нашёл ни одного устройства для компиляции")
    devices = found[:1]
    os.makedirs("out", exist_ok=True)

    say("Режу модель на части")
    for k, source in enumerate(split()):
        result = f"out/adcsr_part{k}.onnx"
        say(f"Компиляция части {k} под NPU")
        try:
            compile_model(devices, True, source, result)
        except Exception as error:
            print("Целиком на NPU не вышло:", str(error)[:3000])
            say("Пробую с частью операций на процессоре")
            compile_model(devices, False, source, result)
        if not os.path.exists(result):
            sys.exit("Модель не скомпилировалась: пришли этот лог")
    report()
    say("ИТОГ")
    print("Модель готова")


if __name__ == "__main__":
    main()
