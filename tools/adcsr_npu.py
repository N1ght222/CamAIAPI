"""Компилирует AdcSR под Snapdragon 8 Gen 2 в Qualcomm AI Hub и проверяет на настоящем устройстве."""
import hashlib
import os
import sys
import urllib.request

import numpy as np
import onnxruntime as ort
import qai_hub as hub

URL = "https://huggingface.co/skillsafe-ai/adcsr-x4-onnx-webgpu/resolve/main/adcsr_x4_mixed.onnx"
SHA256 = "51e1f862b793e43f094ba9b980127635b41a1069b7fd981bd0f465367688eb40"
MODEL = "adcsr.onnx"
DEVICE = "Samsung Galaxy S23 (Family)"  # тот же чип, что в Poco F6 Pro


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


def tiles():
    """Два проверочных куска: с деталями и почти ровный (на нём FP16 может переполниться)."""
    y, x = np.mgrid[0:128, 0:128].astype(np.float32) / 127.0
    detail = 0.6 * x - 0.3 + 0.3 * np.sign(np.sin(x * 60)) * (y > 0.5) + 0.3 * np.sin((x + y) * 40) * (y <= 0.5)
    flat = 0.1 * y + 0.2
    noise = np.random.default_rng(1).normal(0, 0.01, (128, 128)).astype(np.float32)
    result = []
    for base in (detail, flat):
        image = np.stack([base + noise, base * 0.9 + noise, base * 0.8 + noise])[None]
        result.append(np.clip(image, -1, 1).astype(np.float32))
    return result


def psnr(a, b):
    error = float(np.mean((a - b) ** 2))
    return 99.0 if error == 0 else 10 * np.log10(4.0 / error)


def finish(job, name):
    print(f"{name}: {job.url}", flush=True)
    status = job.wait()
    if not status.success:
        sys.exit(f"{name} не удалось: {status.message}")
    return job


def main():
    download()
    inputs = tiles()

    say("Эталон на обычном процессоре")
    session = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])
    name = session.get_inputs()[0].name
    print("вход:", name, session.get_inputs()[0].shape, session.get_inputs()[0].type)
    reference = [session.run(None, {name: t})[0] for t in inputs]
    del session

    say("Компиляция под NPU")
    device = hub.Device(DEVICE)
    compile_job = finish(
        hub.submit_compile_job(
            model=MODEL,
            device=device,
            input_specs={name: (1, 3, 128, 128)},
            options="--target_runtime precompiled_qnn_onnx",
        ),
        "Компиляция",
    )
    target = compile_job.get_target_model()
    os.makedirs("out", exist_ok=True)
    print("Сохранено:", target.download("out/adcsr_8gen2"))

    say("Скорость и память на настоящем чипе")
    profile_job = finish(hub.submit_profile_job(model=target, device=device), "Замер")
    profile = profile_job.download_profile()
    summary = profile.get("execution_summary", {})
    seconds = summary.get("estimated_inference_time", 0) / 1e6
    memory = summary.get("estimated_inference_peak_memory", 0) / 1e6
    units = {}
    for op in profile.get("execution_detail", []):
        units[op.get("compute_unit", "?")] = units.get(op.get("compute_unit", "?"), 0) + 1
    print(f"Один кусок: {seconds:.2f} с, память до {memory:.0f} МБ, операции по блокам: {units}")

    say("Проверка результата")
    inference_job = finish(
        hub.submit_inference_job(model=target, device=device, inputs={name: inputs}), "Прогон"
    )
    outputs = list(inference_job.download_output_data().values())[0]
    good = True
    for title, expected, got in zip(("детали", "ровный"), reference, outputs):
        got = np.asarray(got, dtype=np.float32).reshape(expected.shape)
        broken = not np.isfinite(got).all()
        score = 0.0 if broken else psnr(expected, got)
        print(f"{title}: PSNR относительно CPU {score:.1f} дБ, NaN: {'да' if broken else 'нет'}")
        good = good and score > 30

    say("ИТОГ")
    print(f"Время куска: {seconds:.2f} с")
    print("Результат на NPU " + ("ГОДИТСЯ: пришли этот лог" if good else "НЕ совпадает с CPU: пришли этот лог"))


if __name__ == "__main__":
    main()
