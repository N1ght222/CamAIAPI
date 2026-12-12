package com.example.camaiapi.ui

import android.content.Context
import android.util.AttributeSet
import android.view.TextureView

/**
 * TextureView, который сохраняет заданное соотношение сторон (setAspectRatio),
 * а не растягивается на весь родительский контейнер. Стандартный паттерн из
 * примеров Google Camera2 (Camera2Basic AutoFitTextureView) — не моя догадка,
 * логика измерения давно известна и воспроизводится один в один.
 */
class AutoFitTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : TextureView(context, attrs, defStyle) {

    private var ratioWidth = 0
    private var ratioHeight = 0

    /** Вызывать до того, как размер реально понадобится (например, сразу в onCreate). */
    fun setAspectRatio(width: Int, height: Int) {
        require(width > 0 && height > 0) { "width и height должны быть положительными" }
        ratioWidth = width
        ratioHeight = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        if (ratioWidth == 0 || ratioHeight == 0) {
            setMeasuredDimension(width, height)
        } else if (width < height * ratioWidth / ratioHeight) {
            setMeasuredDimension(width, width * ratioHeight / ratioWidth)
        } else {
            setMeasuredDimension(height * ratioWidth / ratioHeight, height)
        }
    }
}
