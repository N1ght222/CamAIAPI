package com.example.camaiapi.process

import android.graphics.Bitmap

/**
 * Подгоняет яркость и контраст снимка под то, что человек видел на видоискателе.
 * Без этого в тумане и при ярком фоне фото выходило темнее и блёклее.
 */
object ToneMatch {
    private val points = floatArrayOf(0.01f, 0.10f, 0.25f, 0.50f, 0.75f, 0.90f, 0.99f)

    private fun luma(p: Int): Int =
        (((p shr 16) and 255) * 77 + ((p shr 8) and 255) * 150 + (p and 255) * 29) shr 8

    private fun percentiles(bitmap: Bitmap): IntArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val histogram = IntArray(256)
        var total = 0
        for (i in pixels.indices step 3) {
            histogram[luma(pixels[i])]++
            total++
        }
        var sum = 0
        var next = 0
        val result = IntArray(points.size)
        for (v in 0 until 256) {
            sum += histogram[v]
            while (next < points.size && sum >= points[next] * total) result[next++] = v
        }
        return result
    }

    fun apply(photo: Bitmap, reference: Bitmap): Bitmap {
        val wanted = percentiles(reference)
        // тёмную сцену мы осветляем намеренно, под видоискатель её не затемняем
        if (wanted[3] < 45) return photo
        val current = percentiles(photo)

        // кривая по опорным точкам: не убывает и не слишком крутая
        val xs = mutableListOf(0f)
        val ys = mutableListOf(0f)
        for (i in points.indices) {
            val x = current[i].toFloat()
            if (x <= xs.last() + 1f || x >= 254f) continue
            val y = x + 0.85f * (wanted[i] - x)
            ys.add(y.coerceIn(ys.last(), ys.last() + 2.5f * (x - xs.last())))
            xs.add(x)
        }
        xs.add(255f)
        ys.add(255f)
        val gain = FloatArray(256)
        var segment = 0
        for (v in 0 until 256) {
            while (segment < xs.size - 2 && v > xs[segment + 1]) segment++
            val t = (v - xs[segment]) / (xs[segment + 1] - xs[segment])
            gain[v] = (ys[segment] + (ys[segment + 1] - ys[segment]) * t) / maxOf(v, 1)
        }

        val w = photo.width
        val h = photo.height
        val pixels = IntArray(w * h)
        photo.getPixels(pixels, 0, w, 0, 0, w, h)
        Parallel.forRange(h) { from, until ->
            for (i in from * w until until * w) {
                val p = pixels[i]
                val k = gain[luma(p)]
                val r = (((p shr 16) and 255) * k + 0.5f).toInt().coerceAtMost(255)
                val g = (((p shr 8) and 255) * k + 0.5f).toInt().coerceAtMost(255)
                val b = ((p and 255) * k + 0.5f).toInt().coerceAtMost(255)
                pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
