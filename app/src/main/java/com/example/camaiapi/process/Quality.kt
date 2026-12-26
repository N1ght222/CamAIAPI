package com.example.camaiapi.process

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * Пресеты качества для всех режимов обработки. Чем выше, тем меньше шумодава (меньше мыла, больше зерна),
 * больше настоящей микротекстуры и резкости, крупнее вход для ИИ и дольше расчёт.
 */
enum class Quality(
    val label: String,
    val denoisePlain: Float, // шумодав без ИИ
    val denoiseAi: Float,    // шумодав перед ИИ
    val sharpen: Float,      // резкость проявки
    val x4Side: Int,         // предел входа x4plus
    val adcSide: Int,        // предел входа AdcSR
    val texture: Float,      // возврат микротекстуры поверх x4plus
    val output: Float        // резкость результата ИИ
) {
    LOW("Low", 1.2f, 0.9f, 0.4f, 1024, 384, 0.1f, 0.2f),
    MEDIUM("Medium", 1.0f, 0.75f, 0.7f, 1536, 640, 0.2f, 0.45f),
    HIGH("High", 0.7f, 0.55f, 1.1f, 2048, 1152, 0.4f, 0.95f),
    ULTRA("Ultra Pro Res", 0.7f, 0.55f, 1.1f, 2048, 1152, 0.4f, 0.95f)
}

object Sharpen {
    /**
     * Привязывает результат ИИ к оригиналу: уменьшенный обратно, он должен совпадать с тем, что снял сенсор.
     * Так модель не может превратить рубчик ткани в листву.
     */
    fun anchor(ai: Bitmap, original: Bitmap): Bitmap {
        val w = original.width
        val h = original.height
        val k = ai.width / w
        if (k < 2 || ai.width != w * k || ai.height != h * k) return ai
        val big = IntArray(ai.width * ai.height)
        ai.getPixels(big, 0, ai.width, 0, 0, ai.width, ai.height)
        val small = IntArray(w * h)
        original.getPixels(small, 0, w, 0, 0, w, h)
        val difference = FloatArray(w * h * 3)
        Parallel.forRange(h) { from, until ->
            for (y in from until until) for (x in 0 until w) for (c in 0 until 3) {
                val shift = 16 - 8 * c
                var sum = 0
                for (j in 0 until k) for (i in 0 until k) sum += (big[(y * k + j) * ai.width + x * k + i] shr shift) and 255
                difference[(y * w + x) * 3 + c] = ((small[y * w + x] shr shift) and 255) - sum.toFloat() / (k * k)
            }
        }
        val width = ai.width
        Parallel.forRange(ai.height) { from, until ->
            for (y in from until until) {
                val fy = ((y + 0.5f) / k - 0.5f).coerceIn(0f, h - 1f)
                val y0 = fy.toInt()
                val y1 = minOf(y0 + 1, h - 1)
                val ty = fy - y0
                for (x in 0 until width) {
                    val fx = ((x + 0.5f) / k - 0.5f).coerceIn(0f, w - 1f)
                    val x0 = fx.toInt()
                    val x1 = minOf(x0 + 1, w - 1)
                    val tx = fx - x0
                    val p = big[y * width + x]
                    var color = 0xFF
                    for (c in 0 until 3) {
                        val add = (difference[(y0 * w + x0) * 3 + c] * (1 - tx) + difference[(y0 * w + x1) * 3 + c] * tx) * (1 - ty) +
                            (difference[(y1 * w + x0) * 3 + c] * (1 - tx) + difference[(y1 * w + x1) * 3 + c] * tx) * ty
                        color = (color shl 8) or (((p shr (16 - 8 * c)) and 255) + add + 0.5f).toInt().coerceIn(0, 255)
                    }
                    big[y * width + x] = color
                }
            }
        }
        return Bitmap.createBitmap(big, width, ai.height, Bitmap.Config.ARGB_8888)
    }

    /** Смешивает результат ИИ с обычным увеличением: [strength] 1 — только ИИ, 0 — только оригинал. */
    fun blend(ai: Bitmap, original: Bitmap, strength: Float): Bitmap {
        if (strength >= 0.99f) return ai
        val w = ai.width
        val h = ai.height
        val top = IntArray(w * h)
        ai.getPixels(top, 0, w, 0, 0, w, h)
        val bottom = IntArray(w * h)
        resize(original, w, h).getPixels(bottom, 0, w, 0, 0, w, h)
        val k = (strength * 256).toInt()
        Parallel.forRange(h) { from, until ->
            for (i in from * w until until * w) {
                val a = top[i]
                val b = bottom[i]
                var color = 0xFF
                for (shift in intArrayOf(16, 8, 0)) {
                    val v = ((b shr shift) and 255) + (((((a shr shift) and 255) - ((b shr shift) and 255)) * k) shr 8)
                    color = (color shl 8) or v.coerceIn(0, 255)
                }
                top[i] = color
            }
        }
        return Bitmap.createBitmap(top, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Бикубическое увеличение (Catmull-Rom): заметно чётче системного билинейного. */
    fun resize(source: Bitmap, width: Int, height: Int): Bitmap {
        val w = source.width
        val h = source.height
        val input = IntArray(w * h)
        source.getPixels(input, 0, w, 0, 0, w, h)

        fun weights(t: Float) = floatArrayOf(
            ((-0.5f * t + 1f) * t - 0.5f) * t,
            (1.5f * t - 2.5f) * t * t + 1f,
            ((-1.5f * t + 2f) * t + 0.5f) * t,
            (0.5f * t - 0.5f) * t * t
        )

        // сначала по горизонтали, потом по вертикали
        val middle = FloatArray(width * h * 3)
        Parallel.forRange(width) { from, until ->
            for (x in from until until) {
                val sx = (x + 0.5f) * w / width - 0.5f
                val x0 = kotlin.math.floor(sx).toInt()
                val k = weights(sx - x0)
                for (y in 0 until h) for (c in 0 until 3) {
                    var v = 0f
                    for (i in 0 until 4) {
                        val p = input[y * w + (x0 + i - 1).coerceIn(0, w - 1)]
                        v += k[i] * ((p shr (16 - 8 * c)) and 255)
                    }
                    middle[(y * width + x) * 3 + c] = v
                }
            }
        }
        val output = IntArray(width * height)
        Parallel.forRange(height) { from, until ->
            for (y in from until until) {
                val sy = (y + 0.5f) * h / height - 0.5f
                val y0 = kotlin.math.floor(sy).toInt()
                val k = weights(sy - y0)
                for (x in 0 until width) {
                    var color = 0xFF
                    for (c in 0 until 3) {
                        var v = 0f
                        for (i in 0 until 4) v += k[i] * middle[((y0 + i - 1).coerceIn(0, h - 1) * width + x) * 3 + c]
                        color = (color shl 8) or (v + 0.5f).toInt().coerceIn(0, 255)
                    }
                    output[y * width + x] = color
                }
            }
        }
        return Bitmap.createBitmap(output, width, height, Bitmap.Config.ARGB_8888)
    }

    /** Локальный контраст: яркость минус среднее по квадрату 9x9. */
    private fun midBand(luma: FloatArray, w: Int, h: Int): FloatArray {
        val rows = FloatArray(w * h)
        Parallel.forRange(h) { from, until ->
            for (y in from until until) for (x in 0 until w) {
                var sum = 0f
                for (i in -4..4) sum += luma[y * w + (x + i).coerceIn(0, w - 1)]
                rows[y * w + x] = sum / 9f
            }
        }
        val out = FloatArray(w * h)
        Parallel.forRange(h) { from, until ->
            for (y in from until until) for (x in 0 until w) {
                var sum = 0f
                for (i in -4..4) sum += rows[(y + i).coerceIn(0, h - 1) * w + x]
                out[y * w + x] = luma[y * w + x] - sum / 9f
            }
        }
        return out
    }

    /** Нерезкая маска по яркости с порогом, чтобы не усиливать слабый шум. */
    fun apply(source: Bitmap, amount: Float): Bitmap {
        if (amount <= 0f) return source
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val luma = FloatArray(w * h)
        Parallel.forRange(h) { from, until ->
            for (i in from * w until until * w) {
                val p = pixels[i]
                luma[i] = 0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)
            }
        }
        val clarity = midBand(luma, w, h)
        Parallel.forRange(h) { from, until ->
            for (y in from until until) {
                if (y == 0 || y == h - 1) continue
                for (x in 1 until w - 1) {
                    val i = y * w + x
                    val blur = (4f * luma[i] + 2f * (luma[i - 1] + luma[i + 1] + luma[i - w] + luma[i + w]) +
                        luma[i - w - 1] + luma[i - w + 1] + luma[i + w - 1] + luma[i + w + 1]) / 16f
                    val detail = luma[i] - blur
                    val fine = if (abs(detail) < 1.5f) 0f else (amount * 1.6f * detail).coerceIn(-28f, 28f)
                    val add = (fine + (amount * 0.35f * clarity[i]).coerceIn(-12f, 12f)).toInt()
                    val p = pixels[i]
                    pixels[i] = (0xFF shl 24) or
                        ((((p shr 16) and 255) + add).coerceIn(0, 255) shl 16) or
                        ((((p shr 8) and 255) + add).coerceIn(0, 255) shl 8) or
                        ((p and 255) + add).coerceIn(0, 255)
                }
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
