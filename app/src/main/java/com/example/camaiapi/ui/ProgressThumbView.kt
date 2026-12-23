package com.example.camaiapi.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.animation.LinearInterpolator
import androidx.appcompat.widget.AppCompatImageView

/** Миниатюра, которая во время обработки постепенно «проявляется» снизу вверх. */
class ProgressThumbView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    AppCompatImageView(context, attrs) {

    private var shown = 0f
    private var busy = false
    private var animator: ValueAnimator? = null
    private val density = resources.displayMetrics.density
    private val shade = Paint().apply { color = 0xC8000000.toInt() }
    private val edgePaint = Paint().apply { color = Color.WHITE }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 14f * density
        isFakeBoldText = true
        setShadowLayer(3f * density, 0f, 0f, Color.BLACK)
    }

    fun start(preview: Bitmap?) {
        animator?.cancel()
        if (preview != null) setImageBitmap(preview) else setImageDrawable(null)
        shown = 0f
        busy = true
        invalidate()
    }

    fun progressTo(value: Float) {
        if (!busy || value <= shown) return
        animator?.cancel()
        animator = ValueAnimator.ofFloat(shown, value.coerceAtMost(1f)).apply {
            duration = 250
            interpolator = LinearInterpolator()
            addUpdateListener { shown = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    fun finish(result: Bitmap?) {
        animator?.cancel()
        busy = false
        if (result != null) setImageBitmap(result)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!busy) return
        val left = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        val right = (width - paddingRight).toFloat()
        val bottom = (height - paddingBottom).toFloat()
        val edge = bottom - (bottom - top) * shown
        canvas.drawRect(left, top, right, edge, shade)
        canvas.drawRect(left, edge - density, right, edge, edgePaint)
        canvas.drawText("${(shown * 100).toInt()}%", width / 2f, height / 2f - (label.ascent() + label.descent()) / 2f, label)
    }
}
