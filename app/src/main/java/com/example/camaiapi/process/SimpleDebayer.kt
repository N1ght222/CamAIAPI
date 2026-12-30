package com.example.camaiapi.process

import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.params.ColorSpaceTransform
import com.example.camaiapi.capture.RawBurstCaptureManager.RawFrame
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

/**
 * Проявка RAW в картинку: из квадратов 2x2 (одного кадра или результата слияния серии) получаем sRGB.
 *
 *  1. виньетирование по LensShadingMap; 2. баланс белого по NEUTRAL_COLOR_POINT (или grey-world);
 *  3. камера -> линейный sRGB (ForwardMatrix1/2, см. ColorMath); значения остаются со знаком — без смещения в тенях;
 *  4. шумодав: билатеральный по яркости + размытие цвета (уровень шума измеряется по картинке);
 *  5. авто-экспозиция (подтяжка теней), мягкая кривая светов, гамма sRGB; в глубоких тенях цвет приглушается.
 */
object SimpleDebayer {

    class Options(
        /** Ночной режим: сильнее подтяжка теней и сильнее шумодав. */
        val night: Boolean = false,
        val denoise: Boolean = true,
        /** Минимальная подтяжка: компенсирует намеренный недосвет серии (защита светов). */
        val minGain: Float = 1f,
        /** Область кадра при зуме (u0, v0, ширина, высота в долях) — для карты виньетирования. */
        val crop: FloatArray? = null,
        /** Сила шумодава. Перед ИИ ослабляем: он чистит шум сам, а стёртые детали уже не вернуть. */
        val denoiseStrength: Float = 1f,
        /** Сила резкости проявки. */
        val sharpen: Float = 0.7f,
        /** Ход проявки от 0 до 1. */
        val progress: (Float) -> Unit = {}
    )

    /** Краткий отчёт о последней проявке — показываем в окне «i». */
    @Volatile
    var lastReport: String = ""
        private set

    private fun toMatrix(t: ColorSpaceTransform?): DoubleArray? {
        if (t == null) return null
        return try {
            DoubleArray(9) { i -> t.getElement(i % 3, i / 3).toDouble() }
        } catch (e: Exception) {
            null
        }
    }

    /** Сетка коэффициентов виньетирования одного канала с билинейной выборкой. */
    private class ShadeGrid(val cols: Int, val rows: Int, val v: FloatArray) {
        fun at(u: Float, w: Float): Float {
            val fx = u * (cols - 1)
            val fy = w * (rows - 1)
            val x0 = fx.toInt().coerceIn(0, cols - 1)
            val y0 = fy.toInt().coerceIn(0, rows - 1)
            val x1 = (x0 + 1).coerceAtMost(cols - 1)
            val y1 = (y0 + 1).coerceAtMost(rows - 1)
            val tx = fx - x0
            val ty = fy - y0
            val a = v[y0 * cols + x0] * (1 - tx) + v[y0 * cols + x1] * tx
            val b = v[y1 * cols + x0] * (1 - tx) + v[y1 * cols + x1] * tx
            return a * (1 - ty) + b * ty
        }
    }

    /** Совместимость: проявка одного кадра без слияния. */
    fun toPreviewBitmap(frame: RawFrame): Bitmap? {
        if (frame.pixelStride != 2) return null
        val img = RawReader(frame).toQuadImage()
        return develop(img, frame, Options())
    }

    /** [meta] — кадр, чьи метаданные (нейтральная точка, виньетирование, камера) описывают [img]. */
    fun develop(img: QuadImage, meta: RawFrame, opt: Options = Options()): Bitmap? {
        val w = img.width
        val h = img.height
        val n = w * h
        if (w <= 0 || h <= 0) return null
        val d = img.data

        // --- виньетирование ---
        var shadeR: ShadeGrid? = null
        var shadeG: ShadeGrid? = null
        var shadeB: ShadeGrid? = null
        meta.lensShadingMap?.let { m ->
            val cols = m.columnCount
            val rows = m.rowCount
            if (cols >= 2 && rows >= 2) {
                fun grid(ch: Int) = FloatArray(cols * rows) { i -> m.getGainFactor(ch, i % cols, i / cols) }
                val g1 = grid(1)
                val g2 = grid(2)
                shadeR = ShadeGrid(cols, rows, grid(0))
                shadeG = ShadeGrid(cols, rows, FloatArray(cols * rows) { (g1[it] + g2[it]) / 2f })
                shadeB = ShadeGrid(cols, rows, grid(3))
            }
        }
        val sR = shadeR
        val sG = shadeG
        val sB = shadeB
        val invW = 1f / (w - 1).coerceAtLeast(1)
        val invH = 1f / (h - 1).coerceAtLeast(1)

        // --- баланс белого и матрица цвета ---
        val report = StringBuilder()
        val chars: CameraCharacteristics? = meta.characteristics
        val neutral = meta.neutralColorPoint
        val gainR: Float
        val gainB: Float
        var matrix: FloatArray? = null
        if (neutral != null && neutral.size >= 3 && chars != null) {
            val sol = ColorMath.solve(
                doubleArrayOf(neutral[0].toDouble(), neutral[1].toDouble(), neutral[2].toDouble()),
                chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21,
                chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt(),
                toMatrix(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)),
                toMatrix(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)),
                toMatrix(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)),
                toMatrix(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2))
            )
            gainR = (1.0 / sol.neutral[0]).toFloat()
            gainB = (1.0 / sol.neutral[2]).toFloat()
            matrix = sol.cameraToSrgb?.let { m -> FloatArray(9) { m[it].toFloat() } }
            report.append("WB: по нейтрали, ≈${sol.kelvin.toInt()} K; ")
            report.append(if (matrix != null) "матрица: ForwardMatrix\n" else "матрицы нет, цвета «как есть»\n")
        } else {
            var sr = 0.0; var sg = 0.0; var sb = 0.0; var cnt = 0
            for (by in 0 until h step 8) for (bx in 0 until w step 8) {
                val i = (by * w + bx) * 4
                sr += d[i].coerceIn(0f, 1f); sg += (d[i + 1] + d[i + 2]) * 0.5f; sb += d[i + 3].coerceIn(0f, 1f); cnt++
            }
            val avgG = (sg / cnt).coerceAtLeast(0.001)
            gainR = (avgG / (sr / cnt).coerceAtLeast(0.001)).coerceIn(0.5, 3.0).toFloat()
            gainB = (avgG / (sb / cnt).coerceAtLeast(0.001)).coerceIn(0.5, 3.0).toFloat()
            report.append("WB: grey-world (нет данных нейтрали)\n")
        }
        report.append(if (sR != null) "Виньетирование: исправлено\n" else "Виньетирование: карты нет\n")

        // --- линейный sRGB со знаком + яркость ---
        val lin = FloatArray(n * 3)
        val yp = FloatArray(n)
        Parallel.forRange(h) { from, until ->
        for (by in from until until) {
            val v = (opt.crop?.get(1) ?: 0f) + by * invH * (opt.crop?.get(3) ?: 1f)
            for (bx in 0 until w) {
                val i = by * w + bx
                var r = d[i * 4]
                var g = (d[i * 4 + 1] + d[i * 4 + 2]) * 0.5f
                var b = d[i * 4 + 3]
                if (sR != null && sG != null && sB != null) {
                    val u = (opt.crop?.get(0) ?: 0f) + bx * invW * (opt.crop?.get(2) ?: 1f)
                    r *= sR.at(u, v); g *= sG.at(u, v); b *= sB.at(u, v)
                }
                // сверху обрезаем (пересвет станет белым, а не цветным), снизу — НЕ обрезаем
                r = (r * gainR).coerceAtMost(1f)
                g = g.coerceAtMost(1f)
                b = (b * gainB).coerceAtMost(1f)
                val m = matrix
                val o = i * 3
                if (m == null) {
                    lin[o] = r; lin[o + 1] = g; lin[o + 2] = b
                } else {
                    lin[o] = m[0] * r + m[1] * g + m[2] * b
                    lin[o + 1] = m[3] * r + m[4] * g + m[5] * b
                    lin[o + 2] = m[6] * r + m[7] * g + m[8] * b
                }
                yp[i] = 0.2126f * lin[o] + 0.7152f * lin[o + 1] + 0.0722f * lin[o + 2]
            }
        }
        }

        // --- шумодав ---
        var yd = yp
        var chroma: Denoise.CoarseChroma? = null
        opt.progress(0.25f)
        var sigmaLut: FloatArray? = null
        if (opt.denoise) {
            val sigma = Denoise.estimateSigma(yp, w, h)
            yd = Denoise.lumaBilateral(yp, w, h, sigma, if (opt.night) 3 else 2, (if (opt.night) 1.7f else 1.4f) * opt.denoiseStrength)
            opt.progress(0.55f)
            val bilateral = yd
            val strength = (if (opt.night) 2.2f else 1.8f) * opt.denoiseStrength
            val thr = FloatArray(n) { max(Denoise.sigmaAt(sigma, bilateral[it]) * strength, 0.001f) }
            yd = Denoise.multiScale(bilateral, w, h, thr, 4)
            opt.progress(0.65f)
            chroma = Denoise.chromaCoarse(lin, yp, yd, w, h, sigma)
            sigmaLut = sigma
            report.append("Шум σ: тени %.4f, середина %.4f, света %.4f\n".format(
                Denoise.sigmaAt(sigma, 0.005f), Denoise.sigmaAt(sigma, 0.05f), Denoise.sigmaAt(sigma, 0.4f)))
        }

        opt.progress(0.8f)

        // --- авто-экспозиция ---
        val targetLogAvg = if (opt.night) 0.12 else 0.10
        val maxGain = if (opt.night) 16.0 else 8.0
        var logSum = 0.0
        var cnt = 0
        for (by in 0 until h step 4) for (bx in 0 until w step 4) {
            logSum += ln(max(yd[by * w + bx], 0f) + 1e-4)
            cnt++
        }
        val logAvg = exp(logSum / cnt.coerceAtLeast(1))
        val gain = (targetLogAvg / logAvg).coerceIn(opt.minGain.toDouble(), maxGain).toFloat()
        report.append("Экспозиция: +%.1f EV".format(ln(gain.toDouble()) / ln(2.0)))
        lastReport = report.toString()

        val lut = IntArray(4096) { i ->
            val v = i / 4095.0
            val s = if (v <= 0.0031308) 12.92 * v else 1.055 * v.pow(1.0 / 2.4) - 0.055
            val contrast = s + 0.25 * (s * s * (3.0 - 2.0 * s) - s) // лёгкая S-кривая, чтобы не было «дымки»
            (contrast * 255.0 + 0.5).toInt().coerceIn(0, 255)
        }
        fun enc(v: Float): Int = lut[(v.coerceIn(0f, 1f) * 4095f + 0.5f).toInt()]
        fun smooth(e0: Float, e1: Float, x: Float): Float {
            val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        // --- локальный тонмаппинг: тёмные области поднимаем, яркие прижимаем ---
        val cell = 16
        val gw = (w + cell - 1) / cell
        val gh = (h + cell - 1) / cell
        var base = FloatArray(gw * gh)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            var sum = 0f
            var num = 0
            for (y in gy * cell until minOf((gy + 1) * cell, h) step 2) {
                for (x in gx * cell until minOf((gx + 1) * cell, w) step 2) {
                    sum += max(yd[y * w + x], 0f); num++
                }
            }
            base[gy * gw + gx] = sum / num.coerceAtLeast(1)
        }
        repeat(2) { // широкое размытие, чтобы не было ореолов вокруг контуров
            val src = base
            base = FloatArray(gw * gh) { k ->
                var sum = 0f
                for (dy in -1..1) for (dx in -1..1) {
                    sum += src[(k / gw + dy).coerceIn(0, gh - 1) * gw + (k % gw + dx).coerceIn(0, gw - 1)]
                }
                sum / 9f
            }
        }
        val local = ShadeGrid(gw, gh, FloatArray(gw * gh) { k ->
            (targetLogAvg.toFloat() / (base[k] * gain + 0.005f)).pow(0.15f).coerceIn(0.85f, 1.25f)
        })

        // --- сборка: яркость после шумодава + резкость + цвет, тоновая кривая, гамма ---
        val pixels = IntArray(n)
        val ydF = yd
        val chromaF = chroma
        val sigmaF = sigmaLut
        Parallel.forRange(h) { from, until ->
            val cs = FloatArray(2)
            for (by in from until until) {
                for (bx in 0 until w) {
                    val i = by * w + bx
                    val yo = yp[i]
                    val ydn = ydF[i]
                    var cr = lin[i * 3] - yo
                    var cb = lin[i * 3 + 2] - yo
                    if (chromaF != null) {
                        chromaF.sample(bx, by, cs)
                        // в тенях цвет берём из размытого, в светах оставляем мелкие цветные детали
                        val a = ((ydn - 0.08f) / 0.35f).coerceIn(0f, 1f) * 0.7f
                        cr = cs[0] + a * (cr - cs[0])
                        cb = cs[1] + a * (cb - cs[1])
                    }

                    // резкость только для деталей сильнее шума (мягкий порог), с ограничением ореолов
                    var ysh = ydn
                    if (sigmaF != null && bx > 0 && by > 0 && bx < w - 1 && by < h - 1) {
                        val mean = (ydF[i - w - 1] + ydF[i - w] + ydF[i - w + 1] +
                            ydF[i - 1] + ydn + ydF[i + 1] +
                            ydF[i + w - 1] + ydF[i + w] + ydF[i + w + 1]) / 9f
                        val diff = ydn - mean
                        val thr = 2f * Denoise.sigmaAt(sigmaF, ydn) // не усиливать зерно
                        val detail = diff - diff.coerceIn(-thr, thr)
                        val limit = (0.15f * max(ydn, 0f) + 0.005f) * max(1f, opt.sharpen / 0.7f)
                        ysh = max(ydn + (opt.sharpen * detail).coerceIn(-limit, limit), 0f)
                        // не выходим за яркости соседей: тогда вокруг контуров не бывает белой обводки
                        var low = ydn
                        var high = ydn
                        for (dy in -1..1) for (dx in -1..1) {
                            val v = ydF[i + dy * w + dx]
                            if (v < low) low = v
                            if (v > high) high = v
                        }
                        ysh = ysh.coerceIn(max(low, 0f), max(high, 0f))
                    }

                    var lg = local.at(bx * invW, by * invH)
                    // пересвеченное оставляем белым, а не серым
                    if (lg < 1f) lg += (1f - lg) * smooth(0.6f, 1f, ydn)

                    val total = gain * lg
                    val l = max(ydn, 0f) * total
                    val sat = 1.08f * (0.45f + 0.55f * smooth(0.005f, 0.08f, ydn * gain))
                    cr *= sat; cb *= sat
                    val r2 = ysh + cr
                    val b2 = ysh + cb
                    val g2 = (ysh - 0.2126f * r2 - 0.0722f * b2) / 0.7152f
                    // белая точка = максимум после усиления: пересвет сенсора даёт чистый белый
                    val white = max(total, 1f)
                    val k = if (ydn > 1e-6f) l * (1f + l / (white * white)) / (1f + l) / ydn else 0f
                    pixels[i] = (0xFF shl 24) or (enc(r2 * k) shl 16) or (enc(g2 * k) shl 8) or enc(b2 * k)
                }
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
