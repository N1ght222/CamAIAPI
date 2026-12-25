package com.example.camaiapi.video

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.abs

/**
 * «Super Steady» по гироскопу: работает при любом разрешении и fps, потому что кадр сдвигает наш GPU,
 * а не камера. Платой за это идёт обрезка краёв ([CROP]).
 * [focal] — фокусное расстояние в пикселях выходного кадра.
 */
class Stabilizer(
    context: Context,
    private val focal: Float,
    private val width: Int,
    private val height: Int,
    private val smoothing: Float,
    private val realtimeClock: Boolean
) : SensorEventListener {

    companion object {
        const val CROP = 1.2f
        private const val SIZE = 512
    }

    @Volatile var zoom = 1f
    private val manager = context.getSystemService(SensorManager::class.java)
    private val thread = HandlerThread("gyro").apply { start() }
    private val times = LongArray(SIZE)
    private val angles = Array(SIZE) { FloatArray(3) }
    private var count = 0
    private var last = 0L
    private val smooth = FloatArray(3)
    private var initialized = false

    fun start() {
        val gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
        manager.registerListener(this, gyro, 5000, Handler(thread.looper))
    }

    fun release() {
        manager.unregisterListener(this)
        thread.quitSafely()
    }

    @Synchronized
    override fun onSensorChanged(event: SensorEvent) {
        val dt = if (last == 0L) 0f else (event.timestamp - last) * 1e-9f
        last = event.timestamp
        val previous = angles[(count + SIZE - 1) % SIZE]
        val slot = angles[count % SIZE]
        for (i in 0 until 3) slot[i] = previous[i] + if (dt < 0.1f) event.values[i] * dt else 0f
        times[count % SIZE] = event.timestamp
        count++
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** Возвращает [сдвиг X, сдвиг Y (пиксели), поворот (радианы)] для кадра с меткой времени [timestamp]. */
    @Synchronized
    fun correction(timestamp: Long): FloatArray {
        if (count == 0) return floatArrayOf(0f, 0f, 0f)
        val wanted = timestamp + 15_000_000L // середина экспозиции и считывания
        var index = count - 1
        if (realtimeClock) {
            while (index > 0 && index > count - SIZE && times[index % SIZE] > wanted) index--
        }
        val actual = angles[index % SIZE]
        if (!initialized) {
            actual.copyInto(smooth)
            initialized = true
        }
        val margin = (1f - 1f / CROP) / 2f
        val f = focal * zoom // при зуме то же дрожание сдвигает кадр сильнее
        val limits = floatArrayOf(margin * height / f, margin * width / f, 0.05f)
        val delta = FloatArray(3)
        for (i in 0 until 3) {
            smooth[i] += (actual[i] - smooth[i]) * smoothing
            val d = actual[i] - smooth[i]
            // не выходим за запас обрезки: при быстрой проводке догоняем
            delta[i] = if (abs(d) > limits[i]) limits[i] * Math.signum(d) else d
            smooth[i] = actual[i] - delta[i]
        }
        return floatArrayOf(f * delta[1], -f * delta[0], -delta[2])
    }
}
