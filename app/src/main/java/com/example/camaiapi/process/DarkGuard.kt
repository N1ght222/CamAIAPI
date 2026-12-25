package com.example.camaiapi.process

import android.graphics.Bitmap
import kotlin.math.sqrt

/**
 * Гасит выдуманные ИИ точки и крупу в тёмных ровных местах. Там, где есть контуры или светло,
 * результат ИИ остаётся как есть. Пороги подобраны на реальных снимках.
 */
object DarkGuard {
    private fun smooth(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Размытие квадратом (2r+1), сначала по строкам, потом по столбцам. */
    private fun box(v: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val rows = FloatArray(w * h)
        val norm = 1f / (2 * r + 1)
        Parallel.forRange(h) { from, until ->
            for (y in from until until) {
                val line = y * w
                var sum = 0f
                for (i in -r..r) sum += v[line + i.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    rows[line + x] = sum * norm
                    sum += v[line + (x + r + 1).coerceAtMost(w - 1)] - v[line + (x - r).coerceAtLeast(0)]
                }
            }
        }
        val out = FloatArray(w * h)
        Parallel.forRange(w) { from, until ->
            for (x in from until until) {
                var sum = 0f
                for (i in -r..r) sum += rows[i.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) {
                    out[y * w + x] = sum * norm
                    sum += rows[(y + r + 1).coerceAtMost(h - 1) * w + x] - rows[(y - r).coerceAtLeast(0) * w + x]
                }
            }
        }
        return out
    }

    fun apply(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        if (w < 32 || h < 32) return source
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)

        // карта «где доверять ИИ» в четверть разрешения
        val sw = w / 4
        val sh = h / 4
        val luma = FloatArray(sw * sh) {
            val bx = (it % sw) * 4
            val by = (it / sw) * 4
            var sum = 0f
            for (y in 0 until 4) for (x in 0 until 4) {
                val p = pixels[(by + y) * w + bx + x]
                sum += 0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)
            }
            sum / 16f
        }
        val blurred = box(box(luma, sw, sh, 2), sw, sh, 2)
        val gradient = FloatArray(sw * sh) {
            val x = it % sw
            val y = it / sw
            val gx = (blurred[y * sw + minOf(x + 1, sw - 1)] - blurred[y * sw + maxOf(x - 1, 0)]) * 0.5f
            val gy = (blurred[minOf(y + 1, sh - 1) * sw + x] - blurred[maxOf(y - 1, 0) * sw + x]) * 0.5f
            sqrt(gx * gx + gy * gy)
        }
        val edges = box(gradient, sw, sh, 2)
        val mask = FloatArray(sw * sh) {
            val floor = 0.08f + 0.84f * smooth(35f, 120f, blurred[it])
            floor + (1f - floor) * smooth(1.5f, 5f, edges[it])
        }

        val result = IntArray(w * h) { 0xFF shl 24 }
        for (c in 0 until 3) {
            val shift = 16 - 8 * c
            val channel = FloatArray(w * h) { ((pixels[it] shr shift) and 255).toFloat() }
            val base = box(box(channel, w, h, 2), w, h, 2)
            Parallel.forRange(h) { from, until ->
                for (y in from until until) {
                    val fy = ((y + 0.5f) / 4f - 0.5f).coerceIn(0f, sh - 1f)
                    val y0 = fy.toInt()
                    val y1 = minOf(y0 + 1, sh - 1)
                    val ty = fy - y0
                    for (x in 0 until w) {
                        val fx = ((x + 0.5f) / 4f - 0.5f).coerceIn(0f, sw - 1f)
                        val x0 = fx.toInt()
                        val x1 = minOf(x0 + 1, sw - 1)
                        val tx = fx - x0
                        val m = (mask[y0 * sw + x0] * (1 - tx) + mask[y0 * sw + x1] * tx) * (1 - ty) +
                            (mask[y1 * sw + x0] * (1 - tx) + mask[y1 * sw + x1] * tx) * ty
                        val i = y * w + x
                        val value = (base[i] + m * (channel[i] - base[i]) + 0.5f).toInt().coerceIn(0, 255)
                        result[i] = result[i] or (value shl shift)
                    }
                }
            }
        }
        return Bitmap.createBitmap(result, w, h, Bitmap.Config.ARGB_8888)
    }
}
