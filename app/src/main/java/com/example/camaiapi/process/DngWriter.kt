package com.example.camaiapi.process

import android.hardware.camera2.CameraCharacteristics
import com.example.camaiapi.capture.RawBurstCaptureManager.RawFrame
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln

/**
 * Свой DNG вместо системного DngCreator: тот не умеет кадрировать под зум и не поворачивает пиксели.
 * Здесь кадр обрезается, поворачивается физически, виньетирование исправляется прямо в данных.
 */
object DngWriter {

    private class Entry(val tag: Int, val type: Int, val count: Int, val data: ByteArray)

    private fun bytes(size: Int, fill: (ByteBuffer) -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).also(fill).array()

    private fun short(tag: Int, vararg v: Int) =
        Entry(tag, 3, v.size, bytes(v.size * 2) { b -> v.forEach { b.putShort(it.toShort()) } })
    private fun long(tag: Int, vararg v: Int) =
        Entry(tag, 4, v.size, bytes(v.size * 4) { b -> v.forEach { b.putInt(it) } })
    private fun byte(tag: Int, vararg v: Int) =
        Entry(tag, 1, v.size, ByteArray(v.size) { v[it].toByte() })
    private fun rational(tag: Int, type: Int, v: FloatArray) =
        Entry(tag, type, v.size, bytes(v.size * 8) { b -> v.forEach { b.putInt(Math.round(it * 10000f)); b.putInt(10000) } })

    fun write(out: OutputStream, f: RawFrame, zoom: Float, rotation: Int) {
        require(f.pixelStride == 2) { "неподдерживаемый формат RAW" }
        val cw = ((f.width / zoom).toInt() and 1.inv()).coerceIn(32, f.width)
        val ch = ((f.height / zoom).toInt() and 1.inv()).coerceIn(24, f.height)
        val x0 = ((f.width - cw) / 2) and 1.inv()
        val y0 = ((f.height - ch) / 2) and 1.inv()
        val w = if (rotation % 180 == 0) cw else ch
        val h = if (rotation % 180 == 0) ch else cw

        fun sourceX(x: Int, y: Int) = x0 + when (rotation) { 90 -> y; 180 -> cw - 1 - x; 270 -> cw - 1 - y; else -> x }
        fun sourceY(x: Int, y: Int) = y0 + when (rotation) { 90 -> ch - 1 - x; 180 -> ch - 1 - y; 270 -> x; else -> y }

        val cfa = when (f.colorFilterArrangement) {
            1 -> intArrayOf(1, 0, 2, 1)
            2 -> intArrayOf(1, 2, 0, 1)
            3 -> intArrayOf(2, 1, 1, 0)
            else -> intArrayOf(0, 1, 1, 2)
        }
        val black = f.blackLevelPattern ?: floatArrayOf(64f, 64f, 64f, 64f)
        val scale = minOf(16, 65535 / f.whiteLevel)
        val white = f.whiteLevel * scale

        val map = f.lensShadingMap
        val gains = map?.let { m -> FloatArray(m.gainFactorCount).also { m.copyGainFactors(it, 0) } }
        val cols = map?.columnCount ?: 0
        val rows = map?.rowCount ?: 0
        fun gain(x: Int, y: Int, channel: Int): Float {
            val g = gains ?: return 1f
            val u = x * (cols - 1f) / (f.width - 1)
            val v = y * (rows - 1f) / (f.height - 1)
            val i = u.toInt().coerceAtMost(cols - 2)
            val j = v.toInt().coerceAtMost(rows - 2)
            val tu = u - i
            val tv = v - j
            fun at(c: Int, r: Int) = g[(r * cols + c) * 4 + channel]
            return (at(i, j) * (1 - tu) + at(i + 1, j) * tu) * (1 - tv) +
                (at(i, j + 1) * (1 - tu) + at(i + 1, j + 1) * tu) * tv
        }

        val pixels = ByteBuffer.allocate(w * h * 2).order(ByteOrder.LITTLE_ENDIAN)
        var logSum = 0.0
        var samples = 0
        val histogram = IntArray(1024) // яркости зелёного: чтобы подсказка не выбивала света
        for (y in 0 until h) for (x in 0 until w) {
            val sx = sourceX(x, y)
            val sy = sourceY(x, y)
            val o = sy * f.rowStride + sx * 2
            val raw = (f.data[o].toInt() and 255) or ((f.data[o + 1].toInt() and 255) shl 8)
            val pos = (sy and 1) * 2 + (sx and 1)
            val color = cfa[pos]
            val channel = when (color) { 0 -> 0; 2 -> 3; else -> if (sy and 1 == 0) 1 else 2 }
            val value = black[pos] + (raw - black[pos]) * gain(sx, sy, channel)
            pixels.putShort((value * scale).toInt().coerceIn(0, white).toShort())
            if (color == 1 && x % 16 < 2 && y % 16 < 2) {
                val level = maxOf((value - black[pos]) / (f.whiteLevel - black[pos]), 0f)
                logSum += ln(level + 1e-4)
                histogram[(level * 1023f).toInt().coerceAtMost(1023)]++
                samples++
            }
        }
        // подсказка редакторам, на сколько стопов поднять тёмный кадр
        val average = if (samples > 0) kotlin.math.exp(logSum / samples) else 0.1
        var above = 0
        var bright = 1023
        while (bright > 1 && above + histogram[bright] <= samples / 50) above += histogram[bright--]
        // поднимаем не больше, чем позволяют 2% самых ярких точек
        val headroom = ln(1023.0 / bright) / ln(2.0)
        val baseline = minOf(ln(0.1 / average) / ln(2.0), headroom).coerceIn(0.0, 3.0).toFloat()

        val outCfa = IntArray(4)
        val outBlack = IntArray(4)
        for (y in 0..1) for (x in 0..1) {
            val pos = (sourceY(x, y) and 1) * 2 + (sourceX(x, y) and 1)
            outCfa[y * 2 + x] = cfa[pos]
            outBlack[y * 2 + x] = Math.round(black[pos] * scale)
        }

        val model = "CamAIAPI\u0000".toByteArray()
        val entries = mutableListOf(
            long(254, 0), long(256, w), long(257, h), short(258, 16), short(259, 1), short(262, 32803),
            long(273, 0), short(274, 1), short(277, 1), long(278, h), long(279, w * h * 2), short(284, 1),
            short(33421, 2, 2), byte(33422, *outCfa), byte(50706, 1, 4, 0, 0),
            Entry(50708, 2, model.size, model),
            short(50713, 2, 2), long(50714, *outBlack), long(50717, white),
            rational(50728, 5, f.neutralColorPoint ?: floatArrayOf(0.5f, 1f, 0.6f)),
            rational(50730, 10, floatArrayOf(baseline))
        )
        val chars = f.characteristics
        fun matrix(key: CameraCharacteristics.Key<android.hardware.camera2.params.ColorSpaceTransform>): FloatArray? =
            chars?.get(key)?.let { t -> FloatArray(9) { t.getElement(it % 3, it / 3).toFloat() } }
        matrix(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.let {
            entries.add(rational(50721, 10, it))
            entries.add(short(50778, chars?.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt() ?: 21))
        }
        matrix(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)?.let {
            entries.add(rational(50722, 10, it))
            entries.add(short(50779, chars?.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 17))
        }
        entries.sortBy { it.tag }

        var offset = 8 + 2 + entries.size * 12 + 4
        val offsets = entries.map { e ->
            if (e.data.size <= 4) 0 else offset.also { offset += (e.data.size + 1) / 2 * 2 }
        }
        val head = bytes(offset) { b ->
            b.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
            b.putShort(entries.size.toShort())
            entries.forEachIndexed { i, e ->
                b.putShort(e.tag.toShort()).putShort(e.type.toShort()).putInt(e.count)
                when {
                    e.tag == 273 -> b.putInt(offset) // пиксели идут сразу после заголовка
                    e.data.size <= 4 -> b.put(e.data.copyOf(4))
                    else -> b.putInt(offsets[i])
                }
            }
            b.putInt(0)
            entries.forEachIndexed { i, e ->
                if (e.data.size > 4) { b.position(offsets[i]); b.put(e.data) }
            }
        }
        out.write(head)
        out.write(pixels.array())
    }
}
