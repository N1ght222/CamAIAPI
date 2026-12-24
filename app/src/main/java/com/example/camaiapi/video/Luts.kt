package com.example.camaiapi.video

import java.io.BufferedReader
import kotlin.math.pow

/** 3D LUT: [data] — RGB по байту, красный меняется быстрее всего (как в .cube). */
class Lut(val size: Int, val data: ByteArray)

object Luts {
    private fun build(f: (Float, Float, Float) -> FloatArray): Lut {
        val n = 33
        val data = ByteArray(n * n * n * 3)
        var i = 0
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val out = f(r / 32f, g / 32f, b / 32f)
            for (c in 0 until 3) data[i++] = (out[c].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
        }
        return Lut(n, data)
    }

    private fun luma(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b
    private fun curve(v: Float, amount: Float) = v + amount * (v * v * (3f - 2f * v) - v)
    private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t

    private fun grade(
        contrast: Float, saturation: Float,
        shadows: FloatArray, highlights: FloatArray, lift: Float = 0f
    ): Lut = build { r, g, b ->
        val y = luma(r, g, b)
        val input = floatArrayOf(r, g, b)
        FloatArray(3) { c ->
            val sat = y + (input[c] - y) * saturation
            val tone = curve(sat.coerceIn(0f, 1f), contrast)
            val tinted = tone + shadows[c] * (1f - y).pow(2) * (y * 4f).coerceAtMost(1f) + highlights[c] * y * y * (1f - y) * 3f
            mix(lift, 1f, tinted.coerceIn(0f, 1f))
        }
    }

    /** Свои пресеты, считаются формулами. */
    val builtIn: List<Pair<String, () -> Lut?>> = listOf(
        "Без LUT" to { null },
        "Кино teal&orange" to { grade(0.35f, 1.05f, floatArrayOf(-0.09f, 0.02f, 0.11f), floatArrayOf(0.14f, 0.03f, -0.12f)) },
        "Тёплая плёнка" to { grade(0.2f, 0.95f, floatArrayOf(0.04f, 0.01f, -0.04f), floatArrayOf(0.1f, 0.05f, -0.08f), 0.035f) },
        "Холодный" to { grade(0.25f, 0.9f, floatArrayOf(-0.04f, 0f, 0.09f), floatArrayOf(-0.06f, 0f, 0.08f)) },
        "Сочный" to { grade(0.3f, 1.35f, floatArrayOf(0f, 0f, 0f), floatArrayOf(0.02f, 0.01f, 0f)) },
        "Нуар Ч/Б" to { grade(0.7f, 0f, floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 0f)) },
        "Винтаж" to { grade(-0.1f, 0.65f, floatArrayOf(0.02f, 0.05f, 0.02f), floatArrayOf(0.12f, 0.06f, -0.1f), 0.07f) }
    )

    fun parseCube(reader: BufferedReader): Lut {
        var size = 0
        var data = ByteArray(0)
        var i = 0
        reader.forEachLine { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts[0] == "LUT_3D_SIZE") {
                size = parts[1].toInt()
                require(size in 2..65) { "неподходящий размер LUT" }
                data = ByteArray(size * size * size * 3)
            } else if (parts.size == 3 && parts[0].toFloatOrNull() != null && i < data.size) {
                for (p in parts) data[i++] = (p.toFloat().coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            }
        }
        require(size > 0 && i == data.size) { "это не 3D .cube файл" }
        return Lut(size, data)
    }
}
