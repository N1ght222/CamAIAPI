"""Заранее компилирует AdcSR под Hexagon v73 (Snapdragon 8 Gen 2) прямо на Linux-сервере."""
import glob
import hashlib
import json
import os
import sys
import time
import urllib.request

import onnxruntime as ort
import onnxruntime_qnn as qnn_ep

URL = "https://huggingface.co/skillsafe-ai/adcsr-x4-onnx-webgpu/resolve/main/adcsr_x4_mixed.onnx"
SHA256 = "51e1f862b793e43f094ba9b980127635b41a1069b7fd981bd0f465367688eb40"
MODEL = "adcsr.onnx"
PROVIDER = "QNNExecutionProvider"
RESULT = "out/adcsr_ctx.onnx"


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


def compile_model(devices, strict):
    options = ort.SessionOptions()
    options.log_severity_level = 2
    options.add_session_config_entry("ep.context_enable", "1")
    options.add_session_config_entry("ep.context_file_path", RESULT)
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
    ort.InferenceSession(MODEL, sess_options=options)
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

    say("Компиляция целиком под NPU")
    ok = True
    try:
        compile_model(devices, strict=True)
    except Exception as error:
        print("Целиком не вышло:", str(error)[:3000])
        say("Пробую с частью операций на процессоре")
        try:
            compile_model(devices, strict=False)
        except Exception as second:
            print("Не вышло:", str(second)[:3000])
            ok = False
    report()
    say("ИТОГ")
    if not ok or not os.path.exists(RESULT):
        sys.exit("Модель не скомпилировалась: пришли этот лог")
    print("Модель готова: пришли этот лог")


if __name__ == "__main__":
    main()
