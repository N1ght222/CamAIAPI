package com.example.camaiapi

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.exifinterface.media.ExifInterface
import com.example.camaiapi.capture.RawBurstCaptureManager
import com.example.camaiapi.capture.RawBurstCaptureManager.RawFrame
import com.example.camaiapi.process.GallerySaver
import com.example.camaiapi.process.Parallel
import com.example.camaiapi.process.SimpleDebayer
import com.example.camaiapi.ui.AutoFitTextureView
import com.example.camaiapi.process.RawMerger
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Экран камеры: видоискатель 4:3 на всю ширину (как в gcam), снизу затвор,
 * превью последнего снимка и кнопка «i» с технической информацией.
 *
 * Активити зафиксирована в портрете (см. манифест). Поворот телефона НЕ
 * пересобирает превью — вместо этого крутятся иконки интерфейса, а угол
 * поворота телефона записывается в EXIF снимка. Так и делает gcam.
 */
class MainActivity : AppCompatActivity() {

    private enum class SaveFormat(val label: String, val jpg: Boolean, val raw: Boolean) {
        RAW_JPG("RAW+JPG", true, true),
        RAW_ONLY("RAW", false, true),
        JPG_ONLY("JPG", true, false)
    }

    private var saveFormat = SaveFormat.RAW_JPG
    private lateinit var formatButton: TextView

    private lateinit var root: View
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var statusText: TextView
    private lateinit var debugText: TextView
    private lateinit var infoButton: TextView
    private lateinit var thumbView: ImageView
    private lateinit var shutterButton: FrameLayout
    private lateinit var shutterInner: View
    private lateinit var previewView: AutoFitTextureView
    private lateinit var modePhoto: TextView
    private lateinit var modeNight: TextView
    private lateinit var captureManager: RawBurstCaptureManager

    private var cameraId: String? = null
    private var rawSize: Size? = null
    private var previewSize: Size? = null
    private var sensorRotationDeg = 90

    private var cameraReady = false
    private var opening = false

    // Поворот телефона (0/90/180/270 по часовой) и текущий угол иконок интерфейса.
    private var deviceOrientation = 0
    private var uiRotation = 0f
    private var lastSavedUri: Uri? = null
    private var lastCaptureInfo = ""
    private var nightMode = false

    // Тяжёлая обработка (выравнивание, слияние, шумодав) — в отдельном потоке, не в потоке камеры и не в UI.
    private val processor = Executors.newSingleThreadExecutor()

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = ((orientation + 45) / 90 * 90) % 360
                if (snapped != deviceOrientation) {
                    deviceOrientation = snapped
                    rotateIcons(snapped)
                    updateDebug()
                }
            }
        }
    }

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(Manifest.permission.CAMERA)
        } else {
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

    private fun hasAllPermissions(): Boolean =
        requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private val requestPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            if (results[Manifest.permission.CAMERA] == true) {
                tryOpenCamera()
            } else {
                statusText.text = "Нет разрешения на камеру"
            }
        }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideSystemBars()
        setContentView(R.layout.activity_main)

        root = findViewById(R.id.root)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        statusText = findViewById(R.id.statusText)
        debugText = findViewById(R.id.debugText)
        infoButton = findViewById(R.id.infoButton)
        thumbView = findViewById(R.id.thumbView)
        shutterButton = findViewById(R.id.shutterButton)
        shutterInner = findViewById(R.id.shutterInner)
        previewView = findViewById(R.id.previewView)
        modePhoto = findViewById(R.id.modePhoto)
        modeNight = findViewById(R.id.modeNight)
        modePhoto.setOnClickListener { setNightMode(false) }
        modeNight.setOnClickListener { setNightMode(true) }
        setNightMode(false)
        formatButton = findViewById(R.id.formatButton)
        val stored = getPreferences(MODE_PRIVATE).getString("format", null)
        saveFormat = SaveFormat.values().firstOrNull { it.name == stored } ?: SaveFormat.RAW_JPG
        formatButton.text = saveFormat.label
        formatButton.setOnClickListener {
            val all = SaveFormat.values()
            saveFormat = all[(saveFormat.ordinal + 1) % all.size]
            formatButton.text = saveFormat.label
            getPreferences(MODE_PRIVATE).edit().putString("format", saveFormat.name).apply()
        }
        captureManager = RawBurstCaptureManager(this)
        setShutterEnabled(false)

        // Отступы под вырез/жестовую панель.
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val i = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topBar.layoutParams = topBar.layoutParams.apply { height = dp(56) + i.top }
            topBar.setPadding(0, i.top, 0, 0)
            bottomBar.setPadding(0, 0, 0, i.bottom)
            insets
        }

        // Размер и пропорции превью известны ещё до открытия камеры (разрешение
        // для CameraCharacteristics не нужно) — выставляем их сразу, чтобы
        // макет посчитался один раз и размер буфера потом не «слетал».
        prepareCameraConfig()

        previewView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                previewSize?.let { st.setDefaultBufferSize(it.width, it.height) }
                if (hasAllPermissions()) tryOpenCamera() else requestPermissions.launch(requiredPermissions())
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                // TextureView при смене размера сбрасывает буфер на размер View — возвращаем.
                previewSize?.let { st.setDefaultBufferSize(it.width, it.height) }
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        shutterButton.setOnClickListener {
            if (!cameraReady) return@setOnClickListener
            runCapture()
        }
        shutterButton.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN ->
                    shutterInner.animate().scaleX(0.82f).scaleY(0.82f).setDuration(80).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    shutterInner.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            false // клик обработает setOnClickListener
        }
        infoButton.setOnClickListener {
            debugText.visibility = if (debugText.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            updateDebug()
        }
        thumbView.setOnClickListener {
            lastSavedUri?.let { uri ->
                try {
                    startActivity(
                        Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, contentResolver.getType(uri) ?: "image/*")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    )
                } catch (e: ActivityNotFoundException) {
                    statusText.text = "Нет приложения для этого файла"
                }
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
        if (previewView.isAvailable && hasAllPermissions() && !cameraReady) {
            tryOpenCamera()
        }
    }

    override fun onPause() {
        super.onPause()
        orientationListener.disable()
        cameraReady = false
        opening = false
        setShutterEnabled(false)
        captureManager.close()
    }

    /** Выбирает камеру, размеры RAW/превью и выставляет пропорции видоискателя. */
    private fun prepareCameraConfig() {
        val id = captureManager.findRawCapableBackCameraId()
        if (id == null) {
            statusText.text = "Нет задней камеры с RAW"
            return
        }
        val raw = captureManager.getRawSize(id)
        if (raw == null) {
            statusText.text = "Не удалось узнать размер RAW у камеры $id"
            return
        }
        cameraId = id
        rawSize = raw
        sensorRotationDeg = captureManager.getSensorOrientation(id)

        // Короткая сторона превью-буфера >= ширины экрана: резкость без лишних мегапикселей.
        val size = captureManager.choosePreviewStreamSize(id, raw, resources.displayMetrics.widthPixels)
        previewSize = size

        // Буфер лежит «на боку» (например 1600x1200), а камера отдаёт его уже
        // повёрнутым под портрет → на экране пропорции 3:4, поэтому меняем стороны.
        if (sensorRotationDeg % 180 == 90) {
            previewView.setAspectRatio(size.height, size.width)
        } else {
            previewView.setAspectRatio(size.width, size.height)
        }
    }

    private fun tryOpenCamera() {
        if (opening || cameraReady) return
        val id = cameraId ?: return
        val size = previewSize ?: return
        val texture = previewView.surfaceTexture ?: return
        opening = true
        texture.setDefaultBufferSize(size.width, size.height)

        statusText.text = "Открываю камеру…"
        captureManager.open(
            cameraId = id,
            previewSurface = Surface(texture),
            onOpened = {
                runOnUiThread {
                    opening = false
                    cameraReady = true
                    setShutterEnabled(true)
                    statusText.text = "RAW • ${rawSize?.width}×${rawSize?.height}"
                    updateDebug()
                }
            },
            onError = { e ->
                runOnUiThread {
                    opening = false
                    statusText.text = "Ошибка камеры"
                    lastCaptureInfo = "Ошибка открытия камеры: ${e.message}"
                    updateDebug()
                }
            }
        )
    }

    private fun setShutterEnabled(enabled: Boolean) {
        shutterButton.isEnabled = enabled
        shutterButton.alpha = if (enabled) 1f else 0.4f
    }

    /** Крутит иконки («i») против поворота телефона, чтобы они оставались читаемыми. Миниатюра не крутится: она уже повёрнута как итоговое фото. */
    private fun rotateIcons(snapped: Int) {
        val target = -snapped.toFloat()
        var d = (target - uiRotation) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        uiRotation += d
        infoButton.animate().rotation(uiRotation).setDuration(200).start()
    }

    /** Угол для EXIF: (ориентация сенсора + поворот телефона) — формула из доков Camera2. */
    private fun jpegOrientation(): Int = (sensorRotationDeg + deviceOrientation + 360) % 360

    private fun updateDebug() {
        if (debugText.visibility != View.VISIBLE) return
        debugText.text = buildString {
            append("Камера: $cameraId\n")
            append("RAW: ${rawSize?.width}x${rawSize?.height}\n")
            append("Превью-буфер: ${previewSize?.width}x${previewSize?.height}\n")
            append("Видоискатель: ${previewView.width}x${previewView.height}\n")
            append("sensorOrientation=$sensorRotationDeg, телефон=$deviceOrientation°, EXIF=${jpegOrientation()}°")
            if (lastCaptureInfo.isNotEmpty()) append("\n\n$lastCaptureInfo")
        }
    }

    private fun exifOrientationFor(degrees: Int): Int = when (degrees) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun makeThumb(src: Bitmap, rotationDeg: Int): Bitmap? = try {
        val scale = 256f / max(src.width, src.height)
        val m = Matrix().apply {
            postScale(scale, scale)
            postRotate(rotationDeg.toFloat())
        }
        Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    } catch (e: Exception) {
        null
    }

    private fun setNightMode(night: Boolean) {
        nightMode = night
        val on = 0xFFFFD54F.toInt()
        val off = 0x99FFFFFF.toInt()
        modePhoto.setTextColor(if (night) off else on)
        modeNight.setTextColor(if (night) on else off)
    }

    /** Сколько кадров серии можно держать в памяти одновременно вместе с буферами слияния. */
    private fun maxFramesForMemory(): Int {
        val raw = rawSize ?: return 4
        val wh = raw.width.toLong() * raw.height
        val maxMem = Runtime.getRuntime().maxMemory()
        // слияние: ~8 байт на пиксель RAW на буферы + 2 байта на каждый кадр серии; проявка: ~13 байт на пиксель
        val budget = (maxMem * 0.7).toLong() - 8L * wh - 50L * 1024 * 1024
        return (budget / (2L * wh)).toInt().coerceIn(1, 12)
    }

    private fun runCapture() {
        val night = nightMode
        val jpegDeg = jpegOrientation() // фиксируем угол в момент нажатия
        val format = saveFormat
        // Только RAW: слияния нет, хватит 3 кадров, чтобы выбрать самый резкий.
        val maxFrames = if (format.jpg) maxFramesForMemory() else minOf(3, maxFramesForMemory())
        val plan = captureManager.planBurst(night, maxFrames, protectHighlights = format.jpg)
        // Для режима «только RAW» миниатюру берём из видоискателя.
        val previewThumb = if (format.jpg) null else previewView.getBitmap(192, 256)?.let {
            makeThumb(it, deviceOrientation)
        }
        statusText.text = if (night) "Ночь: держи телефон неподвижно…" else "Снимаю серию…"
        setShutterEnabled(false)
        captureManager.captureBurst(
            frameCount = plan.frames,
            exposureTimeNs = plan.exposureNs,
            iso = plan.iso,
            onResult = { frames -> processor.execute { processBurst(frames, plan, night, jpegDeg, format, previewThumb) } },
            onError = { e ->
                runOnUiThread {
                    statusText.text = "Ошибка съёмки"
                    lastCaptureInfo = "Ошибка: ${e.message}"
                    setShutterEnabled(true)
                    updateDebug()
                }
            }
        )
    }

    /** Слияние серии, проявка, сохранение JPEG и DNG. Выполняется в потоке [processor]. */
    private fun processBurst(
        frames: MutableList<RawFrame>,
        plan: RawBurstCaptureManager.BurstPlan,
        night: Boolean,
        jpegDeg: Int,
        format: SaveFormat,
        previewThumb: Bitmap?
    ) {
        runOnUiThread { statusText.text = "Обработка…" }
        val info = StringBuilder()
        info.append("Режим: ${if (night) "ночь" else "фото"}; ${plan.note}\n")
        var ref: RawFrame? = null
        var bitmap: Bitmap? = null
        val t0 = System.currentTimeMillis()
        try {
            val count = frames.size
            val firstFrame = frames.firstOrNull() // запасной вариант, если слияние не вместится в память
            if (!format.jpg) {
                // только RAW: проявка не нужна, берём самый резкий кадр
                ref = frames.getOrNull(RawMerger.sharpestIndex(frames))
                frames.clear()
            } else if (count >= 2) {
                val merged = try {
                    RawMerger.merge(frames, count)
                } catch (oom: OutOfMemoryError) {
                    null
                }
                if (merged != null) {
                    ref = merged.ref
                    info.append(merged.report).append('\n')
                    info.append("Слияние: %.1f с\n".format((System.currentTimeMillis() - t0) / 1000.0))
                    bitmap = SimpleDebayer.develop(
                        merged.image, merged.ref,
                        SimpleDebayer.Options(night = night, minGain = plan.minGain)
                    )
                }
            }
            if (format.jpg && bitmap == null) {
                // одиночный кадр (или слияние не вместилось в память)
                val one = ref ?: firstFrame
                if (one != null) {
                    ref = one
                    frames.clear()
                    bitmap = SimpleDebayer.toPreviewBitmap(one)
                    info.append("Слияния нет — обработан один кадр\n")
                }
            }
        } catch (oom: OutOfMemoryError) {
            info.append("Не хватило памяти для обработки\n")
        } catch (e: Exception) {
            info.append("Ошибка обработки: ${e.message}\n")
        }

        var jpegUri: Uri? = null
        var dngUri: Uri? = null
        var thumb: Bitmap? = null
        val r = ref
        val bmp = bitmap
        if (r != null) {
            val baseName = "camaiapi_${System.currentTimeMillis()}"
            val exif = exifOrientationFor(jpegDeg)
            if (format.jpg && bmp != null) {
                try {
                    jpegUri = GallerySaver.saveJpeg(this, bmp, baseName, exif)
                    thumb = makeThumb(bmp, jpegDeg)
                } catch (e: Exception) {
                    info.append("Ошибка JPEG: ${e.message}\n")
                }
                info.append(if (jpegUri != null) "JPEG сохранён в галерею\n" else "Не удалось сохранить JPEG\n")
                info.append(SimpleDebayer.lastReport).append('\n')
            }
            if (format.raw) {
                // DNG опорного кадра — отдельно, чтобы его сбой не ломал JPEG.
                dngUri = try { GallerySaver.saveDng(this, r, baseName, exif) } catch (e: Exception) { null }
                info.append(if (dngUri != null) "DNG (опорный кадр) сохранён\n" else "DNG не сохранён\n")
                if (thumb == null && dngUri != null) thumb = previewThumb
            }
        }
        info.append("Время обработки: %.1f с, потоков: %d".format(
            (System.currentTimeMillis() - t0) / 1000.0, Parallel.threads))

        val savedUri = jpegUri ?: dngUri
        val complete = (!format.jpg || jpegUri != null) && (!format.raw || dngUri != null)
        runOnUiThread {
            lastCaptureInfo = info.toString()
            statusText.text = when {
                complete -> "Сохранено ✓ ${format.label}"
                savedUri != null -> "Сохранено частично (см. i)"
                else -> "Ошибка обработки"
            }
            if (savedUri != null) lastSavedUri = savedUri
            if (thumb != null) thumbView.setImageBitmap(thumb)
            setShutterEnabled(true)
            updateDebug()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        processor.shutdown()
        captureManager.close()
    }
}
