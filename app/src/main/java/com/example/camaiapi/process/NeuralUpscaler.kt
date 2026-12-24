package com.example.camaiapi.process

import android.content.Context
import android.graphics.Bitmap
import com.qualcomm.qti.QnnDelegate
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels

/** Real-ESRGAN x4plus (Qualcomm AI Hub): большая модель, дорисовывает детали. Где считать — выбирает пользователь. */
object NeuralUpscaler {
    private const val MODEL = "sr.tflite" // скачивается при сборке, см. build.yml
    private const val PAD = 12

    enum class Backend(val label: String) { NPU("Hexagon"), GPU("GPU"), CPU("CPU") }

    private fun direct(size: Int): ByteBuffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())

    fun available(context: Context): Boolean = context.assets.list("")?.contains(MODEL) == true

    private fun loadModel(context: Context): ByteBuffer = context.assets.open(MODEL).use { input ->
        val buffer = direct(input.available())
        val channel = Channels.newChannel(input)
        while (buffer.hasRemaining() && channel.read(buffer) >= 0) Unit
        buffer.rewind()
        buffer
    }

    /**
     * Увеличивает [source] в [factor] раз (2 или 4). Модель всегда считает x4, для x2 результат усредняется.
     * Бросает исключение, если выбранный процессор не смог запустить модель.
     */
    /** [amount] — сколько настоящей микротекстуры снимка вернуть поверх ИИ. */
    fun upscale(
        context: Context, source: Bitmap, factor: Int, backend: Backend, amount: Float,
        onProgress: (Float) -> Unit
    ): Bitmap {
        val model = loadModel(context)
        var delegate: QnnDelegate? = null
        var net: Interpreter? = null
        try {
            val options = Interpreter.Options()
            if (backend == Backend.CPU) {
                options.setNumThreads((Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 7))
            } else {
                val qnn = QnnDelegate.Options()
                qnn.setBackendType(
                    if (backend == Backend.GPU) QnnDelegate.Options.BackendType.GPU_BACKEND
                    else QnnDelegate.Options.BackendType.HTP_BACKEND
                )
                qnn.setSkelLibraryDir(context.applicationInfo.nativeLibraryDir)
                // кэш скомпилированной модели: со второго снимка запуск намного быстрее
                qnn.setCacheDir(context.codeCacheDir.absolutePath)
                qnn.setModelToken("esrgan_x4plus_v068_${backend.name}")
                QnnDelegate.Options.HtpPerformanceMode.values()
                    .firstOrNull { it.name.endsWith("BURST") }
                    ?.let { qnn.setHtpPerformanceMode(it) }
                val created = QnnDelegate(qnn)
                delegate = created
                options.addDelegate(created)
            }
            val interpreter = Interpreter(model, options)
            net = interpreter
            // GPU один на всё: без пауз между кусками интерфейс телефона замирает
            val pause = if (backend == Backend.GPU) 120L else 0L
            return process(interpreter, source, factor, amount, pause, onProgress)
        } finally {
            net?.close()
            delegate?.close()
        }
    }

    /** Мелкая текстура снимка: яркость минус её размытие 3x3. */
    private fun highPass(pixels: IntArray, w: Int, h: Int): FloatArray {
        val y = FloatArray(w * h) {
            val p = pixels[it]
            0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)
        }
        return FloatArray(w * h) {
            val cx = it % w
            val cy = it / w
            var sum = 0f
            for (dy in -1..1) for (dx in -1..1) {
                sum += y[(cy + dy).coerceIn(0, h - 1) * w + (cx + dx).coerceIn(0, w - 1)]
            }
            val d = y[it] - sum / 9f
            // всё слабее 4 уровней — это шум, его назад не возвращаем; крупные контуры ИИ рисует сам
            (d - d.coerceIn(-4f, 4f)).coerceIn(-14f, 14f)
        }
    }

    private fun process(
        net: Interpreter, source: Bitmap, factor: Int, amount: Float, pause: Long, onProgress: (Float) -> Unit
    ): Bitmap {
        val shape = net.getInputTensor(0).shape()
        val nchw = shape[1] == 3
        val tileIn = shape[2]
        val tileOut = net.getOutputTensor(0).shape()[2]
        val scale = tileOut / tileIn
        val k = scale / factor
        val step = tileIn - 2 * PAD

        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val detail = highPass(pixels, w, h)
        val result = Bitmap.createBitmap(w * factor, h * factor, Bitmap.Config.ARGB_8888)

        val inArray = FloatArray(tileIn * tileIn * 3)
        val outArray = FloatArray(tileOut * tileOut * 3)
        val inBuffer = direct(inArray.size * 4)
        val outBuffer = direct(outArray.size * 4)
        val tile = IntArray(step * factor * step * factor)
        val cols = (w + step - 1) / step
        val rows = (h + step - 1) / step
        val plane = tileOut * tileOut

        for (ty in 0 until rows) for (tx in 0 until cols) {
            for (y in 0 until tileIn) for (x in 0 until tileIn) {
                val sx = (tx * step - PAD + x).coerceIn(0, w - 1)
                val sy = (ty * step - PAD + y).coerceIn(0, h - 1)
                val p = pixels[sy * w + sx]
                val i = y * tileIn + x
                for (c in 0 until 3) {
                    val at = if (nchw) c * tileIn * tileIn + i else i * 3 + c
                    inArray[at] = ((p shr (16 - 8 * c)) and 255) / 255f
                }
            }
            inBuffer.rewind()
            inBuffer.asFloatBuffer().put(inArray)
            outBuffer.rewind()
            net.run(inBuffer, outBuffer)
            if (pause > 0) Thread.sleep(pause)
            outBuffer.rewind()
            outBuffer.asFloatBuffer().get(outArray)

            val dx = tx * step * factor
            val dy = ty * step * factor
            val cw = minOf(step * factor, w * factor - dx)
            val ch = minOf(step * factor, h * factor - dy)
            for (y in 0 until ch) {
                val fy = ((dy + y + 0.5f) / factor - 0.5f).coerceIn(0f, h - 1f)
                val y0 = fy.toInt()
                val y1 = minOf(y0 + 1, h - 1)
                val wy = fy - y0
                for (x in 0 until cw) {
                    var r = 0f
                    var g = 0f
                    var b = 0f
                    for (j in 0 until k) for (i in 0 until k) {
                        val at = (PAD * scale + y * k + j) * tileOut + PAD * scale + x * k + i
                        if (nchw) {
                            r += outArray[at]; g += outArray[plane + at]; b += outArray[2 * plane + at]
                        } else {
                            r += outArray[at * 3]; g += outArray[at * 3 + 1]; b += outArray[at * 3 + 2]
                        }
                    }
                    val fx = ((dx + x + 0.5f) / factor - 0.5f).coerceIn(0f, w - 1f)
                    val x0 = fx.toInt()
                    val x1 = minOf(x0 + 1, w - 1)
                    val wx = fx - x0
                    val add = amount * (
                        (detail[y0 * w + x0] * (1 - wx) + detail[y0 * w + x1] * wx) * (1 - wy) +
                            (detail[y1 * w + x0] * (1 - wx) + detail[y1 * w + x1] * wx) * wy
                        )
                    val m = 255f / (k * k)
                    tile[y * cw + x] = (0xFF shl 24) or
                        ((r * m + add + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                        ((g * m + add + 0.5f).toInt().coerceIn(0, 255) shl 8) or
                        (b * m + add + 0.5f).toInt().coerceIn(0, 255)
                }
            }
            result.setPixels(tile, 0, cw, dx, dy, cw, ch)
            onProgress((ty * cols + tx + 1f) / (rows * cols))
        }
        return result
    }
}
