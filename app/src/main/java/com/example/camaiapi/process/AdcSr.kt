package com.example.camaiapi.process

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.sqrt

/**
 * AdcSR (CVPR 2025): одношаговая диффузионная модель x4, ONNX-сборка skillsafe-ai.
 * Веса ~914 МБ скачиваются один раз. Считается на NPU (через QNN) или CPU.
 */
object AdcSr {
    private const val MODEL_URL =
        "https://huggingface.co/skillsafe-ai/adcsr-x4-onnx-webgpu/resolve/main/adcsr_x4_mixed.onnx"
    private const val SHA256 = "51e1f862b793e43f094ba9b980127635b41a1069b7fd981bd0f465367688eb40"
    private const val TILE = 128
    private const val OUT = TILE * 4
    private const val OVERLAP = 32

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Возвращает файл модели, при необходимости докачивая его с места обрыва. */
    fun model(context: Context, onProgress: (Float) -> Unit): File {
        val file = File(context.filesDir, "models/adcsr_x4.onnx")
        if (file.exists()) return file
        file.parentFile?.mkdirs()
        val part = File(file.path + ".part")
        var done = part.length()
        val connection = URL(MODEL_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        if (done > 0) connection.setRequestProperty("Range", "bytes=$done-")
        val code = connection.responseCode
        if (code != 416) { // 416: уже скачано целиком, осталось проверить
            if (code == 200) done = 0 else if (code != 206) error("сервер модели ответил $code")
            val total = done + connection.contentLengthLong
            connection.inputStream.use { input ->
                FileOutputStream(part, done > 0).use { out ->
                    val buffer = ByteArray(1 shl 18)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        if (total > 0) onProgress(done.toFloat() / total)
                    }
                }
            }
        }
        if (sha256(part) != SHA256) {
            part.delete()
            error("файл модели повреждён, при следующем снимке скачается заново")
        }
        check(part.renameTo(file)) { "не удалось сохранить модель" }
        return file
    }

    private fun positions(n: Int): List<Int> {
        if (n <= TILE) return listOf(0)
        val list = (0 until n - TILE step TILE - OVERLAP).toMutableList()
        list.add(n - TILE)
        return list
    }

    private fun meanStd(v: FloatArray, from: Int, count: Int): Pair<Float, Float> {
        var sum = 0.0
        var squares = 0.0
        for (i in from until from + count) {
            sum += v[i]
            squares += v[i].toDouble() * v[i]
        }
        val mean = sum / count
        return mean.toFloat() to sqrt((squares / count - mean * mean).coerceAtLeast(1e-6)).toFloat()
    }

    /** [nativeDir] не null — считать на Hexagon NPU; [strict] — запретить уход части операций на CPU. */
    fun upscale(model: File, source: Bitmap, nativeDir: String?, strict: Boolean, onProgress: (Float) -> Unit): Bitmap {
        val env = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions()
        options.setIntraOpNumThreads(5) // энергосберегающие ядра только тормозят эту модель
        // экономим память: без арены и агрессивных оптимизаций, удваивающих веса
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
        options.setCPUArenaAllocator(false)
        options.setMemoryPatternOptimization(false)
        if (nativeDir != null) {
            // здесь DSP ищет свои библиотеки
            android.system.Os.setenv(
                "ADSP_LIBRARY_PATH", "$nativeDir;/system/lib/rfsa/adsp;/vendor/lib/rfsa/adsp;/vendor/dsp", true
            )
            if (strict) options.addConfigEntry("session.disable_cpu_ep_fallback", "1")
            options.addQnn(
                mapOf(
                    "backend_path" to "libQnnHtp.so",
                    "htp_performance_mode" to "burst",
                    "enable_htp_fp16_precision" to "1"
                )
            )
        }
        val session = env.createSession(model.path, options)
        try {
            val w = source.width
            val h = source.height
            val pixels = IntArray(w * h)
            source.getPixels(pixels, 0, w, 0, 0, w, h)
            val outW = w * 4
            val outH = h * 4
            val sum = FloatArray(outW * outH * 3)
            val weight = FloatArray(outW * outH)

            val buffer = ByteBuffer.allocateDirect(3 * TILE * TILE * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val tileIn = FloatArray(3 * TILE * TILE)
            val tileOut = FloatArray(3 * OUT * OUT)
            val xs = positions(w)
            val ys = positions(h)
            var done = 0
            for (y0 in ys) for (x0 in xs) {
                for (y in 0 until TILE) for (x in 0 until TILE) {
                    val p = pixels[(y0 + y).coerceAtMost(h - 1) * w + (x0 + x).coerceAtMost(w - 1)]
                    for (c in 0 until 3) {
                        tileIn[c * TILE * TILE + y * TILE + x] = ((p shr (16 - 8 * c)) and 255) / 127.5f - 1f
                    }
                }
                var flat = true
                for (c in 0 until 3) if (meanStd(tileIn, c * TILE * TILE, TILE * TILE).second > 0.02f) flat = false
                if (flat) {
                    // ровное небо или стена: модели тут нечего восстанавливать, экономим минуты
                    for (c in 0 until 3) for (j in 0 until OUT) for (i in 0 until OUT) {
                        tileOut[c * OUT * OUT + j * OUT + i] = tileIn[c * TILE * TILE + (j / 4) * TILE + i / 4]
                    }
                } else {
                    buffer.rewind()
                    buffer.put(tileIn)
                    buffer.rewind()
                    OnnxTensor.createTensor(env, buffer, longArrayOf(1, 3, TILE.toLong(), TILE.toLong())).use { tensor ->
                        session.run(mapOf("input" to tensor)).use { result ->
                            (result.get(0) as OnnxTensor).floatBuffer.get(tileOut)
                        }
                    }
                }
                for (c in 0 until 3) {
                    // выравниваем цвет куска по оригиналу, как в тестовом скрипте AdcSR
                    val (inMean, inStd) = meanStd(tileIn, c * TILE * TILE, TILE * TILE)
                    val (outMean, outStd) = meanStd(tileOut, c * OUT * OUT, OUT * OUT)
                    // в FP16 эта модель иногда переполняется и выдаёт мусор на гладких местах
                    if (nativeDir != null) {
                        check(!outMean.isNaN() && !outStd.isNaN() && (inStd < 0.02f || outStd > 0.2f * inStd)) {
                            "NPU выдал неверный результат"
                        }
                    }
                    val scale = (inStd / outStd).coerceIn(0.5f, 2f)
                    for (j in 0 until OUT) {
                        val oy = y0 * 4 + j
                        if (oy >= outH) break
                        val wy = minOf(1f, (minOf(j, OUT - 1 - j) + 1) / (OVERLAP * 4f))
                        for (i in 0 until OUT) {
                            val ox = x0 * 4 + i
                            if (ox >= outW) break
                            val k = wy * minOf(1f, (minOf(i, OUT - 1 - i) + 1) / (OVERLAP * 4f))
                            val value = (tileOut[c * OUT * OUT + j * OUT + i] - outMean) * scale + inMean
                            sum[(oy * outW + ox) * 3 + c] += value * k
                            if (c == 0) weight[oy * outW + ox] += k
                        }
                    }
                }
                done++
                onProgress(done.toFloat() / (xs.size * ys.size))
            }

            val result = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val row = IntArray(outW)
            for (y in 0 until outH) {
                for (x in 0 until outW) {
                    val i = y * outW + x
                    var color = 0xFF
                    for (c in 0 until 3) {
                        val v = ((sum[i * 3 + c] / weight[i] + 1f) * 127.5f + 0.5f).toInt().coerceIn(0, 255)
                        color = (color shl 8) or v
                    }
                    row[x] = color
                }
                result.setPixels(row, 0, outW, 0, y, outW, 1)
            }
            return result
        } finally {
            session.close()
            options.close()
        }
    }
}
