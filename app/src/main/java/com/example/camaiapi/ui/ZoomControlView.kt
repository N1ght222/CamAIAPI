package com.example.camaiapi.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/** Зум как на айфоне: круглые кнопки, а если потянуть или удержать — полукруглое колесо с делениями. */
class ZoomControlView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    var onZoom: (Float) -> Unit = {}
    var zoom = 1f
        set(value) {
            field = value
            invalidate()
        }

    /** Зум широкоугольной камеры относительно основной (например 0.65), если она есть. */
    var ultraWide: Float? = null
        set(value) {
            field = value
            invalidate()
        }

    private val presets: FloatArray
        get() = ultraWide?.let { floatArrayOf(it, 1f, 2f, 5f, 10f) } ?: floatArrayOf(1f, 2f, 5f, 10f)
    private val span = 2.6f // радиан на весь диапазон 1×…100×
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var dial = false
    private var downX = 0f
    private var lastX = 0f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val yellow = 0xFFFFD60A.toInt()

    private val openDial = Runnable { dial = true; invalidate() }
    private val closeDial = Runnable { dial = false; invalidate() }

    private fun dp(v: Float) = v * density
    private fun position(z: Float) = ln(z) / ln(100f)
    private fun radius() = width * 0.85f
    private fun format(z: Float): String =
        if (abs(z - Math.round(z)) < 0.05f || z >= 10f) "${Math.round(z)}×" else "%.1f×".format(z)

    override fun onDraw(canvas: Canvas) {
        if (dial) drawDial(canvas) else drawButtons(canvas)
    }

    private fun drawButtons(canvas: Canvas) {
        val cell = dp(48f)
        val start = width / 2f - cell * presets.size / 2f
        val cy = height - dp(30f)
        fill.color = 0x66000000
        canvas.drawRoundRect(
            RectF(start - dp(4f), cy - dp(24f), start + cell * presets.size + dp(4f), cy + dp(24f)),
            dp(24f), dp(24f), fill
        )
        val active = presets.indexOfLast { zoom >= it - 0.05f }.coerceAtLeast(0)
        for (i in presets.indices) {
            val cx = start + cell * (i + 0.5f)
            val on = i == active
            fill.color = 0x99000000.toInt()
            canvas.drawCircle(cx, cy, dp(if (on) 21f else 15f), fill)
            text.color = if (on) yellow else Color.WHITE
            text.textSize = dp(if (on) 14f else 12f)
            val label = if (on) format(zoom) else if (presets[i] < 1f) "%.1f".format(presets[i]) else "${presets[i].toInt()}"
            canvas.drawText(label, cx, cy - (text.ascent() + text.descent()) / 2f, text)
        }
    }

    private fun drawDial(canvas: Canvas) {
        val r = radius()
        val cx = width / 2f
        val cy = dp(40f) + r
        fill.color = 0xB0000000.toInt()
        canvas.drawCircle(cx, cy, r + dp(12f), fill)
        val current = position(zoom)

        fun tick(t: Float, length: Float, color: Int, label: String?) {
            val angle = (t - current) * span
            if (abs(angle) > 0.7f) return
            val s = sin(angle)
            val c = cos(angle)
            line.color = color
            line.strokeWidth = dp(if (label != null) 2f else 1f)
            canvas.drawLine(cx + s * r, cy - c * r, cx + s * (r - length), cy - c * (r - length), line)
            if (label != null) {
                text.color = Color.WHITE
                text.textSize = dp(12f)
                canvas.drawText(label, cx + s * (r - dp(30f)), cy - c * (r - dp(30f)), text)
            }
        }
        for (i in 0..80) tick(i / 80f, dp(8f), 0x88FFFFFF.toInt(), null)
        for (z in intArrayOf(1, 2, 5, 10, 30, 100)) tick(position(z.toFloat()), dp(16f), Color.WHITE, "$z")

        ultraWide?.let { tick(position(it), dp(16f), Color.WHITE, "%.1f".format(it)) }

        line.color = yellow
        line.strokeWidth = dp(3f)
        canvas.drawLine(cx, dp(26f), cx, dp(58f), line)
        text.color = yellow
        text.textSize = dp(16f)
        canvas.drawText(format(zoom), cx, dp(20f), text)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(closeDial)
                downX = event.x
                lastX = event.x
                if (!dial) postDelayed(openDial, 350)
                parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dial && abs(event.x - downX) > slop) {
                    removeCallbacks(openDial)
                    dial = true
                }
                if (dial) {
                    val t = (position(zoom) - (event.x - lastX) / (radius() * span)).coerceIn(position(ultraWide ?: 1f), 1f)
                    zoom = 100f.pow(t)
                    onZoom(zoom)
                }
                lastX = event.x
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(openDial)
                if (dial) {
                    postDelayed(closeDial, 1500)
                } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val cell = dp(48f)
                    val start = width / 2f - cell * presets.size / 2f
                    val index = ((event.x - start) / cell).toInt()
                    if (event.x >= start && index < presets.size) {
                        zoom = presets[index]
                        onZoom(zoom)
                    }
                }
            }
        }
        return true
    }
}
