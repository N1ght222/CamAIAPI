package com.example.camaiapi.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Помогает не терять луну: запоминает, где она была в кадре, а когда она ушла,
 * по гироскопу показывает стрелкой на краю, куда повернуть телефон.
 */
class MoonFinderView(context: Context) : View(context), SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD60A.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 5 * density
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD60A.toInt()
        textSize = 14 * density
        textAlign = Paint.Align.CENTER
        setShadowLayer(4f, 0f, 0f, 0xFF000000.toInt())
    }

    private var grab: (() -> Bitmap?)? = null
    private var zoom: () -> Float = { 1f }
    private var viewScale: () -> Float = { 1f }
    private var focalX = 0.7f
    private var focalY = 0.55f

    private var seen = false
    private var visibleNow = false
    private var lastX = 0.5f
    private var lastY = 0.5f
    private var turnX = 0f
    private var turnY = 0f
    private var lastTime = 0L

    private val look = object : Runnable {
        override fun run() {
            val frame = grab?.invoke()
            if (frame != null) detect(frame)
            invalidate()
            if (grab != null) postDelayed(this, 300)
        }
    }

    /** [focal] — фокусное расстояние в долях ширины и высоты портретного кадра. */
    fun start(source: () -> Bitmap?, focal: Pair<Float, Float>?, zoomNow: () -> Float, scaleNow: () -> Float) {
        stop()
        grab = source
        zoom = zoomNow
        viewScale = scaleNow
        if (focal != null) {
            focalX = focal.first
            focalY = focal.second
        }
        seen = false
        lastTime = 0L
        visibility = VISIBLE
        manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        post(look)
    }

    fun stop() {
        grab = null
        removeCallbacks(look)
        manager.unregisterListener(this)
        visibility = GONE
    }

    /** Луна — небольшое яркое пятно. */
    private fun detect(frame: Bitmap) {
        val w = frame.width
        val h = frame.height
        val pixels = IntArray(w * h)
        frame.getPixels(pixels, 0, w, 0, 0, w, h)
        val light = IntArray(w * h) {
            val p = pixels[it]
            (((p shr 16) and 255) + ((p shr 8) and 255) + (p and 255)) / 3
        }
        var peak = 0
        for (v in light) if (v > peak) peak = v
        var count = 0
        var sumX = 0f
        var sumY = 0f
        if (peak >= 140) {
            for (i in light.indices) if (light[i] >= peak * 0.85f) {
                count++
                sumX += i % w
                sumY += i / w
            }
        }
        visibleNow = false
        if (count == 0 || count > w * h / 12) return
        // кадр миниатюры не учитывает растяжение на экране при большом зуме
        val x = 0.5f + (sumX / count / w - 0.5f) * viewScale()
        val y = 0.5f + (sumY / count / h - 0.5f) * viewScale()
        if (x !in 0f..1f || y !in 0f..1f) return
        visibleNow = true
        seen = true
        lastX = x
        lastY = y
        turnX = 0f
        turnY = 0f
    }

    override fun onSensorChanged(event: SensorEvent) {
        val dt = if (lastTime == 0L) 0f else (event.timestamp - lastTime) * 1e-9f
        lastTime = event.timestamp
        if (dt > 0.2f) return
        turnX += event.values[0] * dt
        turnY += event.values[1] * dt
        if (!visibleNow && seen) invalidate()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDraw(canvas: Canvas) {
        if (!seen || visibleNow) return
        // где луна сейчас, если телефон повернули с момента, когда мы её видели
        val x = lastX + focalX * zoom() * turnY
        val y = lastY + focalY * zoom() * turnX
        val angle = atan2((y - 0.5f) * height, (x - 0.5f) * width)
        val c = cos(angle)
        val s = sin(angle)
        val margin = 28 * density
        val reach = min(
            (width / 2f - margin) / maxOf(abs(c), 0.001f),
            (height / 2f - margin) / maxOf(abs(s), 0.001f)
        )
        val tipX = width / 2f + c * reach
        val tipY = height / 2f + s * reach
        val size = 18 * density
        val path = Path()
        path.moveTo(tipX - c * size - s * size, tipY - s * size + c * size)
        path.lineTo(tipX, tipY)
        path.lineTo(tipX - c * size + s * size, tipY - s * size - c * size)
        canvas.drawPath(path, paint)
        canvas.drawText("Луна там", width / 2f + c * (reach - 56 * density), height / 2f + s * (reach - 56 * density), text)
    }
}
