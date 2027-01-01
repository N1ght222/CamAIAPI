package com.example.camaiapi.process

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtException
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
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.sqrt

/**
 * AdcSR (CVPR 2025): одношаговая диффузионная модель x4, ONNX-сборка skillsafe-ai.
 * Веса скачиваются один раз: для CPU ~914 МБ, для NPU ~1 ГБ.
 */
object AdcSr {
    private const val MODEL_URL =
        "https://huggingface.co/skillsafe-ai/adcsr-x4-onnx-webgpu/resolve/main/adcsr_x4_mixed.onnx"
    private const val SHA256 = "51e1f862b793e43f094ba9b980127635b41a1069b7fd981bd0f465367688eb40"
    private const val TILE = 128
    private const val PROVIDER = "QNNExecutionProvider"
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

    /** Возвращает файл модели для CPU, при необходимости докачивая его. */
    fun model(context: Context, onProgress: (Float) -> Unit): File {
        val file = File(context.filesDir, "models/adcsr_x4.onnx")
        if (!file.exists()) download(MODEL_URL, file, SHA256, onProgress)
        return file
    }

    /**
     * Модель, заранее скомпилированная под Hexagon (workflow «AdcSR NPU» кладёт её в релиз репозитория).
     * Порезана на части: одним куском в гигабайт она не помещается в память NPU.
     */
    fun npuModel(context: Context, onProgress: (Float) -> Unit): List<File> {
        val repo = context.assets.open("repo.txt").bufferedReader().use { it.readText().trim() }
        val base = "https://github.com/$repo/releases/download/adcsr-npu"
        val folder = File(context.filesDir, "models/npu")
        val list = File(folder, "sha256.txt") // пишется последним: значит, скачано всё
        fun parse(text: String) = text.lines().filter { it.isNotBlank() }.associate {
            it.substringAfter("  ").trim() to it.substringBefore("  ").trim()
        }
        fun graphs(names: Set<String>) = names.filter { it.matches(Regex("adcsr_part\\d+\\.onnx")) }
            .sortedBy { it.filter(Char::isDigit).toInt() }.map { File(folder, it) }
        val cached = if (list.exists()) list.readText() else null
        // сверяемся с релизом, чтобы заметить пересобранную модель; без сети берём скачанную
        val text = try {
            val connection = URL("$base/sha256.txt").openConnection()
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.getInputStream().bufferedReader().use { it.readText() }
        } catch (e: java.io.IOException) {
            cached ?: throw e
        }
        if (text == cached) {
            val names = parse(text).keys
            if (names.all { File(folder, it).exists() }) return graphs(names)
        }
        val sums = parse(text)
        val result = graphs(sums.keys)
        if (result.isEmpty()) error("в релизе adcsr-npu старая модель одним куском, запусти «AdcSR NPU» в GitHub ещё раз")
        // старая цельная модель больше не нужна, а занимает гигабайт
        for (old in listOf("adcsr_ctx.onnx", "adcsr_ctx_qnn.bin", "adcsr_ctx_qnn.bin.part")) File(folder, old).delete()
        list.delete()
        sums.entries.forEachIndexed { i, (name, sum) ->
            val file = File(folder, name)
            if (file.exists() && sha256(file) != sum) file.delete()
            if (!file.exists()) download("$base/$name", file, sum) { onProgress((i + it) / sums.size) }
        }
        list.writeText(text)
        return result
    }

    /** Скачивает с докачкой с места обрыва и сверяет контрольную сумму. */
    private fun download(address: String, file: File, sum: String, onProgress: (Float) -> Unit) {
        file.parentFile?.mkdirs()
        val part = File(file.path + ".part")
        var done = part.length()
        val connection = URL(address).openConnection() as HttpURLConnection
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
        if (sha256(part) != sum) {
            part.delete()
            error("файл модели повреждён, при следующем снимке скачается заново")
        }
        check(part.renameTo(file)) { "не удалось сохранить модель" }
    }

    /** Подключает QNN к ONNX Runtime и направляет сессию на Hexagon. */
    private fun useHexagon(env: OrtEnvironment, options: OrtSession.SessionOptions, nativeDir: String) {
        // здесь DSP ищет свои библиотеки
        android.system.Os.setenv(
            "ADSP_LIBRARY_PATH", "$nativeDir;/system/lib/rfsa/adsp;/vendor/lib/rfsa/adsp;/vendor/dsp", true
        )
        val plugin = File(nativeDir).listFiles()?.firstOrNull { it.name.contains("providers_qnn") }
            ?: error("в APK нет библиотеки QNN")
        try {
            env.registerExecutionProviderLibrary(PROVIDER, plugin.path)
        } catch (e: OrtException) {
            // уже подключена в этом процессе
        }
        val devices = env.epDevices.filter { it.epName == PROVIDER }
        val npu = devices.firstOrNull { it.device.type.name == "NPU" } ?: devices.firstOrNull()
            ?: error("QNN не видит NPU")
        options.addExecutionProvider(
            listOf(npu),
            mapOf("backend_path" to "$nativeDir/libQnnHtp.so", "htp_performance_mode" to "burst")
        )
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

    /** Промежуточный тензор между частями модели, отложенный на диск. */
    private class Saved(val file: File, val shape: LongArray, val type: OnnxJavaType)

    private fun save(tensor: OnnxTensor, file: File): Saved {
        val data = tensor.byteBuffer
        FileOutputStream(file).use { while (data.hasRemaining()) it.channel.write(data) }
        return Saved(file, tensor.info.shape, tensor.info.type)
    }

    /** Запускает часть модели: вход «input» — плитка, остальные входы — выходы предыдущих частей. */
    private fun run(
        env: OrtEnvironment, session: OrtSession, tile: FloatBuffer, saved: Map<String, Saved>
    ): OrtSession.Result {
        val inputs = HashMap<String, OnnxTensor>()
        try {
            for (name in session.inputNames) {
                inputs[name] = if (name == "input") {
                    tile.rewind()
                    OnnxTensor.createTensor(env, tile, longArrayOf(1, 3, TILE.toLong(), TILE.toLong()))
                } else {
                    val s = saved[name] ?: error("в частях модели не хватает тензора $name")
                    val bytes = ByteBuffer.allocateDirect(s.file.length().toInt()).order(ByteOrder.nativeOrder())
                    s.file.inputStream().use { input -> while (bytes.hasRemaining() && input.channel.read(bytes) >= 0) Unit }
                    bytes.rewind()
                    OnnxTensor.createTensor(env, bytes, s.shape, s.type)
                }
            }
            return session.run(inputs)
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    /** [nativeDir] не null — считать на Hexagon NPU моделью из [npuModel]. */
    fun upscale(parts: List<File>, source: Bitmap, nativeDir: String?, onProgress: (Float) -> Unit): Bitmap {
        val env = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions()
        options.setIntraOpNumThreads(5) // энергосберегающие ядра только тормозят эту модель
        // экономим память: без арены и агрессивных оптимизаций, удваивающих веса
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
        options.setCPUArenaAllocator(false)
        options.setMemoryPatternOptimization(false)
        if (nativeDir != null) useHexagon(env, options, nativeDir)
        val temp = File(parts[0].parentFile, "tmp")
        temp.deleteRecursively()
        temp.mkdirs()
        var session: OrtSession? = null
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
            val tiles = ys.flatMap { y -> xs.map { x -> x to y } }
            val saved = List(tiles.size) { HashMap<String, Saved>() }
            var done = 0

            /** Заполняет tileIn и buffer; true — плитка ровная, модель ей не нужна. */
            fun load(x0: Int, y0: Int): Boolean {
                for (y in 0 until TILE) for (x in 0 until TILE) {
                    val p = pixels[(y0 + y).coerceAtMost(h - 1) * w + (x0 + x).coerceAtMost(w - 1)]
                    for (c in 0 until 3) {
                        tileIn[c * TILE * TILE + y * TILE + x] = ((p shr (16 - 8 * c)) and 255) / 127.5f - 1f
                    }
                }
                buffer.rewind()
                buffer.put(tileIn)
                var flat = true
                for (c in 0 until 3) if (meanStd(tileIn, c * TILE * TILE, TILE * TILE).second > 0.02f) flat = false
                return flat
            }

            // все части кроме последней: часть загружается, проходит все плитки и освобождает память
            for (part in 0 until parts.size - 1) {
                env.createSession(parts[part].path, options).use { stage ->
                    tiles.forEachIndexed { t, (x0, y0) ->
                        if (!load(x0, y0)) {
                            run(env, stage, buffer, saved[t]).use { result ->
                                for ((name, value) in result) {
                                    saved[t][name] = save(value as OnnxTensor, File(temp, "${t}_${part}_${saved[t].size}"))
                                }
                            }
                        }
                        onProgress((++done).toFloat() / (tiles.size * parts.size))
                    }
                }
            }
            val last = env.createSession(parts.last().path, options)
            session = last

            tiles.forEachIndexed { t, (x0, y0) ->
                if (load(x0, y0)) {
                    // ровное небо или стена: модели тут нечего восстанавливать, экономим минуты
                    for (c in 0 until 3) for (j in 0 until OUT) for (i in 0 until OUT) {
                        tileOut[c * OUT * OUT + j * OUT + i] = tileIn[c * TILE * TILE + (j / 4) * TILE + i / 4]
                    }
                } else {
                    run(env, last, buffer, saved[t]).use { result ->
                        (result.get(0) as OnnxTensor).floatBuffer.get(tileOut)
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
                onProgress((++done).toFloat() / (tiles.size * parts.size))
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
            session?.close()
            options.close()
            temp.deleteRecursively()
        }
    }
}
