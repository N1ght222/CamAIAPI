package com.example.camaiapi.process

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Нейросеть ESRGAN (x4), дорисовывает детали. Работает на телефоне, кусками 50x50. */
object NeuralUpscaler {
    private const val MODEL = "ESRGAN.tflite" // скачивается при сборке, см. build.yml
    private const val IN = 50
    private const val OUT = IN * 4
    private const val PAD = 5
    private const val STEP = IN - 2 * PAD

    private fun direct(size: Int): ByteBuffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())

    fun available(context: Context): Boolean = context.assets.list("")?.contains(MODEL) == true

    fun upscale4x(context: Context, src: Bitmap, onProgress: (Int, Int) -> Unit): Bitmap {
        val bytes = context.assets.open(MODEL).use { it.readBytes() }
        val model = direct(bytes.size)
        model.put(bytes)
        model.rewind()
        val net = Interpreter(model, Interpreter.Options().setNumThreads(4))
        try {
            val w = src.width
            val h = src.height
            val pixels = IntArray(w * h)
            src.getPixels(pixels, 0, w, 0, 0, w, h)
            val result = Bitmap.createBitmap(w * 4, h * 4, Bitmap.Config.ARGB_8888)
            val input = direct(IN * IN * 3 * 4)
            val output = direct(OUT * OUT * 3 * 4)
            val tile = IntArray(OUT * OUT)
            val cols = (w + STEP - 1) / STEP
            val rows = (h + STEP - 1) / STEP
            for (ty in 0 until rows) for (tx in 0 until cols) {
                input.rewind()
                for (y in 0 until IN) for (x in 0 until IN) {
                    val sx = (tx * STEP - PAD + x).coerceIn(0, w - 1)
                    val sy = (ty * STEP - PAD + y).coerceIn(0, h - 1)
                    val p = pixels[sy * w + sx]
                    input.putFloat(((p shr 16) and 255).toFloat())
                    input.putFloat(((p shr 8) and 255).toFloat())
                    input.putFloat((p and 255).toFloat())
                }
                input.rewind()
                output.rewind()
                net.run(input, output)
                output.rewind()
                for (i in 0 until OUT * OUT) {
                    val r = output.float.toInt().coerceIn(0, 255)
                    val g = output.float.toInt().coerceIn(0, 255)
                    val b = output.float.toInt().coerceIn(0, 255)
                    tile[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
                // из куска берём только середину, чтобы не было швов
                val dx = tx * STEP * 4
                val dy = ty * STEP * 4
                val cw = minOf(STEP * 4, w * 4 - dx)
                val ch = minOf(STEP * 4, h * 4 - dy)
                result.setPixels(tile, PAD * 4 * OUT + PAD * 4, OUT, dx, dy, cw, ch)
                onProgress(ty * cols + tx + 1, rows * cols)
            }
            return result
        } finally {
            net.close()
        }
    }
}
