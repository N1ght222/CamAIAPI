package com.example.camaiapi

import android.app.ActivityManager
import android.app.ApplicationExitInfo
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
import com.example.camaiapi.process.DarkGuard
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

        /** [fallback] — готовый обычный снимок: попадёт в галерею, только если ИИ не справится. */
        fun start(
            context: Context, input: File, fallback: File, name: String, exif: Int, engine: String,
            processor: String, lut: String, minSide: Int, quality: String,
            strength: Int, passes: Int, retryNpu: Boolean
        ) {
            val intent = Intent(context, AiService::class.java)
                .putExtra("input", input.path).putExtra("name", name).putExtra("exif", exif)
                .putExtra("engine", engine).putExtra("lut", lut).putExtra("minSide", minSide)
                .putExtra("quality", quality)
                .putExtra("fallback", fallback.path).putExtra("processor", processor)
                .putExtra("strength", strength).putExtra("passes", passes).putExtra("retryNpu", retryNpu)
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
        val fallback = File(job.getStringExtra("fallback") ?: return)
        val engine = job.getStringExtra("engine") ?: "X4"
        val processor = job.getStringExtra("processor") ?: "NPU"
        val name = job.getStringExtra("name") ?: "camaiapi"
        val exif = job.getIntExtra("exif", 1)
        var uri: String? = null
        var message: String
        val started = System.currentTimeMillis()
        lastPercent = -1
        firstTile = 0L
        try {
            var source = BitmapFactory.decodeFile(input.path) ?: error("не читается кадр")
            val quality = Quality.values().firstOrNull { it.name == job.getStringExtra("quality") } ?: Quality.HIGH
            val minSide = job.getIntExtra("minSide", 0)
            var note = ""
            val limit = if (engine == "ADCSR") quality.adcSide else quality.x4Side
            val input0 = max(source.width, source.height)
            if (input0 > limit) {
                source = Bitmap.createScaledBitmap(source, source.width * limit / input0, source.height * limit / input0, true)
            }
            val original = source
            var result = if (engine == "ADCSR") {
                runAdcSr(source, job.getIntExtra("passes", 1), processor) {
                    note += it
                }
            } else {
                val factor = if (max(source.width, source.height) <= 1024) 4 else 2
                report(0.03f, "загружаю модель")
                fun run(backend: NeuralUpscaler.Backend) =
                    NeuralUpscaler.upscale(this, source, factor, backend, quality.texture) {
                        report(0.05f + 0.9f * it, eta(it, "x4plus"))
                    }
                try {
                    run(NeuralUpscaler.Backend.valueOf(processor))
                } catch (e: Exception) {
                    if (processor == "CPU") throw e
                    note = " (NPU не запустился: ${e.message}; посчитано на CPU)"
                    firstTile = 0L
                    run(NeuralUpscaler.Backend.CPU)
                }
            }
            if (engine == "ADCSR") result = Sharpen.anchor(result, original)
            result = Sharpen.blend(result, original, job.getIntExtra("strength", 70) / 100f)
            val side = max(result.width, result.height)
            // два прохода дают картинку крупнее нужной — сжимаем, фактура становится плотнее
            val target = if (minSide > 0 && side > 2 * minSide) minSide * 2 else max(side, minSide)
            if (target > side) {
                result = Sharpen.resize(result, result.width * target / side, result.height * target / side)
            } else if (target < side) {
                result = Bitmap.createScaledBitmap(result, result.width * target / side, result.height * target / side, true)
            }
            report(0.96f, "завершаю")
            // резкость поверх ИИ не накладываем (давала белую обводку); тени чистим только на совсем тёмном кадре
            if (isVeryDark(result)) result = DarkGuard.apply(result)
            Luts.load(File(filesDir, "luts"), job.getStringExtra("lut") ?: "")?.let { result = Luts.apply(result, it) }
            report(0.99f, "сохраняю")
            val saved = GallerySaver.saveJpeg(this, result, name, exif) ?: error("не удалось сохранить")
            uri = saved.toString()
            fallback.delete()
            message = "ИИ $engine $processor ${quality.label}: %.0f с".format((System.currentTimeMillis() - started) / 1000.0) + note
        } catch (e: Throwable) {
            message = "ИИ не справился (${e.message ?: e.javaClass.simpleName}), сохранён обычный снимок"
            // ИИ не вышел — отдаём в галерею обычный снимок
            try {
                BitmapFactory.decodeFile(fallback.path)?.let {
                    uri = GallerySaver.saveJpeg(this, it, name, exif)?.toString()
                    if (uri != null) fallback.delete()
                }
            } catch (second: Throwable) {
                message += "; он сохранится при следующем запуске"
            }
        } finally {
            input.delete()
        }
        sendBroadcast(
            Intent(ACTION).setPackage(packageName)
                .putExtra("done", true).putExtra("uri", uri).putExtra("text", message)
        )
    }

    private fun runAdcSr(source: Bitmap, passes: Int, processor: String, note: (String) -> Unit): Bitmap {
        // второй проход: результат первого, уменьшенный до 2x, подаём в модель ещё раз
        val twice = passes >= 2 && max(source.width, source.height) <= 640
        if (passes >= 2 && !twice) note(" (кадр велик для второго прохода)")

        fun run(parts: List<File>, nativeDir: String?): Bitmap {
            val share = if (twice) 0.13f else 0.64f
            // запоминаем, докуда дошёл NPU: пригодится, если процесс упадёт
            fun mark(p: Float) {
                if (nativeDir != null) {
                    getSharedPreferences("ai", MODE_PRIVATE).edit().putInt("npuPercent", (p * 100).toInt()).commit()
                }
            }
            val first = AdcSr.upscale(parts, source, nativeDir) {
                mark(it)
                report(0.31f + share * it, eta(it * (if (twice) 0.2f else 1f), "AdcSR"))
            }
            if (!twice) return first
            val middle = Bitmap.createScaledBitmap(first, source.width * 2, source.height * 2, true)
            return AdcSr.upscale(parts, middle, nativeDir) {
                mark(it)
                report(0.44f + 0.51f * it, eta(0.2f + 0.8f * it, "AdcSR, проход 2"))
            }
        }

        if (processor == "NPU") {
            val state = getSharedPreferences("ai", MODE_PRIVATE)
            if (state.getBoolean("npuRunning", false)) {
                val why = npuCrashReason(state.getInt("npuPid", 0), state.getInt("npuPercent", 0))
                state.edit().putBoolean("npuRunning", false).commit()
                note(" (в прошлый раз NPU уронил процесс$why; этот снимок на CPU)")
            } else {
                try {
                    val model = AdcSr.npuModel(this) { report(0.3f * it, "качаю AdcSR для NPU (1 ГБ)") }
                    report(0.31f, "загружаю модель")
                    state.edit().putBoolean("npuRunning", true)
                        .putInt("npuPid", Process.myPid()).putInt("npuPercent", 0).commit()
                    return run(model, applicationInfo.nativeLibraryDir)
                } catch (e: Throwable) {
                    note(" (NPU не справился: ${e.message?.take(300)}; посчитано на CPU)")
                    firstTile = 0L
                } finally {
                    state.edit().putBoolean("npuRunning", false).commit()
                }
            }
        }
        val model = AdcSr.model(this) { report(0.3f * it, "качаю AdcSR (914 МБ)") }
        report(0.31f, "загружаю модель")
        return run(listOf(model), null)
    }

    /** Где и почему упал процесс [pid], в котором считал NPU. Причину Android сообщает с версии 11. */
    private fun npuCrashReason(pid: Int, percent: Int): String {
        var text = if (percent == 0) " при загрузке модели или на первой плитке" else " на $percent% счёта"
        if (Build.VERSION.SDK_INT >= 31) text += ", чип ${Build.SOC_MODEL}"
        if (Build.VERSION.SDK_INT < 30 || pid == 0) return text
        val exit = getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(packageName, pid, 1).firstOrNull() ?: return text
        val reason = when (exit.reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> "не хватило памяти"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "сбой в нативной библиотеке"
            ApplicationExitInfo.REASON_CRASH -> "ошибка в коде приложения"
            ApplicationExitInfo.REASON_SIGNALED -> "убит сигналом ${exit.status}"
            else -> "код ${exit.reason}/${exit.status}"
        }
        return "$text: $reason, ${exit.description ?: "без описания"}, память ${exit.pss / 1024} МБ"
    }

    private fun isVeryDark(picture: Bitmap): Boolean {
        val small = Bitmap.createScaledBitmap(picture, 32, 32, true)
        val pixels = IntArray(32 * 32)
        small.getPixels(pixels, 0, 32, 0, 0, 32, 32)
        return pixels.sumOf { ((it shr 16) and 255) + ((it shr 8) and 255) + (it and 255) } / (32 * 32 * 3) < 50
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
