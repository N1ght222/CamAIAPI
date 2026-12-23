package com.example.camaiapi.process

import kotlin.math.exp

/**
 * Многокадровое сверхразрешение (идея Super Res Zoom): каждый пиксель Байера каждого кадра кладётся
 * на сетку полного разрешения RAW с учётом субпиксельного сдвига от дрожания рук.
 * [x0], [y0], [w], [h] — вырезаемая область в пикселях RAW.
 */
internal class SuperRes(private val x0: Int, private val y0: Int, private val w: Int, private val h: Int) {
    private val acc = FloatArray(w * h * 6) // суммы R, G, B и их веса
    private val kernel = FloatArray(256) { exp(-(it / 32f) / 0.72f) } // гаусс, σ = 0.6 px

    /** [motion]: на квадрат 2x2 — сдвиг dx, dy (в квадратах) и вес; null — опорный кадр. */
    fun add(r: RawReader, motion: FloatArray?, shiftX: Float = 0f, shiftY: Float = 0f) {
        val qw = r.qw
        val maxX = r.qw * 2
        val maxY = r.qh * 2
        Parallel.forRange(h) { from, until ->
            for (y in from until until) for (x in 0 until w) {
                val ax = x0 + x
                val ay = y0 + y
                var px = ax + shiftX
                var py = ay + shiftY
                var frameWeight = 1f
                if (motion != null) {
                    val m = ((ay / 2) * qw + ax / 2) * 3
                    px += 2f * motion[m]
                    py += 2f * motion[m + 1]
                    frameWeight = motion[m + 2]
                }
                if (frameWeight <= 0f) continue
                val cx = (px + 0.5f).toInt()
                val cy = (py + 0.5f).toInt()
                val o = (y * w + x) * 6
                for (sy in cy - 1..cy + 1) {
                    if (sy < 0 || sy >= maxY) continue
                    for (sx in cx - 1..cx + 1) {
                        if (sx < 0 || sx >= maxX) continue
                        val d2 = (sx - px) * (sx - px) + (sy - py) * (sy - py)
                        val wt = frameWeight * kernel[(d2 * 32f).toInt().coerceAtMost(255)]
                        val c = r.channelAt(sx, sy)
                        val k = if (c == 0) 0 else if (c == 3) 2 else 1
                        acc[o + k] += wt * r.pixel(sx, sy, c)
                        acc[o + 3 + k] += wt
                    }
                }
            }
        }
    }

    fun toImage(): QuadImage {
        val out = FloatArray(w * h * 4)
        for (i in 0 until w * h) {
            val o = i * 6
            val g = acc[o + 1] / maxOf(acc[o + 4], 1e-6f)
            out[i * 4] = acc[o] / maxOf(acc[o + 3], 1e-6f)
            out[i * 4 + 1] = g
            out[i * 4 + 2] = g
            out[i * 4 + 3] = acc[o + 2] / maxOf(acc[o + 5], 1e-6f)
        }
        return QuadImage(w, h, out)
    }
}
