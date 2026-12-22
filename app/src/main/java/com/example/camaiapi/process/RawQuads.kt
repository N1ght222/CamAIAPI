package com.example.camaiapi.process

import com.example.camaiapi.capture.RawBurstCaptureManager.RawFrame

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

    private fun at(o: Int): Int =
        (data[o].toInt() and 0xFF) or ((data[o + 1].toInt() and 0xFF) shl 8)

    private val channels = IntArray(4).also { for (c in 0 until 4) it[cdy[c] * 2 + cdx[c]] = c }

    fun channelAt(x: Int, y: Int): Int = channels[(y and 1) * 2 + (x and 1)]

    /** Нормированное значение пикселя RAW канала [c] (без проверки границ). */
    fun pixel(x: Int, y: Int, c: Int): Float = (at(y * stride + x * 2) - black[c]) * invRange[c]

    fun read(c: Int, bx: Int, by: Int): Float {
        val x = bx.coerceIn(0, qw - 1) * 2 + cdx[c]
        val y = by.coerceIn(0, qh - 1) * 2 + cdy[c]
        return (at(y * stride + x * 2) - black[c]) * invRange[c]
    }

    /**
     * Билинейная выборка сразу всех 4 каналов в [out]. Требует 0 <= fx <= qw-1 и 0 <= fy <= qh-1:
     * без проверок на каждый отсчёт это в разы быстрее четырёх отдельных выборок.
     */
    fun sample4(fx: Float, fy: Float, out: FloatArray) {
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val tx = fx - x0
        val ty = fy - y0
        val right = if (x0 < qw - 1) 4 else 0
        val down = if (y0 < qh - 1) 2 * stride else 0
        val base = y0 * 2 * stride + x0 * 4
        for (c in 0 until 4) {
            val o = base + cdy[c] * stride + cdx[c] * 2
            val top = at(o) * (1 - tx) + at(o + right) * tx
            val bottom = at(o + down) * (1 - tx) + at(o + down + right) * tx
            out[c] = (top * (1 - ty) + bottom * ty - black[c]) * invRange[c]
        }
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
