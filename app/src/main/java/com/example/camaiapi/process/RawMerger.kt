package com.example.camaiapi.process

import com.example.camaiapi.capture.RawBurstCaptureManager.RawFrame
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Слияние серии RAW-кадров в духе HDR+ / Night Sight (упрощённо, на CPU):
 *  1. опорным берём самый резкий кадр (меньше смаза от рук);
 *  2. остальные выравниваем по опорному: пирамида из 4 уровней, плитки 16x16, поиск от грубого к точному,
 *     субпиксельное уточнение параболой, смещение между плитками интерполируется;
 *  3. усредняем с весами: где кадр после выравнивания совпал с опорным в пределах шума сенсора
 *     (SENSOR_NOISE_PROFILE) — берём почти целиком, где расходится (движение, ошибка выравнивания) — отбрасываем.
 * Работа идёт на половинном разрешении (квадраты Байера 2x2), чтобы не ломать порядок цветов.
 */
object RawMerger {

    class Result(
        val image: QuadImage,
        val ref: RawFrame,
        val framesUsed: Int,
        val report: String,
        /** Вырезанная область (u0, v0, ширина, высота в долях кадра) или null без зума. */
        val crop: FloatArray?
    )

    private const val TILE = 16
    private const val LEVELS = 4

    private class Gray(val w: Int, val h: Int, val d: FloatArray)

    private class Field(val tx: Int, val ty: Int, val dx: FloatArray, val dy: FloatArray)

    private class Noise(val s: FloatArray, val o: FloatArray, val scale2: Float, val kappa: Float, val fromProfile: Boolean)

    /**
     * [frames] будет опустошён по ходу (кроме возвращаемого опорного кадра), чтобы вовремя освобождать память.
     * [maxFrames] — сколько кадров максимум использовать (по доступной памяти).
     */
    fun merge(
        frames: MutableList<RawFrame>,
        maxFrames: Int = Int.MAX_VALUE,
        zoom: Float = 1f,
        onProgress: (Float) -> Unit = {}
    ): Result {
        require(frames.isNotEmpty()) { "нет кадров" }
        val ref = frames.removeAt(sharpestIndex(frames))
        while (frames.size > maxFrames - 1 && frames.isNotEmpty()) frames.removeAt(frames.lastIndex)

        val refR = RawReader(ref)
        val qw = refR.qw
        val qh = refR.qh
        val acc = FloatArray(qw * qh * 4)
        val wsum = FloatArray(qw * qh)
        Parallel.forRange(qh) { from, until ->
            for (by in from until until) for (bx in 0 until qw) {
                val i = by * qw + bx
                for (c in 0 until 4) acc[i * 4 + c] = refR.read(c, bx, by)
                wsum[i] = 1f
            }
        }

        // область зума в пикселях RAW (чётные, чтобы не сбить порядок Байера)
        val zoomed = zoom > 1.001f
        val cw = ((ref.width / zoom).toInt() and 1.inv()).coerceAtLeast(32)
        val ch = ((ref.height / zoom).toInt() and 1.inv()).coerceAtLeast(24)
        val x0 = ((ref.width - cw) / 2) and 1.inv()
        val y0 = ((ref.height - ch) / 2) and 1.inv()
        val superRes = if (zoom >= 2f) SuperRes(x0, y0, cw, ch) else null
        superRes?.let { it.prepare(refR, it.sigmaFor(ref.isoSensitivity)) }
        superRes?.add(refR, null)
        val motion = if (superRes != null) FloatArray(qw * qh * 3) else null

        val noise = noiseModel(ref, refR)
        var used = 1
        var rejected = 0.0
        var shiftSum = 0.0
        var shiftN = 0
        if (frames.isNotEmpty()) {
            val refPyr = pyramid(grayOf(refR))
            val total = frames.size
            while (frames.isNotEmpty()) {
                val f = frames.removeAt(0) // убираем из списка — память кадра освободится после итерации
                val r = try { RawReader(f) } catch (e: Exception) { continue }
                if (r.qw != qw || r.qh != qh) continue
                val field = align(refPyr, pyramid(grayOf(r)))
                motion?.fill(0f)
                rejected += mergeInto(acc, wsum, refR, r, field, noise, motion)
                superRes?.add(r, motion)
                for (k in field.dx.indices) { shiftSum += sqrt((field.dx[k] * field.dx[k] + field.dy[k] * field.dy[k]).toDouble()); shiftN++ }
                used++
                onProgress((total - frames.size).toFloat() / total)
            }
        }
        Parallel.forRange(qh) { from, until ->
            for (i in from * qw until until * qw) {
                val inv = 1f / wsum[i]
                for (c in 0 until 4) acc[i * 4 + c] *= inv
            }
        }
        val rej = if (used > 1) 100.0 * rejected / ((used - 1).toDouble() * qw * qh) else 0.0
        val shift = if (shiftN > 0) shiftSum / shiftN else 0.0
        val report = "Слияние: $used кадр(ов), сдвиг ≈ %.1f px, отброшено %.1f%% пикселей, шум ×%.2f%s".format(
            shift * 2, rej, noise.kappa, if (noise.fromProfile) "" else " (без профиля камеры)"
        )
        val image = when {
            superRes != null -> superRes.toImage()
            zoomed -> {
                val w = cw / 2
                val h = ch / 2
                val part = FloatArray(w * h * 4)
                for (y in 0 until h) System.arraycopy(acc, ((y0 / 2 + y) * qw + x0 / 2) * 4, part, y * w * 4, w * 4)
                QuadImage(w, h, part)
            }
            else -> QuadImage(qw, qh, acc)
        }
        val crop = if (!zoomed) null else floatArrayOf(
            x0.toFloat() / ref.width, y0.toFloat() / ref.height,
            cw.toFloat() / ref.width, ch.toFloat() / ref.height
        )
        return Result(image, ref, used, report, crop)
    }

    // ---------- вспомогательное ----------

    /** Номер самого резкого кадра серии (0, если кадр один или список пуст). */
    fun sharpestIndex(frames: List<RawFrame>): Int {
        if (frames.size < 2) return 0
        val score = DoubleArray(frames.size)
        Parallel.forRange(frames.size) { from, until ->
            for (i in from until until) score[i] = sharpness(RawReader(frames[i]))
        }
        var best = 0
        for (i in score.indices) if (score[i] > score[best]) best = i
        return best
    }

    private fun grayOf(r: RawReader): Gray {
        val d = FloatArray(r.qw * r.qh)
        Parallel.forRange(r.qh) { from, until ->
            for (by in from until until) for (bx in 0 until r.qw) {
                d[by * r.qw + bx] =
                    (r.read(0, bx, by) + r.read(1, bx, by) + r.read(2, bx, by) + r.read(3, bx, by)) * 0.25f
            }
        }
        return Gray(r.qw, r.qh, d)
    }

    private fun sharpness(r: RawReader): Double {
        var s = 0.0
        for (by in 2 until r.qh - 2 step 8) for (bx in 2 until r.qw - 2 step 8) {
            val a = r.read(1, bx, by)
            val dx = r.read(1, bx + 1, by) - a
            val dy = r.read(1, bx, by + 1) - a
            s += (dx * dx + dy * dy).toDouble()
        }
        return s
    }

    private fun down(g: Gray): Gray {
        val w2 = (g.w + 1) / 2
        val h2 = (g.h + 1) / 2
        val d = FloatArray(w2 * h2)
        Parallel.forRange(h2) { from, until ->
            for (y in from until until) {
            val y0 = 2 * y
            val y1 = min(2 * y + 1, g.h - 1)
            for (x in 0 until w2) {
                val x0 = 2 * x
                val x1 = min(2 * x + 1, g.w - 1)
                d[y * w2 + x] = (g.d[y0 * g.w + x0] + g.d[y0 * g.w + x1] + g.d[y1 * g.w + x0] + g.d[y1 * g.w + x1]) * 0.25f
            }
            }
        }
        return Gray(w2, h2, d)
    }

    private fun pyramid(g0: Gray): List<Gray> {
        val out = ArrayList<Gray>(LEVELS)
        out.add(g0)
        for (l in 1 until LEVELS) out.add(down(out[l - 1]))
        return out
    }

    // ---------- шум ----------

    /**
     * Модель шума: дисперсия = S * x + O (x — нормированный сигнал), по каналам [R, G1, G2, B].
     * Если камера её не отдала — берём постоянный шум. В обоих случаях сверяем с реальным шумом кадра
     * (по остаткам "пиксель минус среднее четырёх соседей того же цвета") и подгоняем масштаб.
     */
    private fun noiseModel(ref: RawFrame, r: RawReader): Noise {
        val s = FloatArray(4)
        val o = FloatArray(4)
        val np = ref.noiseProfile
        val fromProfile = np != null && np.size >= 8
        for (c in 0 until 4) {
            if (fromProfile) {
                val idx = r.cdy[c] * 2 + r.cdx[c]
                s[c] = np!![2 * idx].toFloat()
                o[c] = np[2 * idx + 1].toFloat()
            } else {
                s[c] = 0f
                o[c] = 1e-4f
            }
        }
        val cap = ((r.qh / 5) + 1) * ((r.qw / 5) + 1) * 4
        val zs = FloatArray(cap)
        var n = 0
        for (by in 1 until r.qh - 1 step 5) for (bx in 1 until r.qw - 1 step 5) for (c in 0 until 4) {
            if (n >= cap) break
            val v = r.read(c, bx, by)
            val m4 = (r.read(c, bx - 1, by) + r.read(c, bx + 1, by) + r.read(c, bx, by - 1) + r.read(c, bx, by + 1)) * 0.25f
            val pred = (s[c] * max((v + 4f * m4) / 5f, 0f) + o[c]) * 1.25f
            if (pred <= 0f) continue
            zs[n++] = abs(v - m4) / sqrt(pred)
        }
        var kappa = 1f
        if (n >= 100) {
            val a = zs.copyOf(n)
            a.sort()
            kappa = a[n / 2] / 0.6745f
        }
        kappa = if (fromProfile) kappa.coerceIn(0.5f, 2.5f) else kappa.coerceIn(0.01f, 100f)
        // 2 — разность двух независимых кадров; 1.3 — запас на неидеальность модели
        return Noise(s, o, 2f * kappa * kappa * 1.3f, kappa, fromProfile)
    }

    // ---------- выравнивание ----------

    private fun sad(r: Gray, c: Gray, x0: Int, y0: Int, tw: Int, th: Int, dx: Int, dy: Int, limit: Float): Float {
        var s = 0f
        val inside = x0 + dx >= 0 && x0 + tw - 1 + dx < c.w
        for (y in 0 until th) {
            val ry = y0 + y
            val cy = (ry + dy).coerceIn(0, c.h - 1)
            val rb = ry * r.w + x0
            val cb = cy * c.w
            if (inside) {
                val cOff = cb + x0 + dx
                for (x in 0 until tw) s += abs(r.d[rb + x] - c.d[cOff + x])
            } else {
                for (x in 0 until tw) s += abs(r.d[rb + x] - c.d[cb + (x0 + x + dx).coerceIn(0, c.w - 1)])
            }
            if (s >= limit) return s
        }
        return s
    }

    private fun align(ref: List<Gray>, cur: List<Gray>): Field {
        var prevDx: IntArray? = null
        var prevDy: IntArray? = null
        var prevTx = 0
        var prevTy = 0
        var lastTx = 0
        var lastTy = 0
        for (lvl in LEVELS - 1 downTo 0) {
            val rg = ref[lvl]
            val cg = cur[lvl]
            val tx = (rg.w + TILE - 1) / TILE
            val ty = (rg.h + TILE - 1) / TILE
            val ndx = IntArray(tx * ty)
            val ndy = IntArray(tx * ty)
            val radius = if (lvl == LEVELS - 1) 4 else 2
            val pdx = prevDx
            val pdy = prevDy
            val ptx = prevTx
            val pty = prevTy
            Parallel.forRange(ty) { from, until ->
            for (j in from until until) for (i in 0 until tx) {
                var px = 0
                var py = 0
                if (pdx != null && pdy != null) {
                    val pi = min(i / 2, ptx - 1)
                    val pj = min(j / 2, pty - 1)
                    px = pdx[pj * ptx + pi] * 2
                    py = pdy[pj * ptx + pi] * 2
                }
                val x0 = i * TILE
                val y0 = j * TILE
                val tw = min(TILE, rg.w - x0)
                val th = min(TILE, rg.h - y0)
                var best = Float.MAX_VALUE
                var bx = px
                var by = py
                for (dy in -radius..radius) for (dx in -radius..radius) {
                    val s = sad(rg, cg, x0, y0, tw, th, px + dx, py + dy, best)
                    if (s < best) { best = s; bx = px + dx; by = py + dy }
                }
                ndx[j * tx + i] = bx
                ndy[j * tx + i] = by
            }
            }
            prevDx = ndx; prevDy = ndy; prevTx = tx; prevTy = ty
            lastTx = tx; lastTy = ty
        }
        // субпиксельное уточнение на самом подробном уровне
        val g0r = ref[0]
        val g0c = cur[0]
        val fdx = FloatArray(lastTx * lastTy)
        val fdy = FloatArray(lastTx * lastTy)
        val idx = prevDx!!
        val idy = prevDy!!
        val fineTx = lastTx
        Parallel.forRange(lastTy) { from, until ->
        for (j in from until until) for (i in 0 until fineTx) {
            val k = j * fineTx + i
            val bx = idx[k]
            val by = idy[k]
            val x0 = i * TILE
            val y0 = j * TILE
            val tw = min(TILE, g0r.w - x0)
            val th = min(TILE, g0r.h - y0)
            val inf = Float.MAX_VALUE
            val s0 = sad(g0r, g0c, x0, y0, tw, th, bx, by, inf)
            val xm = sad(g0r, g0c, x0, y0, tw, th, bx - 1, by, inf)
            val xp = sad(g0r, g0c, x0, y0, tw, th, bx + 1, by, inf)
            val ym = sad(g0r, g0c, x0, y0, tw, th, bx, by - 1, inf)
            val yp = sad(g0r, g0c, x0, y0, tw, th, bx, by + 1, inf)
            val dxd = xm - 2f * s0 + xp
            val dyd = ym - 2f * s0 + yp
            val sx = if (dxd > 1e-9f) (0.5f * (xm - xp) / dxd).coerceIn(-0.5f, 0.5f) else 0f
            val sy = if (dyd > 1e-9f) (0.5f * (ym - yp) / dyd).coerceIn(-0.5f, 0.5f) else 0f
            fdx[k] = bx + sx
            fdy[k] = by + sy
        }
        }
        return Field(lastTx, lastTy, fdx, fdy)
    }

    // ---------- слияние ----------

    /** Добавляет кадр [cur], выровненный по [field], в накопитель. Возвращает число отброшенных пикселей. */
    private fun mergeInto(
        acc: FloatArray, wsum: FloatArray,
        ref: RawReader, cur: RawReader, field: Field, noise: Noise, motion: FloatArray?
    ): Long {
        val qw = ref.qw
        val qh = ref.qh
        // интерполяция смещения между центрами плиток
        val colI0 = IntArray(qw); val colI1 = IntArray(qw); val colT = FloatArray(qw)
        for (x in 0 until qw) {
            val fx = (x - (TILE - 1) / 2f) / TILE
            val i0 = floor(fx).toInt().coerceIn(0, field.tx - 1)
            colI0[x] = i0
            colI1[x] = min(i0 + 1, field.tx - 1)
            colT[x] = if (fx < 0f) 0f else (fx - floor(fx)).let { if (i0 >= field.tx - 1) 0f else it }
        }
        val total = AtomicLong()
        val ns2 = noise.scale2
        Parallel.forRange(qh) { from, until ->
        val rv = FloatArray(4)
        val cv = FloatArray(4)
        var rejected = 0L
        for (y in from until until) {
            val fy = (y - (TILE - 1) / 2f) / TILE
            val j0 = floor(fy).toInt().coerceIn(0, field.ty - 1)
            val j1 = min(j0 + 1, field.ty - 1)
            val ty = if (fy < 0f || j0 >= field.ty - 1) 0f else fy - floor(fy)
            for (x in 0 until qw) {
                val i0 = colI0[x]; val i1 = colI1[x]; val tx = colT[x]
                val a = j0 * field.tx
                val b = j1 * field.tx
                val dx = (field.dx[a + i0] * (1 - tx) + field.dx[a + i1] * tx) * (1 - ty) +
                    (field.dx[b + i0] * (1 - tx) + field.dx[b + i1] * tx) * ty
                val dy = (field.dy[a + i0] * (1 - tx) + field.dy[a + i1] * tx) * (1 - ty) +
                    (field.dy[b + i0] * (1 - tx) + field.dy[b + i1] * tx) * ty
                val sx = x + dx
                val sy = y + dy
                // за краем кадра данных нет — не размазываем крайние пиксели, просто не берём этот кадр
                if (sx < 0f || sy < 0f || sx > qw - 1f || sy > qh - 1f) { rejected++; continue }
                for (c in 0 until 4) rv[c] = ref.read(c, x, y)
                cur.sample4(sx, sy, cv)
                // ошибка выравнивания пропорциональна градиенту опорного кадра
                val gx = (ref.read(1, x + 1, y) - ref.read(1, x - 1, y)) * 0.5f
                val gy = (ref.read(1, x, y + 1) - ref.read(1, x, y - 1)) * 0.5f
                val g2 = (gx * gx + gy * gy) * 0.1225f // (0.35 px)^2
                var t = 0f
                for (c in 0 until 4) {
                    val v = max(rv[c], 0f)
                    val varN = (noise.s[c] * v + noise.o[c]) * ns2 + g2
                    val dl = cv[c] - rv[c]
                    t += dl * dl / varN
                }
                t *= 0.25f
                val w = if (t <= 2f) 1f else if (t >= 7f) 0f else (7f - t) / 5f
                if (w < 0.5f) rejected++
                val i = y * qw + x
                if (motion != null) {
                    motion[i * 3] = dx
                    motion[i * 3 + 1] = dy
                    motion[i * 3 + 2] = w
                }
                if (w > 0f) {
                    acc[i * 4] += w * cv[0]
                    acc[i * 4 + 1] += w * cv[1]
                    acc[i * 4 + 2] += w * cv[2]
                    acc[i * 4 + 3] += w * cv[3]
                    wsum[i] += w
                }
            }
        }
        total.addAndGet(rejected)
        }
        return total.get()
    }
}
