package com.example.camaiapi.process

import android.content.Context
import android.graphics.Bitmap
import com.qualcomm.qti.QnnDelegate
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Real-ESRGAN General x4v3 (Qualcomm AI Hub): убирает шум и дорисовывает детали. Считается на Hexagon NPU. */
object NeuralUpscaler {
    private const val MODEL = "sr.tflite" // скачивается при сборке, см. build.yml
    private const val PAD = 8

    class Output(val bitmap: Bitmap, val backend: String)

    /** Почему не удалось запустить на NPU (для окна «i»). */
    @Volatile var npuError: String? = null
        private set

    private fun direct(size: Int): ByteBuffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())

    fun available(context: Context): Boolean = context.assets.list("")?.contains(MODEL) == true

    /**
     * Увеличивает [source] в [factor] раз (2 или 4). Модель всегда считает x4, для x2 результат усредняется.
     * Возвращает null, если NPU недоступен, а считать на CPU запрещено ([allowCpu] = false).
     */
    fun upscale(context: Context, source: Bitmap, factor: Int, allowCpu: Boolean, onProgress: (Float) -> Unit): Output? {
        val bytes = context.assets.open(MODEL).use { it.readBytes() }
        val model = direct(bytes.size)
        model.put(bytes)
        model.rewind()

        var delegate: QnnDelegate? = null
        var net: Interpreter? = null
        var backend = "Hexagon NPU"
        try {
            try {
                val options = QnnDelegate.Options()
                options.setBackendType(QnnDelegate.Options.BackendType.HTP_BACKEND)
                options.setSkelLibraryDir(context.applicationInfo.nativeLibraryDir)
                QnnDelegate.Options.HtpPerformanceMode.values()
                    .firstOrNull { it.name.endsWith("BURST") }
                    ?.let { options.setHtpPerformanceMode(it) }
                val npu = QnnDelegate(options)
                delegate = npu
                net = Interpreter(model, Interpreter.Options().addDelegate(npu))
                npuError = null
            } catch (e: Throwable) {
                npuError = e.message ?: e.javaClass.simpleName
                delegate?.close()
                delegate = null
            }
            if (net == null) {
                if (!allowCpu) return null
                backend = "CPU"
                model.rewind()
                net = Interpreter(model, Interpreter.Options().setNumThreads(4))
            }
            return Output(run(net!!, source, factor, onProgress), backend)
        } finally {
            net?.close()
            delegate?.close()
        }
    }

    private fun run(net: Interpreter, source: Bitmap, factor: Int, onProgress: (Float) -> Unit): Bitmap {
        val shape = net.getInputTensor(0).shape()
        val nchw = shape[1] == 3
        val tileIn = shape[2]
        val tileOut = net.getOutputTensor(0).shape()[2]
        val scale = tileOut / tileIn
        val k = scale / factor // сколько точек модели усредняется в одну по каждой стороне
        val step = tileIn - 2 * PAD

        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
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
            outBuffer.rewind()
            outBuffer.asFloatBuffer().get(outArray)

            // из куска берём только середину, чтобы не было швов
            val dx = tx * step * factor
            val dy = ty * step * factor
            val cw = minOf(step * factor, w * factor - dx)
            val ch = minOf(step * factor, h * factor - dy)
            for (y in 0 until ch) for (x in 0 until cw) {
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
                val m = 255f / (k * k)
                tile[y * cw + x] = (0xFF shl 24) or
                    ((r * m + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                    ((g * m + 0.5f).toInt().coerceIn(0, 255) shl 8) or
                    (b * m + 0.5f).toInt().coerceIn(0, 255)
            }
            result.setPixels(tile, 0, cw, dx, dy, cw, ch)
            onProgress((ty * cols + tx + 1f) / (rows * cols))
        }
        return result
    }
}
