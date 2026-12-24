package com.example.camaiapi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import com.example.camaiapi.process.AdcSr
import com.example.camaiapi.process.GallerySaver
import com.example.camaiapi.process.NeuralUpscaler
import com.example.camaiapi.process.Quality
import com.example.camaiapi.process.Sharpen
import com.example.camaiapi.video.Luts
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * ИИ-обработка в отдельном процессе (:ai). Если системе не хватит памяти, погибнет только он:
 * камера и уже сохранённый обычный снимок останутся.
 */
class AiService : Service() {

    companion object {
        const val ACTION = "com.example.camaiapi.AI_STATE"

        fun start(
            context: Context, input: File, name: String, exif: Int, engine: String, lut: String, minSide: Int,
            quality: String
        ) {
            val intent = Intent(context, AiService::class.java)
                .putExtra("input", input.path).putExtra("name", name).putExtra("exif", exif)
                .putExtra("engine", engine).putExtra("lut", lut).putExtra("minSide", minSide)
                .putExtra("quality", quality)
            context.startForegroundService(intent)
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var lastPercent = -1

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(text: String, percent: Int): Notification =
        Notification.Builder(this, "ai")
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("ИИ обрабатывает фото")
            .setContentText(text)
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("ai", "ИИ-обработка", NotificationManager.IMPORTANCE_LOW))
        val first = notification("В очереди", 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, first)
        }
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        executor.execute {
            val lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "camaiapi:ai")
            lock.acquire(3 * 60 * 60 * 1000L)
            try {
                process(intent)
            } finally {
                lock.release()
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun report(progress: Float, text: String) {
        val percent = (progress * 100).toInt()
        if (percent == lastPercent) return
        lastPercent = percent
        sendBroadcast(
            Intent(ACTION).setPackage(packageName)
                .putExtra("progress", progress).putExtra("text", "$percent% $text")
        )
        getSystemService(NotificationManager::class.java).notify(1, notification(text, percent))
    }

    private fun process(job: Intent) {
        val input = File(job.getStringExtra("input") ?: return)
        val engine = job.getStringExtra("engine") ?: "NPU"
        var uri: String? = null
        var message: String
        val started = System.currentTimeMillis()
        lastPercent = -1
        try {
            var source = BitmapFactory.decodeFile(input.path) ?: error("не читается кадр")
            var result: Bitmap
            val quality = Quality.values().firstOrNull { it.name == job.getStringExtra("quality") } ?: Quality.HIGH
            var note = ""
            val limit = if (engine == "ADCSR") quality.adcSide else quality.x4Side
            val input0 = max(source.width, source.height)
            if (input0 > limit) {
                source = Bitmap.createScaledBitmap(source, source.width * limit / input0, source.height * limit / input0, true)
            }
            if (engine == "ADCSR") {
                val model = AdcSr.model(this) { report(0.3f * it, "качаю AdcSR (914 МБ)") }
                report(0.31f, "загружаю модель")
                result = AdcSr.upscale(model, source) { report(0.31f + 0.65f * it, eta(it, "AdcSR")) }
            } else {
                val chosen = NeuralUpscaler.Backend.valueOf(engine)
                val factor = if (max(source.width, source.height) <= 1024) 4 else 2
                report(0.03f, "загружаю модель")
                fun run(backend: NeuralUpscaler.Backend) =
                    NeuralUpscaler.upscale(this, source, factor, backend, quality.texture) {
                        report(0.05f + 0.91f * it, eta(it, "x4plus"))
                    }
                result = try {
                    run(chosen)
                } catch (e: Exception) {
                    if (chosen != NeuralUpscaler.Backend.GPU) throw e
                    note = " (GPU не запустился: ${e.message}; посчитано на Hexagon)"
                    firstTile = 0L
                    run(NeuralUpscaler.Backend.NPU)
                }
            }
            report(0.97f, "резкость")
            result = Sharpen.apply(result, quality.output)
            firstTile = 0L
            val minSide = job.getIntExtra("minSide", 0)
            val side = max(result.width, result.height)
            if (side < minSide) {
                result = Bitmap.createScaledBitmap(result, result.width * minSide / side, result.height * minSide / side, true)
            }
            report(0.98f, "сохраняю")
            Luts.load(File(filesDir, "luts"), job.getStringExtra("lut") ?: "")?.let { result = Luts.apply(result, it) }
            val saved = GallerySaver.saveJpeg(this, result, "${job.getStringExtra("name")}_AI", job.getIntExtra("exif", 1))
                ?: error("не удалось сохранить")
            uri = saved.toString()
            message = "ИИ $engine ${quality.label}: %.0f с".format((System.currentTimeMillis() - started) / 1000.0) + note
        } catch (e: Throwable) {
            message = "ИИ $engine не справился: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            input.delete()
        }
        sendBroadcast(
            Intent(ACTION).setPackage(packageName)
                .putExtra("done", true).putExtra("uri", uri).putExtra("text", message)
        )
    }

    private var firstTile = 0L
    private var firstProgress = 0f

    private fun eta(p: Float, name: String): String {
        val now = System.currentTimeMillis()
        if (firstTile == 0L) {
            firstTile = now
            firstProgress = p
        }
        if (p <= firstProgress) return name
        val left = ((now - firstTile) / (p - firstProgress) * (1 - p) / 1000).toInt()
        return if (left >= 90) "$name, ещё ~${left / 60} мин" else "$name, ещё ~$left с"
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
        // завершаем процесс :ai, чтобы сразу вернуть системе всю память модели
        Process.killProcess(Process.myPid())
    }
}
