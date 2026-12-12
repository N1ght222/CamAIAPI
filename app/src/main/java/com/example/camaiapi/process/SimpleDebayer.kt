package com.example.camaiapi.process

import android.graphics.Bitmap
import com.example.camaiapi.capture.RawBurstCaptureManager.RawFrame
import kotlin.math.pow

/**
 * ОЧЕНЬ простой демозаик — только чтобы прямо сейчас увидеть результат в галерее.
 * Это НЕ финальный цветовой конвейер: ближайший сосед вместо нормальной
 * интерполяции, grey-world баланс белого вместо честного profile-based WB из
 * ColorTransform/NeutralColorPoint, фиксированная гамма ~1/2.2.
 * Настоящий демозаик и слияние кадров (HDR+) — отдельная будущая задача.
 */
object SimpleDebayer {

    private const val RGGB = 0
    private const val GRBG = 1
    private const val GBRG = 2
    private const val BGGR = 3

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

    /**
     * Строит картинку для просмотра из ОДНОГО RAW-кадра (пока без слияния серии).
     * Предполагает 16-бит little-endian сэмплы (pixelStride == 2) — так отдаёт
     * абсолютное большинство камер через RAW_SENSOR; если тут окажется иначе,
     * вернёт null вместо того чтобы молча нарисовать мусор.
     */
    fun toPreviewBitmap(frame: RawFrame): Bitmap? {
        if (frame.pixelStride != 2) return null
        val w = frame.width
        val h = frame.height
        val outW = w / 2
        val outH = h / 2
        if (outW <= 0 || outH <= 0) return null

        val black = frame.blackLevelPattern?.average()?.toFloat() ?: 64f
        val white = frame.whiteLevel.toFloat()
        val range = (white - black).coerceAtLeast(1f)
        val off = offsetsFor(frame.colorFilterArrangement)
        val data = frame.data
        val rowStride = frame.rowStride

        fun sample(x: Int, y: Int): Int {
            val xc = x.coerceIn(0, w - 1)
            val yc = y.coerceIn(0, h - 1)
            val o = yc * rowStride + xc * 2
            if (o < 0 || o + 1 >= data.size) return black.toInt()
            val lo = data[o].toInt() and 0xFF
            val hi = data[o + 1].toInt() and 0xFF
            return lo or (hi shl 8)
        }

        val rCh = FloatArray(outW * outH)
        val gCh = FloatArray(outW * outH)
        val bCh = FloatArray(outW * outH)
        var sumR = 0.0; var sumG = 0.0; var sumB = 0.0

        for (by in 0 until outH) {
            val y = by * 2
            for (bx in 0 until outW) {
                val x = bx * 2
                val r = sample(x + off.rDx, y + off.rDy)
                val g1 = sample(x + off.g1Dx, y + off.g1Dy)
                val g2 = sample(x + off.g2Dx, y + off.g2Dy)
                val b = sample(x + off.bDx, y + off.bDy)
                val rn = ((r - black) / range).coerceIn(0f, 1f)
                val gn = (((g1 + g2) / 2f - black) / range).coerceIn(0f, 1f)
                val bn = ((b - black) / range).coerceIn(0f, 1f)
                val idx = by * outW + bx
                rCh[idx] = rn; gCh[idx] = gn; bCh[idx] = bn
                sumR += rn; sumG += gn; sumB += bn
            }
        }

        // Grey-world баланс белого — грубое приближение (среднее должно быть серым),
        // не настоящий цветовой профиль сенсора.
        val n = (outW * outH).toDouble()
        val avgG = (sumG / n).coerceAtLeast(0.001)
        val gainR = (avgG / (sumR / n).coerceAtLeast(0.001)).coerceIn(0.5, 3.0).toFloat()
        val gainB = (avgG / (sumB / n).coerceAtLeast(0.001)).coerceIn(0.5, 3.0).toFloat()

        val invGamma = 1.0 / 2.2
        fun toByte(v: Float): Int =
            (v.coerceIn(0f, 1f).toDouble().pow(invGamma) * 255.0).toInt().coerceIn(0, 255)

        val pixels = IntArray(outW * outH)
        for (i in pixels.indices) {
            val r = toByte(rCh[i] * gainR)
            val g = toByte(gCh[i])
            val b = toByte(bCh[i] * gainB)
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
    }
}
