package com.example.camaiapi.process

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * Пресеты качества для всех режимов обработки. Чем выше, тем меньше шумодава (меньше мыла, больше зерна),
 * больше настоящей микротекстуры и резкости, крупнее вход для ИИ и дольше расчёт.
 */
enum class Quality(
    val label: String,
    val denoisePlain: Float, // шумодав без ИИ
    val denoiseAi: Float,    // шумодав перед ИИ
    val sharpen: Float,      // резкость проявки
    val x4Side: Int,         // предел входа x4plus
    val adcSide: Int,        // предел входа AdcSR
    val texture: Float,      // возврат микротекстуры поверх x4plus
    val output: Float        // резкость результата ИИ
) {
    LOW("Low", 1.2f, 0.9f, 0.4f, 1024, 384, 0.3f, 0f),
    MEDIUM("Medium", 1.0f, 0.6f, 0.7f, 1536, 640, 0.6f, 0.25f),
    HIGH("High", 0.7f, 0.35f, 1.1f, 2048, 1024, 0.9f, 0.5f),
    ULTRA("Ultra Pro Res", 0.45f, 0.15f, 1.5f, 2048, 1152, 1.2f, 0.8f)
}

object Sharpen {
    /** Нерезкая маска по яркости с порогом, чтобы не усиливать слабый шум. */
    fun apply(source: Bitmap, amount: Float): Bitmap {
        if (amount <= 0f) return source
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val luma = FloatArray(w * h)
        Parallel.forRange(h) { from, until ->
            for (i in from * w until until * w) {
                val p = pixels[i]
                luma[i] = 0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)
            }
        }
        Parallel.forRange(h) { from, until ->
            for (y in from until until) {
                if (y == 0 || y == h - 1) continue
                for (x in 1 until w - 1) {
                    val i = y * w + x
                    val blur = (4f * luma[i] + 2f * (luma[i - 1] + luma[i + 1] + luma[i - w] + luma[i + w]) +
                        luma[i - w - 1] + luma[i - w + 1] + luma[i + w - 1] + luma[i + w + 1]) / 16f
                    val detail = luma[i] - blur
                    if (abs(detail) < 1.5f) continue
                    val add = (amount * 1.6f * detail).coerceIn(-28f, 28f).toInt()
                    val p = pixels[i]
                    pixels[i] = (0xFF shl 24) or
                        ((((p shr 16) and 255) + add).coerceIn(0, 255) shl 16) or
                        ((((p shr 8) and 255) + add).coerceIn(0, 255) shl 8) or
                        ((p and 255) + add).coerceIn(0, 255)
                }
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
