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
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Поиск луны. Кандидат — маленькое круглое яркое пятно на тёмном фоне выше горизонта
 * (так отсеиваются лампы и окна). Найденное обводим кружком и стрелками ведём в центр,
 * после этого включается зум; если луна ушла из кадра, стрелка по гироскопу показывает, куда повернуть.
 */
class MoonFinderView(context: Context) : View(context), SensorEventListener {
    private class Spot(val x: Float, val y: Float, val score: Float)

    private val manager = context.getSystemService(SensorManager::class.java)
    private val density = resources.displayMetrics.density
    private val yellow = 0xFFFFD60A.toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = yellow
        style = Paint.Style.STROKE
        strokeWidth = 4 * density
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = yellow
        textSize = 14 * density
        textAlign = Paint.Align.CENTER
        setShadowLayer(4f, 0f, 0f, 0xFF000000.toInt())
    }

    private var grab: (() -> Bitmap?)? = null
    private var zoom: () -> Float = { 1f }
    private var viewScale: () -> Float = { 1f }
    private var centered: () -> Unit = {}
    private var focalX = 0.7f
    private var focalY = 0.55f

    private var locked = false
    private var visibleNow = false
    private var sentCentered = false
    private var streak = 0
    private var candidate: Spot? = null
    private var tap: Spot? = null
    // направление на луну относительно оси камеры в момент, когда видели её в последний раз
    private var offsetX = 0f
    private var offsetY = 0f
    private var turnX = 0f
    private var turnY = 0f
    private var lastTime = 0L
    private val up = floatArrayOf(0f, 1f, 0f)

    // без этого слой занимал весь экран и выталкивал нижнюю панель с кнопкой спуска
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(widthMeasureSpec) else 0
        val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(heightMeasureSpec) else 0
        setMeasuredDimension(width, height)
    }

    private val look = object : Runnable {
        override fun run() {
            val frame = grab?.invoke()
            if (frame != null) detect(frame)
            invalidate()
            if (grab != null) postDelayed(this, 300)
        }
    }

    /** [focal] — фокусное расстояние в долях ширины и высоты портретного кадра. */
    fun start(
        source: () -> Bitmap?, focal: Pair<Float, Float>?, zoomNow: () -> Float, scaleNow: () -> Float,
        onCentered: () -> Unit
    ) {
        stop()
        grab = source
        zoom = zoomNow
        viewScale = scaleNow
        centered = onCentered
        if (focal != null) {
            focalX = focal.first
            focalY = focal.second
        }
        locked = false
        sentCentered = false
        visibleNow = false
        streak = 0
        lastTime = 0L
        visibility = VISIBLE
        for (type in intArrayOf(Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GRAVITY)) {
            manager.getDefaultSensor(type)?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        }
        post(look)
    }

    fun stop() {
        grab = null
        tap = null
        removeCallbacks(look)
        manager.unregisterListener(this)
        visibility = GONE
    }

    /** Человек сам показал луну пальцем: берём яркое пятно рядом без проверок. */
    fun select(x: Float, y: Float) {
        tap = Spot(x, y, 0f)
    }

    private fun predictedX() = 0.5f + focalX * zoom() * (offsetX + turnY)
    private fun predictedY() = 0.5f + focalY * zoom() * (offsetY + turnX)

    /** Высота точки кадра над горизонтом, градусы. [x], [y] — доли экрана. */
    private fun elevation(x: Float, y: Float): Float {
        val dx = (x - 0.5f) / (focalX * zoom())
        val dy = (0.5f - y) / (focalY * zoom())
        val length = sqrt(dx * dx + dy * dy + 1f)
        val gravity = sqrt(up[0] * up[0] + up[1] * up[1] + up[2] * up[2]).coerceAtLeast(0.1f)
        val dot = (dx * up[0] + dy * up[1] - up[2]) / (length * gravity)
        return Math.toDegrees(asin(dot.coerceIn(-1f, 1f)).toDouble()).toFloat()
    }

    private fun spots(frame: Bitmap, strict: Boolean): List<Spot> {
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
        if (peak < (if (strict) 150 else 90)) return emptyList()
        val threshold = peak * 0.8f
        val used = BooleanArray(w * h)
        val stack = IntArray(w * h)
        val result = mutableListOf<Spot>()
        // угол, который занимает высота кадра при текущем зуме
        val frameAngle = 2f * atan(0.5f / focalY) * 57.3f / zoom()
        for (start in light.indices) {
            if (used[start] || light[start] < threshold) continue
            var size = 0
            var top = 1
            var count = 0
            var minX = w
            var maxX = 0
            var minY = h
            var maxY = 0
            var sumX = 0f
            var sumY = 0f
            stack[0] = start
            used[start] = true
            while (top > 0) {
                val i = stack[--top]
                val x = i % w
                val y = i / w
                count++
                sumX += x
                sumY += y
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                for (n in intArrayOf(if (x > 0) i - 1 else -1, if (x < w - 1) i + 1 else -1, i - w, i + w)) {
                    if (n >= 0 && n < w * h && !used[n] && light[n] >= threshold) {
                        used[n] = true
                        stack[top++] = n
                    }
                }
            }
            size = maxOf(maxX - minX + 1, maxY - minY + 1)
            val cx = sumX / count
            val cy = sumY / count
            // кадр не учитывает растяжение видоискателя при большом зуме
            val sx = 0.5f + (cx / w - 0.5f) * viewScale()
            val sy = 0.5f + (cy / h - 0.5f) * viewScale()
            if (sx !in 0f..1f || sy !in 0f..1f) continue
            var score = 1f
            if (strict) {
                val diameter = size.toFloat() / h * frameAngle * viewScale()
                if (diameter > 1.6f) continue // крупнее луны: лампа или окно
                val width = (maxX - minX + 1).toFloat()
                val height = (maxY - minY + 1).toFloat()
                if (size > 3 && (width / height !in 0.6f..1.7f || count < 0.5f * width * height)) continue
                // вокруг луны темно
                val radius = size * 2 + 3
                var around = 0f
                var samples = 0
                for (k in 0 until 16) {
                    val a = k * 0.3927f
                    val x = (cx + cos(a) * radius).toInt()
                    val y = (cy + sin(a) * radius).toInt()
                    if (x in 0 until w && y in 0 until h) {
                        around += light[y * w + x]
                        samples++
                    }
                }
                val background = if (samples > 0) around / samples else 255f
                if (background > 0.45f * peak) continue
                if (elevation(sx, sy) < 3f) continue // ниже горизонта луны не бывает
                score = (light[start] - background) / 255f
            }
            result.add(Spot(sx, sy, score))
        }
        return result
    }

    private fun detect(frame: Bitmap) {
        visibleNow = false
        val wanted = tap
        val found: Spot? = when {
            wanted != null -> spots(frame, false).minByOrNull { abs(it.x - wanted.x) + abs(it.y - wanted.y) }
                ?.takeIf { abs(it.x - wanted.x) + abs(it.y - wanted.y) < 0.25f }
            // уже ведём луну: ищем рядом с тем местом, где она должна быть
            locked -> spots(frame, false).minByOrNull { abs(it.x - predictedX()) + abs(it.y - predictedY()) }
                ?.takeIf { abs(it.x - predictedX()) + abs(it.y - predictedY()) < 0.35f }
            else -> spots(frame, true).maxByOrNull { it.score }
        }
        if (found == null) {
            streak = 0
            return
        }
        val previous = candidate
        candidate = found
        streak = if (previous != null && abs(previous.x - found.x) + abs(previous.y - found.y) < 0.15f) streak + 1 else 1
        // захватываем цель только после трёх совпадений подряд
        if (!locked && wanted == null && streak < 3) return
        if (wanted != null) sentCentered = false
        tap = null
        locked = true
        visibleNow = true
        offsetX = (found.x - 0.5f) / (focalX * zoom())
        offsetY = (found.y - 0.5f) / (focalY * zoom())
        turnX = 0f
        turnY = 0f
        if (!sentCentered && zoom() < 5f && abs(found.x - 0.5f) < 0.045f && abs(found.y - 0.5f) < 0.045f) {
            sentCentered = true
            post { centered() }
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_GRAVITY) {
            event.values.copyInto(up, 0, 0, 3)
            return
        }
        val dt = if (lastTime == 0L) 0f else (event.timestamp - lastTime) * 1e-9f
        lastTime = event.timestamp
        if (dt > 0.2f) return
        turnX += event.values[0] * dt
        turnY += event.values[1] * dt
        if (locked && !visibleNow) invalidate()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDraw(canvas: Canvas) {
        if (!locked) {
            canvas.drawText("Ищу луну: наведи на небо или нажми на неё", width / 2f, height * 0.16f, text)
            return
        }
        val x = if (visibleNow) 0.5f + focalX * zoom() * offsetX else predictedX()
        val y = if (visibleNow) 0.5f + focalY * zoom() * offsetY else predictedY()
        val inside = x in 0.03f..0.97f && y in 0.03f..0.97f
        if (inside) canvas.drawCircle(x * width, y * height, 24 * density, paint)
        if (inside && (zoom() >= 5f || (abs(x - 0.5f) < 0.045f && abs(y - 0.5f) < 0.045f))) return

        // стрелка на краю: в какую сторону повернуть телефон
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
        canvas.drawText(if (inside) "Подведи в центр" else "Луна там", width / 2f, height * 0.16f, text)
    }
}
