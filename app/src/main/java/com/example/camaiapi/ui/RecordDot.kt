package com.example.camaiapi.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/** Красная середина кнопки спуска в режиме видео: круг превращается в квадрат при записи. */
class RecordDot(context: Context) : View(context) {
    private var shape = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF3B30.toInt() }

    fun setRecording(on: Boolean) {
        ValueAnimator.ofFloat(shape, if (on) 1f else 0f).apply {
            duration = 260
            addUpdateListener { shape = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val size = width * (0.74f - 0.36f * shape)
        val radius = size / 2f * (1f - shape) + 8f * resources.displayMetrics.density * shape
        val left = (width - size) / 2f
        val top = (height - size) / 2f
        canvas.drawRoundRect(left, top, left + size, top + size, radius, radius, paint)
    }
}
