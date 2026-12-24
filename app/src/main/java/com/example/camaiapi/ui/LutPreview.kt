package com.example.camaiapi.ui

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.Log
import android.view.View
import com.example.camaiapi.video.Lut

/** Живой LUT прямо на видоискателе (Android 13+). На сам снимок не влияет. */
object LutPreview {
    private const val SHADER = """
uniform shader content;
uniform shader lut;
uniform float n;
half4 main(float2 p) {
    half4 c = content.eval(p);
    float b = clamp(c.b, 0.0, 1.0) * (n - 1.0);
    float b0 = floor(b);
    float b1 = min(b0 + 1.0, n - 1.0);
    float x = clamp(c.r, 0.0, 1.0) * (n - 1.0) + 0.5;
    float y = clamp(c.g, 0.0, 1.0) * (n - 1.0) + 0.5;
    half4 low = lut.eval(float2(x + b0 * n, y));
    half4 high = lut.eval(float2(x + b1 * n, y));
    return half4(mix(low.rgb, high.rgb, b - b0), c.a);
}
"""

    fun apply(view: View, lut: Lut?) {
        if (Build.VERSION.SDK_INT < 33) return
        if (lut == null) {
            view.setRenderEffect(null)
            return
        }
        try {
            // 3D LUT раскладываем в плоскую картинку: n срезов по синему друг за другом
            val n = lut.size
            val pixels = IntArray(n * n * n)
            for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
                val at = ((b * n + g) * n + r) * 3
                pixels[g * n * n + b * n + r] = (0xFF shl 24) or ((lut.data[at].toInt() and 255) shl 16) or
                    ((lut.data[at + 1].toInt() and 255) shl 8) or (lut.data[at + 2].toInt() and 255)
            }
            val atlas = Bitmap.createBitmap(pixels, n * n, n, Bitmap.Config.ARGB_8888)
            val table = BitmapShader(atlas, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            table.filterMode = BitmapShader.FILTER_MODE_LINEAR
            val shader = RuntimeShader(SHADER)
            shader.setInputShader("lut", table)
            shader.setFloatUniform("n", n.toFloat())
            view.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"))
        } catch (e: Exception) {
            Log.w("LutPreview", "предпросмотр LUT недоступен: $e")
            view.setRenderEffect(null)
        }
    }
}
