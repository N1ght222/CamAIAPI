package com.example.camaiapi.process

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Многокадровое сверхразрешение (идея Super Res Zoom): каждый пиксель Байера каждого кадра кладётся
 * на сетку полного разрешения RAW с учётом субпиксельного сдвига от дрожания рук.
 * После [prepare] ядро вытягивается вдоль контуров и сужается на низком ISO.
 * [x0], [y0], [w], [h] — вырезаемая область в пикселях RAW.
 */
internal class SuperRes(private val x0: Int, private val y0: Int, private val w: Int, private val h: Int) {
    private val acc = FloatArray(w * h * 6) // суммы R, G, B и их веса
    private val kernel = FloatArray(256) { maxOf(exp(-0.5f * it / 23f), 0.004f) }

    // форма ядра на квадрат 2x2: вес = exp(-(a*dx² + 2b*dx*dy + c*dy²) / 2)
    private val gridW = (w + 1) / 2
    private val gridH = (h + 1) / 2
    private val shape = FloatArray(gridW * gridH * 3) { if (it % 3 == 1) 0f else 4f } // круг, σ = 0.5 px

    /** Ширина ядра по ISO: на чистом кадре уже (резче), на шумном шире. */
    fun sigmaFor(iso: Int): Float {
        if (iso <= 0) return 0.5f
        val t = (ln(iso / 200f) / ln(8f)).coerceIn(0f, 1f)
        return 0.4f + 0.1f * t
    }

    /** По опорному кадру находит направление контуров (структурный тензор). */
    fun prepare(ref: RawReader, sigma: Float) {
        val qx = x0 / 2
        val qy = y0 / 2
        val gray = FloatArray(gridW * gridH) {
            val x = qx + it % gridW
            val y = qy + it / gridW
            (ref.read(0, x, y) + ref.read(1, x, y) + ref.read(2, x, y) + ref.read(3, x, y)) * 0.25f
        }
        val xx = FloatArray(gridW * gridH)
        val xy = FloatArray(gridW * gridH)
        val yy = FloatArray(gridW * gridH)
        for (y in 0 until gridH) for (x in 0 until gridW) {
            val i = y * gridW + x
            val gx = (gray[y * gridW + minOf(x + 1, gridW - 1)] - gray[y * gridW + maxOf(x - 1, 0)]) * 0.5f
            val gy = (gray[minOf(y + 1, gridH - 1) * gridW + x] - gray[maxOf(y - 1, 0) * gridW + x]) * 0.5f
            xx[i] = gx * gx
            xy[i] = gx * gy
            yy[i] = gy * gy
        }
        fun around(v: FloatArray, x: Int, y: Int): Float {
            var sum = 0f
            for (dy in -1..1) for (dx in -1..1) {
                sum += v[(y + dy).coerceIn(0, gridH - 1) * gridW + (x + dx).coerceIn(0, gridW - 1)]
            }
            return sum / 9f
        }
        val jxx = FloatArray(gridW * gridH) { around(xx, it % gridW, it / gridW) }
        val jxy = FloatArray(gridW * gridH) { around(xy, it % gridW, it / gridW) }
        val jyy = FloatArray(gridW * gridH) { around(yy, it % gridW, it / gridW) }
        val large = FloatArray(gridW * gridH) {
            val half = (jxx[it] + jyy[it]) * 0.5f
            val diff = (jxx[it] - jyy[it]) * 0.5f
            half + sqrt(diff * diff + jxy[it] * jxy[it])
        }
        // уровень «ровного» места: всё близкое к нему считаем шумом, а не контуром
        val sorted = large.copyOf()
        sorted.sort()
        val floor = sorted[sorted.size * 3 / 10] + 1e-9f
        for (i in large.indices) {
            val l1 = large[i]
            val l2 = maxOf(jxx[i] + jyy[i] - l1, 0f)
            val strength = l1 / (l1 + 4f * floor)
            val anisotropy = (sqrt(l1) - sqrt(l2)) / (sqrt(l1) + sqrt(l2) + 1e-9f)
            val t = (anisotropy * strength * 1.3f).coerceIn(0f, 1f)
            val across = sigma * (1f - 0.1f * t)
            val along = sigma * (1f + 0.5f * t)
            val angle = 0.5f * atan2(2f * jxy[i], jxx[i] - jyy[i])
            val nx = cos(angle)
            val ny = sin(angle)
            val ia = 1f / (across * across)
            val il = 1f / (along * along)
            shape[i * 3] = nx * nx * ia + ny * ny * il
            shape[i * 3 + 1] = nx * ny * (ia - il)
            shape[i * 3 + 2] = ny * ny * ia + nx * nx * il
        }
    }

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
                val k3 = ((y / 2) * gridW + x / 2) * 3
                val a = shape[k3]
                val b = shape[k3 + 1]
                val c2 = shape[k3 + 2]
                val cx = (px + 0.5f).toInt()
                val cy = (py + 0.5f).toInt()
                val o = (y * w + x) * 6
                for (sy in cy - 1..cy + 1) {
                    if (sy < 0 || sy >= maxY) continue
                    for (sx in cx - 1..cx + 1) {
                        if (sx < 0 || sx >= maxX) continue
                        val dx = sx - px
                        val dy = sy - py
                        val m = a * dx * dx + 2f * b * dx * dy + c2 * dy * dy
                        val wt = frameWeight * kernel[(m * 23f).toInt().coerceIn(0, 255)]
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
