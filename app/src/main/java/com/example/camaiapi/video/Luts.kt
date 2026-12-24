package com.example.camaiapi.video

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import com.example.camaiapi.process.Parallel
import java.io.BufferedReader
import java.io.File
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

    fun names(dir: File): List<String> =
        builtIn.map { it.first } + (dir.list()?.filter { it.endsWith(".cube") }?.map { it.removeSuffix(".cube") } ?: emptyList())

    /** null — без LUT (или файл не читается). */
    fun load(dir: File, name: String): Lut? {
        val preset = builtIn.firstOrNull { it.first == name }
        if (preset != null) return preset.second()
        val file = File(dir, "$name.cube")
        return if (!file.exists()) null else try {
            file.bufferedReader().use { parseCube(it) }
        } catch (e: Exception) {
            null
        }
    }

    /** Копирует выбранный .cube в [dir] и возвращает его имя. */
    fun importCube(context: Context, uri: Uri, dir: File): String {
        val display = context.contentResolver.query(uri, null, null, null, null)?.use {
            if (it.moveToFirst()) it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
        } ?: "my.cube"
        val name = display.substringBeforeLast('.').replace('/', '_')
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("файл пуст")
        parseCube(bytes.inputStream().bufferedReader()) // проверка до сохранения
        dir.mkdirs()
        File(dir, "$name.cube").writeBytes(bytes)
        return name
    }

    /** Применяет LUT к фото с трилинейной интерполяцией. */
    fun apply(source: Bitmap, lut: Lut): Bitmap {
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val n = lut.size
        val data = lut.data
        val scale = (n - 1) / 255f
        Parallel.forRange(h) { from, until ->
            for (i in from * w until until * w) {
                val p = pixels[i]
                val r = ((p shr 16) and 255) * scale
                val g = ((p shr 8) and 255) * scale
                val b = (p and 255) * scale
                val r0 = r.toInt().coerceAtMost(n - 2)
                val g0 = g.toInt().coerceAtMost(n - 2)
                val b0 = b.toInt().coerceAtMost(n - 2)
                var out = 0xFF
                for (c in 0 until 3) {
                    var value = 0f
                    for (corner in 0 until 8) {
                        val dr = corner and 1
                        val dg = (corner shr 1) and 1
                        val db = corner shr 2
                        val weight = (if (dr == 1) r - r0 else 1 - (r - r0)) *
                            (if (dg == 1) g - g0 else 1 - (g - g0)) *
                            (if (db == 1) b - b0 else 1 - (b - b0))
                        val at = (((b0 + db) * n + g0 + dg) * n + r0 + dr) * 3 + c
                        value += weight * (data[at].toInt() and 255)
                    }
                    out = (out shl 8) or (value + 0.5f).toInt().coerceIn(0, 255)
                }
                pixels[i] = out
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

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
