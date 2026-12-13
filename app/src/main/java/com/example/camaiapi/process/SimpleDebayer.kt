package com.example.camaiapi.process

import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.params.ColorSpaceTransform
import com.example.camaiapi.capture.RawBurstCaptureManager.RawFrame
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Проявка ОДНОГО RAW-кадра в JPEG-картинку (пока без слияния серии).
 *
 * Конвейер:
 *  1. каждый квадрат 2x2 Байера -> один пиксель (половинное разрешение, без демозаик-артефактов);
 *  2. вычитание black level по каналам, нормировка на white level;
 *  3. коррекция виньетирования по LensShadingMap кадра (если камера её отдаёт);
 *  4. баланс белого по NEUTRAL_COLOR_POINT (если нет — grey-world);
 *  5. камера -> линейный sRGB по ForwardMatrix1/2 (интерполяция по цветовой температуре, см. ColorMath);
 *  6. авто-экспозиция (подтяжка теней до +3 EV) + мягкая кривая светов + гамма sRGB.
 *
 * Настоящий демозаик (полное разрешение) и слияние кадров (HDR+) — следующие этапы.
 */
object SimpleDebayer {

    /** Краткий отчёт о последней проявке — показываем в окне «i». */
    @Volatile
    var lastReport: String = ""
        private set

    private const val RGGB = 0
    private const val GRBG = 1
    private const val GBRG = 2
    private const val BGGR = 3

    // Средняя яркость (логарифмическое среднее) сцены, к которой подтягиваем кадр.
    private const val TARGET_LOG_AVG = 0.10
    private const val MAX_GAIN = 8.0 // максимум +3 EV, чтобы не раздувать шум
    private const val WHITE_POINT = 4.0 // яркость, которая должна лечь в белый после кривой

    private data class CfaOffsets(
        val rDx: Int, val rDy: Int,
        val g1Dx: Int, val g1Dy: Int,
        val g2Dx: Int, val g2Dy: Int,
        val bDx: Int, val bDy: Int
    )

    private fun offsetsFor(cfa: Int): CfaOffsets = when (cfa) {
        GRBG -> CfaOffsets(1, 0, 0, 0, 1, 1, 0, 1)
        GBRG -> CfaOffsets(0, 1, 0, 0, 1, 1, 1, 0)
        BGGR -> CfaOffsets(1, 1, 0, 0, 1, 1, 0, 0)
        else -> CfaOffsets(0, 0, 1, 0, 0, 1, 1, 1) // RGGB по умолчанию
    }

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
        fun at(u: Float, w: Float): Float { // u, w в диапазоне 0..1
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

    fun toPreviewBitmap(frame: RawFrame): Bitmap? {
        if (frame.pixelStride != 2) return null
        val w = frame.width
        val h = frame.height
        val outW = w / 2
        val outH = h / 2
        if (outW <= 0 || outH <= 0) return null

        val off = offsetsFor(frame.colorFilterArrangement)
        val pat = frame.blackLevelPattern?.takeIf { it.size >= 4 } ?: FloatArray(4) { 64f }
        val bR = pat[off.rDy * 2 + off.rDx]
        val bG1 = pat[off.g1Dy * 2 + off.g1Dx]
        val bG2 = pat[off.g2Dy * 2 + off.g2Dx]
        val bB = pat[off.bDy * 2 + off.bDx]
        val white = frame.whiteLevel.toFloat()
        val rangeR = (white - bR).coerceAtLeast(1f)
        val rangeG1 = (white - bG1).coerceAtLeast(1f)
        val rangeG2 = (white - bG2).coerceAtLeast(1f)
        val rangeB = (white - bB).coerceAtLeast(1f)
        val data = frame.data
        val rowStride = frame.rowStride

        fun sample(x: Int, y: Int): Int {
            val xc = x.coerceIn(0, w - 1)
            val yc = y.coerceIn(0, h - 1)
            val o = yc * rowStride + xc * 2
            if (o < 0 || o + 1 >= data.size) return 0
            val lo = data[o].toInt() and 0xFF
            val hi = data[o + 1].toInt() and 0xFF
            return lo or (hi shl 8)
        }

        // --- виньетирование ---
        var shadeR: ShadeGrid? = null
        var shadeG: ShadeGrid? = null
        var shadeB: ShadeGrid? = null
        frame.lensShadingMap?.let { m ->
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
        val invW = 1f / (outW - 1).coerceAtLeast(1)
        val invH = 1f / (outH - 1).coerceAtLeast(1)

        // Нормированные [0..1] значения квадрата 2x2 (с виньетированием), ещё в «родных» цветах камеры.
        fun readCam(bx: Int, by: Int, out: FloatArray) {
            val x = bx * 2
            val y = by * 2
            var r = ((sample(x + off.rDx, y + off.rDy) - bR) / rangeR)
            var g = ((sample(x + off.g1Dx, y + off.g1Dy) - bG1) / rangeG1 +
                (sample(x + off.g2Dx, y + off.g2Dy) - bG2) / rangeG2) * 0.5f
            var b = ((sample(x + off.bDx, y + off.bDy) - bB) / rangeB)
            if (sR != null && sG != null && sB != null) {
                val u = bx * invW
                val v = by * invH
                r *= sR.at(u, v); g *= sG.at(u, v); b *= sB.at(u, v)
            }
            out[0] = r.coerceIn(0f, 1f)
            out[1] = g.coerceIn(0f, 1f)
            out[2] = b.coerceIn(0f, 1f)
        }

        // --- баланс белого и матрица цвета ---
        val report = StringBuilder()
        val chars: CameraCharacteristics? = frame.characteristics
        val neutral = frame.neutralColorPoint
        var gainR: Float
        var gainB: Float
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
            // Запасной вариант: grey-world по редкой выборке.
            val tmp = FloatArray(3)
            var sr = 0.0; var sg = 0.0; var sb = 0.0; var cnt = 0
            for (by in 0 until outH step 8) for (bx in 0 until outW step 8) {
                readCam(bx, by, tmp)
                sr += tmp[0]; sg += tmp[1]; sb += tmp[2]; cnt++
            }
            val avgG = (sg / cnt).coerceAtLeast(0.001)
            gainR = (avgG / (sr / cnt).coerceAtLeast(0.001)).coerceIn(0.5, 3.0).toFloat()
            gainB = (avgG / (sb / cnt).coerceAtLeast(0.001)).coerceIn(0.5, 3.0).toFloat()
            report.append("WB: grey-world (нет данных нейтрали)\n")
        }
        report.append(if (sR != null) "Виньетирование: исправлено\n" else "Виньетирование: карты нет\n")

        // Линейный sRGB пикселя (после WB, обрезанный в [0,1] — чтобы пересвет не уходил в цвет).
        val cam = FloatArray(3)
        fun linear(bx: Int, by: Int, out: FloatArray) {
            readCam(bx, by, cam)
            val r = (cam[0] * gainR).coerceIn(0f, 1f)
            val g = cam[1]
            val b = (cam[2] * gainB).coerceIn(0f, 1f)
            val m = matrix
            if (m == null) {
                out[0] = r; out[1] = g; out[2] = b
            } else {
                out[0] = m[0] * r + m[1] * g + m[2] * b
                out[1] = m[3] * r + m[4] * g + m[5] * b
                out[2] = m[6] * r + m[7] * g + m[8] * b
            }
        }

        // --- авто-экспозиция: логарифмическое среднее яркости по редкой выборке ---
        val px = FloatArray(3)
        var logSum = 0.0
        var cnt = 0
        for (by in 0 until outH step 4) for (bx in 0 until outW step 4) {
            linear(bx, by, px)
            val y = (0.2126f * px[0] + 0.7152f * px[1] + 0.0722f * px[2]).coerceAtLeast(0f)
            logSum += ln(y + 1e-4)
            cnt++
        }
        val logAvg = exp(logSum / cnt.coerceAtLeast(1))
        val gain = (TARGET_LOG_AVG / logAvg).coerceIn(1.0, MAX_GAIN).toFloat()
        report.append("Экспозиция: +%.1f EV".format(ln(gain.toDouble()) / ln(2.0)))
        lastReport = report.toString()

        // --- гамма sRGB через таблицу ---
        val lut = IntArray(4096) { i ->
            val v = i / 4095.0
            val s = if (v <= 0.0031308) 12.92 * v else 1.055 * v.pow(1.0 / 2.4) - 0.055
            (s * 255.0 + 0.5).toInt().coerceIn(0, 255)
        }
        fun enc(v: Float): Int = lut[(v.coerceIn(0f, 1f) * 4095f + 0.5f).toInt()]

        val wp2 = (WHITE_POINT * WHITE_POINT).toFloat()
        val pixels = IntArray(outW * outH)
        for (by in 0 until outH) {
            for (bx in 0 until outW) {
                linear(bx, by, px)
                val y = 0.2126f * px[0] + 0.7152f * px[1] + 0.0722f * px[2]
                // Кривая применяется к яркости, а цвет масштабируется пропорционально.
                val k = if (y > 1e-6f) {
                    val l = y * gain
                    val lm = l * (1f + l / wp2) / (1f + l)
                    lm / y
                } else gain
                pixels[by * outW + bx] = (0xFF shl 24) or
                    (enc(px[0] * k) shl 16) or (enc(px[1] * k) shl 8) or enc(px[2] * k)
            }
        }
        return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
    }
}
