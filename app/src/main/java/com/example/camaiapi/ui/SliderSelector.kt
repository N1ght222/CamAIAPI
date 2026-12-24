package com.example.camaiapi.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/** Ползунок с подписями: бегунок можно тащить пальцем или нажать на вариант. */
@SuppressLint("ViewConstructor")
class SliderSelector(
    context: Context,
    private val options: List<String>,
    selected: Int,
    private val active: Boolean,
    private val onSelect: (Int) -> Unit
) : View(context) {
    private val density = resources.displayMetrics.density
    private var index = selected.coerceIn(0, options.lastIndex)
    private var position = index.toFloat()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (46 * density).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val cell = width.toFloat() / options.size
        val radius = height / 2f
        paint.color = 0x22FFFFFF
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), radius, radius, paint)
        val pad = 3 * density
        paint.color = if (active) 0xFFFFD60A.toInt() else 0x55FFFFFF
        canvas.drawRoundRect(
            RectF(position * cell + pad, pad, (position + 1) * cell - pad, height - pad), radius, radius, paint
        )
        options.forEachIndexed { i, label ->
            val on = i == Math.round(position)
            text.color = if (on) Color.BLACK else if (active) Color.WHITE else 0x66FFFFFF
            text.isFakeBoldText = on
            text.textSize = 14 * density
            val available = cell - 10 * density
            val measured = text.measureText(label)
            if (measured > available) text.textSize *= available / measured
            canvas.drawText(label, (i + 0.5f) * cell, height / 2f - (text.ascent() + text.descent()) / 2f, text)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!active) return false
        val cell = width.toFloat() / options.size
        val under = (event.x / cell - 0.5f).coerceIn(0f, options.lastIndex.toFloat())
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> parent.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_MOVE -> {
                position = under
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val target = Math.round(under)
                ValueAnimator.ofFloat(position, target.toFloat()).apply {
                    duration = 160
                    addUpdateListener { position = it.animatedValue as Float; invalidate() }
                    start()
                }
                if (target != index) {
                    index = target
                    postDelayed({ onSelect(target) }, 170)
                }
            }
        }
        return true
    }
}
