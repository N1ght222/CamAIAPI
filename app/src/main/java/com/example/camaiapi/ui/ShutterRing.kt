package com.example.camaiapi.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.ceil

/** Круговая полоска вокруг кнопки спуска, пока камера снимает серию. */
class ShutterRing(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private var shown = 0f
    private var startedAt = 0L
    private var estimate = 0L
    private var animator: ValueAnimator? = null
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6 * density
        strokeCap = Paint.Cap.ROUND
        color = 0xFFFFD60A.toInt()
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 20 * density
        isFakeBoldText = true
        color = Color.BLACK
    }

    init {
        visibility = GONE
    }

    fun start(estimateMs: Long) {
        estimate = estimateMs.coerceAtLeast(300)
        startedAt = SystemClock.elapsedRealtime()
        shown = 0f
        visibility = VISIBLE
        animateTo(0.95f, estimate)
    }

    /** Реальный прогресс по снятым кадрам: полоска не отстаёт от камеры. */
    fun frames(done: Int, total: Int) {
        if (visibility != VISIBLE || total <= 0) return
        val real = done.toFloat() / total
        if (real > shown) {
            shown = real
            animateTo(maxOf(real, 0.95f), estimate * (total - done) / total + 100)
        }
    }

    fun finish() {
        animator?.cancel()
        visibility = GONE
    }

    private fun animateTo(target: Float, time: Long) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(shown, target).apply {
            duration = time
            interpolator = LinearInterpolator()
            addUpdateListener { shown = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val inset = arc.strokeWidth / 2
        canvas.drawArc(RectF(inset, inset, width - inset, height - inset), -90f, 360f * shown, false, arc)
        val left = estimate - (SystemClock.elapsedRealtime() - startedAt)
        if (estimate >= 1500 && left > 0) {
            canvas.drawText(
                "${ceil(left / 1000f).toInt()}", width / 2f,
                height / 2f - (label.ascent() + label.descent()) / 2f, label
            )
        }
    }
}
