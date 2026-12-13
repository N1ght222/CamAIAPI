package com.example.camaiapi.process

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Чистая математика цвета (без Android-классов), по спецификации DNG:
 * по "нейтральной точке" кадра ищем цветовую температуру освещения, интерполируем
 * ForwardMatrix1/2 между двумя эталонными освещениями и получаем матрицу
 * "камера (после баланса белого) -> линейный sRGB".
 * Матрицы 3x3 хранятся построчно: m[row * 3 + col].
 */
object ColorMath {

    /** XYZ (D50) -> линейный sRGB (матрица Lindbloom, уже с адаптацией Брэдфорда). */
    val XYZ_D50_TO_SRGB = doubleArrayOf(
        3.1338561, -1.6168667, -0.4906146,
        -0.9787684, 1.9161415, 0.0334540,
        0.0719453, -0.2289914, 1.4052427
    )

    class Solution(
        /** Оценка цветовой температуры освещения, К. */
        val kelvin: Double,
        /** Нейтраль, нормированная на G=1: коэффициенты WB = 1 / neutral. */
        val neutral: DoubleArray,
        /** Матрица (после WB) камера -> линейный sRGB; null, если у камеры нет ForwardMatrix. */
        val cameraToSrgb: DoubleArray?
    )

    fun mul(a: DoubleArray, b: DoubleArray): DoubleArray {
        val r = DoubleArray(9)
        for (i in 0 until 3) for (j in 0 until 3) {
            var s = 0.0
            for (k in 0 until 3) s += a[i * 3 + k] * b[k * 3 + j]
            r[i * 3 + j] = s
        }
        return r
    }

    fun mulV(m: DoubleArray, v: DoubleArray): DoubleArray =
        DoubleArray(3) { i -> m[i * 3] * v[0] + m[i * 3 + 1] * v[1] + m[i * 3 + 2] * v[2] }

    fun inv(m: DoubleArray): DoubleArray? {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        if (abs(det) < 1e-12) return null
        val k = 1.0 / det
        return doubleArrayOf(
            (e * i - f * h) * k, (c * h - b * i) * k, (b * f - c * e) * k,
            (f * g - d * i) * k, (a * i - c * g) * k, (c * d - a * f) * k,
            (d * h - e * g) * k, (b * g - a * h) * k, (a * e - b * d) * k
        )
    }

    /** Значение SENSOR_REFERENCE_ILLUMINANT -> температура в Кельвинах. */
    fun illuminantKelvin(code: Int): Double = when (code) {
        1 -> 5500.0   // DAYLIGHT
        2 -> 4200.0   // FLUORESCENT
        3 -> 2850.0   // TUNGSTEN
        4 -> 5500.0   // FLASH
        9 -> 5500.0   // FINE_WEATHER
        10 -> 6500.0  // CLOUDY_WEATHER
        11 -> 7500.0  // SHADE
        12 -> 6430.0  // DAYLIGHT_FLUORESCENT
        13 -> 5000.0  // DAY_WHITE_FLUORESCENT
        14 -> 4200.0  // COOL_WHITE_FLUORESCENT
        15 -> 3450.0  // WHITE_FLUORESCENT
        17 -> 2856.0  // STANDARD_A
        18 -> 4874.0  // STANDARD_B
        19 -> 6774.0  // STANDARD_C
        20 -> 5503.0  // D55
        21 -> 6504.0  // D65
        22 -> 7504.0  // D75
        23 -> 5003.0  // D50
        24 -> 3200.0  // ISO_STUDIO_TUNGSTEN
        else -> 6504.0
    }

    /** Приближение McCamy: цветность xy -> коррелированная цветовая температура. */
    fun mccamyKelvin(x: Double, y: Double): Double {
        val n = (x - 0.3320) / (0.1858 - y)
        return 449.0 * n * n * n + 3525.0 * n * n + 6823.3 * n + 5520.33
    }

    /**
     * [a] относится к освещению с температурой [ta], [b] — к [tb]. Интерполяция по 1/T, как в DNG.
     */
    private fun blend(a: DoubleArray?, ta: Double, b: DoubleArray?, tb: Double, t: Double): DoubleArray? {
        if (a == null) return b
        if (b == null || ta == tb) return a
        val loT = min(ta, tb); val hiT = max(ta, tb)
        val lo = if (ta <= tb) a else b
        val hi = if (ta <= tb) b else a
        val tc = t.coerceIn(loT, hiT)
        val w = (1.0 / tc - 1.0 / loT) / (1.0 / hiT - 1.0 / loT) // 0 у lo, 1 у hi
        return DoubleArray(9) { lo[it] * (1.0 - w) + hi[it] * w }
    }

    fun solve(
        neutralIn: DoubleArray,
        ill1: Int, ill2: Int?,
        cm1: DoubleArray?, cm2: DoubleArray?,
        fm1: DoubleArray?, fm2: DoubleArray?
    ): Solution {
        val nG = if (neutralIn[1] > 1e-6) neutralIn[1] else 1.0
        val n = DoubleArray(3) { (neutralIn[it] / nG).coerceAtLeast(1e-3) }
        val t1 = illuminantKelvin(ill1)
        val t2 = if (ill2 != null) illuminantKelvin(ill2) else t1

        var kelvin = 5000.0
        if (cm1 != null) {
            repeat(12) {
                val cm = blend(cm1, t1, cm2, t2, kelvin) ?: return@repeat
                val invCm = inv(cm) ?: return@repeat
                val xyz = mulV(invCm, n)
                val s = xyz[0] + xyz[1] + xyz[2]
                if (s <= 1e-9) return@repeat
                val tn = mccamyKelvin(xyz[0] / s, xyz[1] / s).coerceIn(2000.0, 12000.0)
                kelvin = 0.5 * (kelvin + tn) // демпфируем, чтобы итерации не раскачивались
            }
        }
        val fm = blend(fm1, t1, fm2, t2, kelvin)
        return Solution(kelvin, n, fm?.let { mul(XYZ_D50_TO_SRGB, it) })
    }
}
