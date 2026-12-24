package com.example.camaiapi.process

import android.graphics.Bitmap
import com.example.camaiapi.capture.RawBurstCaptureManager.RawFrame
import kotlin.math.exp
import kotlin.math.pow

/**
 * Режим «Луна»: находим яркий диск, складываем серию по нему и восстанавливаем резкость деконволюцией.
 * Ничего не подставляется из готовых картинок — только то, что снял сенсор.
 */
object Moon {

    /** [x], [y] — центр яркого пятна в пикселях RAW. */
    private class Blob(val x: Float, val y: Float, val peak: Float)

    class Result(val image: Bitmap, val ref: RawFrame, val report: String)

    fun peak(frame: RawFrame, zoom: Float): Float = find(RawReader(frame), zoom).peak

    /** Ищем только в области, которую человек видел при зуме, чтобы не цепляться за фонари. */
    private fun find(r: RawReader, zoom: Float): Blob {
        val w = (r.qw / zoom).toInt().coerceIn(minOf(200, r.qw), r.qw)
        val h = (r.qh / zoom).toInt().coerceIn(minOf(150, r.qh), r.qh)
        val x0 = (r.qw - w) / 2
        val y0 = (r.qh - h) / 2
        fun green(x: Int, y: Int) = (r.read(1, x, y) + r.read(2, x, y)) * 0.5f
        var peak = 0f
        for (y in y0 until y0 + h) for (x in x0 until x0 + w) peak = maxOf(peak, green(x, y))
        var sx = 0.0
        var sy = 0.0
        var sum = 0.0
        for (y in y0 until y0 + h) for (x in x0 until x0 + w) {
            val v = green(x, y) - 0.3f * peak
            if (v > 0f) { sx += v * x.toDouble(); sy += v * y.toDouble(); sum += v }
        }
        if (sum <= 0.0) return Blob(r.qw.toFloat(), r.qh.toFloat(), 0f)
        return Blob((sx / sum).toFloat() * 2f + 0.5f, (sy / sum).toFloat() * 2f + 0.5f, peak)
    }

    private fun sharpness(r: RawReader, blob: Blob): Double {
        val cx = (blob.x / 2).toInt()
        val cy = (blob.y / 2).toInt()
        var s = 0.0
        for (y in cy - 40..cy + 40) for (x in cx - 40..cx + 40) {
            val a = r.read(1, x, y)
            val dx = r.read(1, x + 1, y) - a
            val dy = r.read(1, x, y + 1) - a
            s += (dx * dx + dy * dy).toDouble()
        }
        return s
    }

    fun stack(frames: List<RawFrame>, zoom: Float, onProgress: (Float) -> Unit): Result? {
        if (frames.isEmpty()) return null
        val readers = frames.map { RawReader(it) }
        val blobs = readers.map { find(it, zoom) }
        val score = readers.indices.map { sharpness(readers[it], blobs[it]) }
        val best = score.indices.maxByOrNull { score[it] } ?: 0
        val center = blobs[best]
        if (center.peak < 0.05f) return null
        // светлый фон (день, лампа во весь кадр) — это не ночная луна: пусть идёт обычная обработка
        val sky = FloatArray((readers[best].qw / 8) * (readers[best].qh / 8)) {
            val across = readers[best].qw / 8
            readers[best].read(1, it % across * 8, it / across * 8)
        }
        sky.sort()
        if (sky[sky.size / 2] > 0.25f * center.peak) return null

        val fullW = frames[best].width
        val fullH = frames[best].height
        val cw = ((fullW / zoom).toInt() and 1.inv()).coerceIn(128, fullW)
        val ch = ((fullH / zoom).toInt() and 1.inv()).coerceIn(96, fullH)
        val x0 = ((center.x - cw / 2).toInt() and 1.inv()).coerceIn(0, fullW - cw)
        val y0 = ((center.y - ch / 2).toInt() and 1.inv()).coerceIn(0, fullH - ch)

        val stack = SuperRes(x0, y0, cw, ch)
        stack.add(readers[best], null)
        var used = 1
        for (i in frames.indices) {
            // смазанные кадры и кадры без луны не берём
            if (i != best && score[i] >= 0.5 * score[best] && blobs[i].peak > 0.5f * center.peak) {
                stack.add(readers[i], null, blobs[i].x - center.x, blobs[i].y - center.y)
                used++
            }
            onProgress(0.7f * (i + 1) / frames.size)
        }
        val image = develop(stack.toImage(), frames[best], onProgress)
        return Result(image, frames[best], "Луна: сложено $used из ${frames.size} кадров\n")
    }

    private fun develop(img: QuadImage, meta: RawFrame, onProgress: (Float) -> Unit): Bitmap {
        val w = img.width
        val h = img.height
        val n = w * h
        val d = img.data
        val neutral = meta.neutralColorPoint
        val gainR = if (neutral != null && neutral[0] > 0f) neutral[1] / neutral[0] else 1.9f
        val gainB = if (neutral != null && neutral[2] > 0f) neutral[1] / neutral[2] else 1.6f
        val lum = FloatArray(n) { (d[it * 4] * gainR + 2f * d[it * 4 + 1] + d[it * 4 + 3] * gainB) / 4f }
        val sorted = lum.copyOf()
        sorted.sort()
        val black = sorted[n / 2] // небо занимает почти весь кадр
        val white = maxOf(sorted[n - 6], black + 0.05f)
        val observed = FloatArray(n) { ((lum[it] - black) / (white - black)).coerceIn(0f, 1f) }

        // Ричардсон — Люси: обращаем размытие оптики
        val estimate = observed.copyOf()
        repeat(12) { step ->
            val blurred = blur(estimate, w, h)
            val ratio = FloatArray(n) { observed[it] / (blurred[it] + 0.002f) }
            val correction = blur(ratio, w, h)
            for (i in 0 until n) estimate[i] = (estimate[i] * correction[i]).coerceIn(0f, 1.2f)
            onProgress(0.7f + 0.3f * (step + 1) / 12f)
        }

        // цвет луны берём средний по диску: без цветного шума
        var r = 0f
        var b = 0f
        var total = 0f
        for (i in 0 until n) if (observed[i] > 0.3f) {
            r += d[i * 4] * gainR; b += d[i * 4 + 3] * gainB; total += lum[i]
        }
        val tintR = if (total > 0f) (r / total).coerceIn(0.85f, 1.15f) else 1f
        val tintB = if (total > 0f) (b / total).coerceIn(0.85f, 1.15f) else 1f

        fun gamma(v: Float): Int = (v.coerceIn(0f, 1f).pow(1f / 2.2f) * 255f + 0.5f).toInt()
        val pixels = IntArray(n) {
            val v = estimate[it] * 0.85f
            (0xFF shl 24) or (gamma(v * tintR) shl 16) or (gamma(v) shl 8) or gamma(v * tintB)
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun blur(v: FloatArray, w: Int, h: Int): FloatArray {
        val kernel = FloatArray(7) { exp(-(it - 3) * (it - 3) / (2f * 1.2f * 1.2f)) }
        val sum = kernel.sum()
        for (i in kernel.indices) kernel[i] /= sum
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        Parallel.forRange(h) { from, until ->
            for (y in from until until) for (x in 0 until w) {
                var s = 0f
                for (i in 0 until 7) s += kernel[i] * v[y * w + (x + i - 3).coerceIn(0, w - 1)]
                tmp[y * w + x] = s
            }
        }
        Parallel.forRange(h) { from, until ->
            for (y in from until until) for (x in 0 until w) {
                var s = 0f
                for (i in 0 until 7) s += kernel[i] * tmp[(y + i - 3).coerceIn(0, h - 1) * w + x]
                out[y * w + x] = s
            }
        }
        return out
    }
}
