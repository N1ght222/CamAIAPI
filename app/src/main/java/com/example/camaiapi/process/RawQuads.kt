package com.example.camaiapi.process

import com.example.camaiapi.capture.RawBurstCaptureManager.RawFrame
import kotlin.math.floor

internal class CfaOffsets(
    val rDx: Int, val rDy: Int,
    val g1Dx: Int, val g1Dy: Int,
    val g2Dx: Int, val g2Dy: Int,
    val bDx: Int, val bDy: Int
)

internal fun cfaOffsets(cfa: Int): CfaOffsets = when (cfa) {
    1 -> CfaOffsets(1, 0, 0, 0, 1, 1, 0, 1)      // GRBG
    2 -> CfaOffsets(0, 1, 0, 0, 1, 1, 1, 0)      // GBRG
    3 -> CfaOffsets(1, 1, 0, 0, 1, 1, 0, 0)      // BGGR
    else -> CfaOffsets(0, 0, 1, 0, 0, 1, 1, 1)   // RGGB по умолчанию
}

/**
 * Картинка из квадратов Байера 2x2 (каждый квадрат = один пиксель), половинное разрешение RAW.
 * data — подряд [R, G1, G2, B] на пиксель; значения нормированы (raw - black) / (white - black)
 * и НЕ обрезаются (шум может давать небольшие отрицательные значения — это важно для честного усреднения).
 */
class QuadImage(val width: Int, val height: Int, val data: FloatArray)

/** Чтение нормированных значений прямо из байтов RAW_SENSOR (16 бит little-endian), без копий. */
internal class RawReader(private val f: RawFrame) {
    val qw = f.width / 2
    val qh = f.height / 2
    private val data = f.data
    private val stride = f.rowStride
    private val off = cfaOffsets(f.colorFilterArrangement)

    /** Смещения каналов [R, G1, G2, B] внутри квадрата 2x2. */
    val cdx = intArrayOf(off.rDx, off.g1Dx, off.g2Dx, off.bDx)
    val cdy = intArrayOf(off.rDy, off.g1Dy, off.g2Dy, off.bDy)
    private val black = FloatArray(4)
    private val invRange = FloatArray(4)

    init {
        require(f.pixelStride == 2) { "ожидается 16-бит RAW" }
        require(data.size >= (f.height - 1) * stride + f.width * 2) { "буфер RAW короче заявленного размера" }
        val pat = f.blackLevelPattern?.takeIf { it.size >= 4 } ?: FloatArray(4) { 64f }
        val white = f.whiteLevel.toFloat()
        for (c in 0 until 4) {
            black[c] = pat[cdy[c] * 2 + cdx[c]]
            invRange[c] = 1f / (white - black[c]).coerceAtLeast(1f)
        }
    }

    fun read(c: Int, bx: Int, by: Int): Float {
        val x = bx.coerceIn(0, qw - 1) * 2 + cdx[c]
        val y = by.coerceIn(0, qh - 1) * 2 + cdy[c]
        val o = y * stride + x * 2
        val v = (data[o].toInt() and 0xFF) or ((data[o + 1].toInt() and 0xFF) shl 8)
        return (v - black[c]) * invRange[c]
    }

    fun readBilinear(c: Int, fx: Float, fy: Float): Float {
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val tx = fx - x0
        val ty = fy - y0
        val a = read(c, x0, y0)
        val b = read(c, x0 + 1, y0)
        val cc = read(c, x0, y0 + 1)
        val d = read(c, x0 + 1, y0 + 1)
        return (a * (1 - tx) + b * tx) * (1 - ty) + (cc * (1 - tx) + d * tx) * ty
    }

    fun toQuadImage(): QuadImage {
        val out = FloatArray(qw * qh * 4)
        var i = 0
        for (by in 0 until qh) for (bx in 0 until qw) {
            out[i++] = read(0, bx, by)
            out[i++] = read(1, bx, by)
            out[i++] = read(2, bx, by)
            out[i++] = read(3, bx, by)
        }
        return QuadImage(qw, qh, out)
    }
}
