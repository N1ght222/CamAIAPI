package com.example.camaiapi.process

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Шумодав по яркости и цвету. Без Android-классов.
 * Уровень шума не берётся из паспорта камеры, а измеряется по самой картинке (устойчивая медиана остатков
 * по ячейкам яркости) — поэтому работает и после слияния кадров, и с любой камерой.
 */
object Denoise {

    private const val BINS = 16
    private const val LUT = 1024

    /** Таблица σ шума (в линейных единицах) в зависимости от sqrt(яркости): индекс = sqrt(y) * (LUT-1). */
    fun estimateSigma(y: FloatArray, w: Int, h: Int): FloatArray {
        val counts = IntArray(BINS)
        val step = 3
        for (yy in 1 until h - 1 step step) for (xx in 1 until w - 1 step step) {
            counts[binOf(y[yy * w + xx])]++
        }
        val samples = Array(BINS) { FloatArray(counts[it]) }
        val fill = IntArray(BINS)
        for (yy in 1 until h - 1 step step) for (xx in 1 until w - 1 step step) {
            val i = yy * w + xx
            val c = y[i]
            val res = c - 0.25f * (y[i - 1] + y[i + 1] + y[i - w] + y[i + w])
            val b = binOf(c)
            samples[b][fill[b]++] = if (res < 0) -res else res
        }
        val sigma = FloatArray(BINS) { Float.NaN }
        for (b in 0 until BINS) {
            if (counts[b] < (w * h / 200).coerceIn(20, 150)) continue
            samples[b].sort()
            val med = samples[b][counts[b] / 2]
            // MAD -> σ; остаток "пиксель - среднее 4 соседей" имеет дисперсию 1.25 σ²
            sigma[b] = 1.4826f * med / sqrt(1.25f)
        }
        // заполняем пропуски ближайшими известными значениями
        var lastKnown = Float.NaN
        for (b in 0 until BINS) if (!sigma[b].isNaN()) { if (lastKnown.isNaN()) for (k in 0 until b) sigma[k] = sigma[b]; lastKnown = sigma[b] } else if (!lastKnown.isNaN()) sigma[b] = lastKnown
        if (sigma[0].isNaN()) for (b in 0 until BINS) sigma[b] = 0.01f
        // шум не убывает с яркостью
        for (b in 1 until BINS) sigma[b] = max(sigma[b], sigma[b - 1])
        for (b in 0 until BINS) sigma[b] = max(sigma[b], 1e-5f)
        // таблица с линейной интерполяцией между центрами ячеек
        return FloatArray(LUT) { i ->
            val t = i / (LUT - 1f) * BINS - 0.5f
            val b0 = t.toInt().coerceIn(0, BINS - 1)
            val b1 = (b0 + 1).coerceAtMost(BINS - 1)
            val f = (t - b0).coerceIn(0f, 1f)
            sigma[b0] * (1 - f) + sigma[b1] * f
        }
    }

    private fun binOf(v: Float): Int = (sqrt(max(v, 0f)).coerceAtMost(1f) * (BINS - 0.001f)).toInt()

    fun sigmaAt(lut: FloatArray, y: Float): Float =
        lut[(sqrt(max(y, 0f)).coerceAtMost(1f) * (LUT - 1)).toInt()]

    /** Билатеральный фильтр по яркости; порог различий = [strength] σ(яркости центра). Края (≫ σ) сохраняются. */
    fun lumaBilateral(y: FloatArray, w: Int, h: Int, sigmaLut: FloatArray, radius: Int, strength: Float): FloatArray {
        val out = FloatArray(w * h)
        val side = 2 * radius + 1
        val ss = radius * 0.6f
        val spatial = FloatArray(side * side) { k ->
            val dx = k % side - radius
            val dy = k / side - radius
            exp(-(dx * dx + dy * dy) / (2f * ss * ss))
        }
        val lut = FloatArray(257) { exp(-0.5f * it / 32f) } // exp(-u/2), u = (Δ/порог)^2, шаг 1/32
        Parallel.forRange(h) { from, until ->
        for (yy in from until until) {
            for (xx in 0 until w) {
                val ic = yy * w + xx
                val c = y[ic]
                val thr = max(sigmaAt(sigmaLut, c) * strength, 1e-6f)
                val inv = 1f / thr
                var sum = 0f
                var wsum = 0f
                var k = 0
                for (dy in -radius..radius) {
                    val sy = (yy + dy).coerceIn(0, h - 1) * w
                    for (dx in -radius..radius) {
                        val v = y[sy + (xx + dx).coerceIn(0, w - 1)]
                        val t = (v - c) * inv
                        val u = t * t
                        val wt = if (u >= 8f) 0f else lut[(u * 32f).toInt()] * spatial[k]
                        sum += wt * v
                        wsum += wt
                        k++
                    }
                }
                out[ic] = sum / wsum // центр всегда даёт вес > 0
            }
        }
        }
        return out
    }

    private fun half(v: FloatArray, w: Int, h: Int): FloatArray {
        val sw = (w + 1) / 2
        return FloatArray(sw * ((h + 1) / 2)) { k ->
            val x = (k % sw) * 2
            val y = (k / sw) * 2
            val x1 = minOf(x + 1, w - 1)
            val y1 = minOf(y + 1, h - 1)
            (v[y * w + x] + v[y * w + x1] + v[y1 * w + x] + v[y1 * w + x1]) * 0.25f
        }
    }

    /**
     * Многомасштабное подавление шума: на каждом уровне пирамиды детали слабее порога [thr] гасятся,
     * сильные (контуры) сохраняются. Убирает и мелкое зерно, и крупные пятна.
     */
    fun multiScale(v: FloatArray, w: Int, h: Int, thr: FloatArray, levels: Int): FloatArray {
        if (levels == 0 || w < 8 || h < 8) return v
        val sw = (w + 1) / 2
        val sh = (h + 1) / 2
        val small = half(v, w, h)
        val smallThr = half(thr, w, h)
        for (i in smallThr.indices) smallThr[i] *= 0.6f
        val clean = multiScale(small, sw, sh, smallThr, levels - 1)
        val out = FloatArray(w * h)
        Parallel.forRange(h) { from, until ->
            for (y in from until until) {
                val fy = (y * 0.5f - 0.25f).coerceIn(0f, sh - 1f)
                val y0 = fy.toInt()
                val y1 = minOf(y0 + 1, sh - 1)
                val ty = fy - y0
                for (x in 0 until w) {
                    val fx = (x * 0.5f - 0.25f).coerceIn(0f, sw - 1f)
                    val x0 = fx.toInt()
                    val x1 = minOf(x0 + 1, sw - 1)
                    val tx = fx - x0
                    val a = y0 * sw + x0
                    val b = y0 * sw + x1
                    val c = y1 * sw + x0
                    val d = y1 * sw + x1
                    val low = (small[a] * (1 - tx) + small[b] * tx) * (1 - ty) + (small[c] * (1 - tx) + small[d] * tx) * ty
                    val base = (clean[a] * (1 - tx) + clean[b] * tx) * (1 - ty) + (clean[c] * (1 - tx) + clean[d] * tx) * ty
                    val i = y * w + x
                    val detail = v[i] - low
                    val d2 = detail * detail
                    out[i] = base + detail * d2 / (d2 + thr[i] * thr[i] + 1e-12f)
                }
            }
        }
        return out
    }

    /** Цветоразности Cr=R-Y, Cb=B-Y в 4 раза меньшем разрешении, размытые с учётом яркостных границ. */
    class CoarseChroma(val cw: Int, val ch: Int, val cr: FloatArray, val cb: FloatArray, private val w: Int, private val h: Int) {
        /** Значение в пикселе (x, y) полного разрешения (билинейно). Пишет в out[0]=Cr, out[1]=Cb. */
        fun sample(x: Int, y: Int, out: FloatArray) {
            val fx = ((x + 0.5f) / 4f - 0.5f).coerceIn(0f, (cw - 1).toFloat())
            val fy = ((y + 0.5f) / 4f - 0.5f).coerceIn(0f, (ch - 1).toFloat())
            val x0 = fx.toInt()
            val y0 = fy.toInt()
            val x1 = (x0 + 1).coerceAtMost(cw - 1)
            val y1 = (y0 + 1).coerceAtMost(ch - 1)
            val tx = fx - x0
            val ty = fy - y0
            out[0] = (cr[y0 * cw + x0] * (1 - tx) + cr[y0 * cw + x1] * tx) * (1 - ty) +
                (cr[y1 * cw + x0] * (1 - tx) + cr[y1 * cw + x1] * tx) * ty
            out[1] = (cb[y0 * cw + x0] * (1 - tx) + cb[y0 * cw + x1] * tx) * (1 - ty) +
                (cb[y1 * cw + x0] * (1 - tx) + cb[y1 * cw + x1] * tx) * ty
        }
    }

    /**
     * [lin] — линейный RGB (3 числа на пиксель), [yOrig] — его яркость, [yDen] — яркость после шумодава
     * (служит направляющей: цвет не «протекает» через яркостные границы).
     */
    fun chromaCoarse(lin: FloatArray, yOrig: FloatArray, yDen: FloatArray, w: Int, h: Int, sigmaLut: FloatArray): CoarseChroma {
        val cw = (w + 3) / 4
        val ch = (h + 3) / 4
        val yc = FloatArray(cw * ch)
        val crc = FloatArray(cw * ch)
        val cbc = FloatArray(cw * ch)
        Parallel.forRange(ch) { from, until ->
        for (by in from until until) for (bx in 0 until cw) {
            var sy = 0f; var sr = 0f; var sb = 0f; var n = 0
            for (dy in 0 until 4) {
                val y = by * 4 + dy
                if (y >= h) break
                for (dx in 0 until 4) {
                    val x = bx * 4 + dx
                    if (x >= w) break
                    val i = y * w + x
                    sy += yDen[i]
                    sr += lin[i * 3] - yOrig[i]
                    sb += lin[i * 3 + 2] - yOrig[i]
                    n++
                }
            }
            val k = by * cw + bx
            yc[k] = sy / n; crc[k] = sr / n; cbc[k] = sb / n
        }
        }
        val radius = 3
        val side = 2 * radius + 1
        val spatial = FloatArray(side * side) { k ->
            val dx = k % side - radius
            val dy = k / side - radius
            exp(-(dx * dx + dy * dy) / (2f * 1.8f * 1.8f))
        }
        val ocr = FloatArray(cw * ch)
        val ocb = FloatArray(cw * ch)
        Parallel.forRange(ch) { from, until ->
        for (by in from until until) for (bx in 0 until cw) {
            val kc = by * cw + bx
            val c = yc[kc]
            // допуск по яркости: 15% от неё + несколько σ шума (после усреднения 4x4 шум в 4 раза меньше)
            val tol = max(0.15f * max(c, 0f) + 3f * sigmaAt(sigmaLut, c) * 0.5f, 1e-5f)
            var sr = 0f; var sb = 0f; var ws = 0f
            var k = 0
            for (dy in -radius..radius) {
                val yy = (by + dy).coerceIn(0, ch - 1)
                for (dx in -radius..radius) {
                    val kk = yy * cw + (bx + dx).coerceIn(0, cw - 1)
                    val t = (yc[kk] - c) / tol
                    val wt = exp(-0.5f * t * t) * spatial[k]
                    sr += wt * crc[kk]; sb += wt * cbc[kk]; ws += wt
                    k++
                }
            }
            ocr[kc] = sr / ws; ocb[kc] = sb / ws
        }
        }
        // крупные цветные пятна: многомасштабный проход по цвету
        val thr = FloatArray(cw * ch) { max(2f * sigmaAt(sigmaLut, yc[it]), 0.002f) }
        return CoarseChroma(cw, ch, multiScale(ocr, cw, ch, thr, 4), multiScale(ocb, cw, ch, thr, 4), w, h)
    }
}
