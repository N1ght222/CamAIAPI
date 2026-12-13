package com.example.camaiapi.ui

import android.content.Context
import android.util.AttributeSet
import android.view.TextureView

/**
 * TextureView, который держит заданное соотношение сторон (setAspectRatio) и
 * сам подбирает высоту под ширину. Никаких матриц поверх не нужно: превью
 * показывается ровно в тех пропорциях, в которых его отдаёт камера.
 */
class AutoFitTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : TextureView(context, attrs, defStyle) {

    private var ratioWidth = 0
    private var ratioHeight = 0

    /** Соотношение сторон В ТОМ ВИДЕ, как оно должно быть на экране (для портрета — 3:4). */
    fun setAspectRatio(width: Int, height: Int) {
        require(width > 0 && height > 0) { "width и height должны быть положительными" }
        ratioWidth = width
        ratioHeight = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        if (ratioWidth == 0 || ratioHeight == 0) {
            setMeasuredDimension(w, h)
            return
        }
        val wantedH = w * ratioHeight / ratioWidth
        if (hMode == MeasureSpec.UNSPECIFIED || wantedH <= h) {
            setMeasuredDimension(w, wantedH)
        } else {
            setMeasuredDimension(h * ratioWidth / ratioHeight, h)
        }
    }
}
