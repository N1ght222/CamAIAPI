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
import android.view.ScaleGestureDetector
import android.view.GestureDetector
import android.view.ViewGroup
import android.graphics.drawable.GradientDrawable
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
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
import com.example.camaiapi.process.Moon
import com.example.camaiapi.video.Luts
import com.example.camaiapi.ui.BottomSheet
import com.example.camaiapi.ui.LutStrip
import com.example.camaiapi.ui.LutPreview
import com.example.camaiapi.ui.ShutterRing
import com.example.camaiapi.process.Quality
import com.example.camaiapi.process.Sharpen
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import java.io.File
import com.example.camaiapi.ui.ProgressThumbView
import com.example.camaiapi.ui.ZoomControlView
import com.example.camaiapi.video.VideoActivity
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

    private enum class Mode(val label: String) { PHOTO("фото"), NIGHT("ночь"), MACRO("макро"), MOON("луна") }

    /** Настройки снимка, зафиксированные в момент нажатия на затвор. */
    private class Shot(
        val mode: Mode, val jpegDeg: Int, val format: SaveFormat,
        val zoom: Float, val ai: Engine, val lut: String, val thumb: Bitmap?,
        val quality: Quality
    )

    private var saveFormat = SaveFormat.RAW_JPG
    private lateinit var formatButton: TextView
    private lateinit var aiButton: TextView
    private lateinit var zoomControl: ZoomControlView
    private enum class Engine(val chip: String, val title: String) {
        NPU("ИИ NPU", "Real-ESRGAN x4plus · Hexagon"),
        GPU("ИИ GPU", "Real-ESRGAN x4plus · GPU"),
        CPU("ИИ CPU", "Real-ESRGAN x4plus · CPU"),
        ADCSR("AdcSR", "AdcSR, диффузия · CPU, долго (скачает 914 МБ)"),
        OFF("ИИ выкл", "Без ИИ")
    }

    private var engine = Engine.NPU
    private var quality = Quality.HIGH
    private lateinit var ring: ShutterRing
    private var lutName = "Без LUT"
    private lateinit var lutButton: TextView
    private var lutStrip: LutStrip? = null
    private var capturing = false
    private val lutDir by lazy { File(filesDir, "luts") }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val lutImport = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                selectLut(Luts.importCube(this, uri, lutDir))
            } catch (e: Exception) {
                statusText.text = "LUT не подошёл: ${e.message}"
            }
        }
    }

    /** Ход и результат ИИ из процесса :ai. */
    private val aiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (capturing) return
            val text = intent.getStringExtra("text") ?: ""
            if (!intent.getBooleanExtra("done", false)) {
                thumbView.progressTo(intent.getFloatExtra("progress", 0f))
                statusText.text = text
                return
            }
            val uri = intent.getStringExtra("uri")?.let { Uri.parse(it) }
            var thumb: Bitmap? = null
            if (uri != null) {
                lastSavedUri = uri
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    thumb = try { contentResolver.loadThumbnail(uri, Size(256, 256), null) } catch (e: Exception) { null }
                }
            }
            thumbView.finish(thumb)
            lastCaptureInfo += "\n$text"
            statusText.text = if (uri != null) "ИИ готово ✓" else "ИИ не удался (см. i)"
            updateDebug()
        }
    }
    private lateinit var modeMacro: TextView
    private var focusRing: View? = null
    private var zoom = 1f
    private var viewScale = 1f
    private var mode = Mode.PHOTO
    @Volatile private var postedProgress = 0f

    private lateinit var root: View
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var statusText: TextView
    private lateinit var debugText: TextView
    private lateinit var infoButton: TextView
    private lateinit var thumbView: ProgressThumbView
    private lateinit var shutterButton: FrameLayout
    private lateinit var shutterInner: View
    private lateinit var previewView: AutoFitTextureView
    private lateinit var modePhoto: TextView
    private lateinit var modeNight: TextView
    private lateinit var modeMoon: TextView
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
        modeMoon = findViewById(R.id.modeMoon)
        modePhoto.setOnClickListener { setMode(Mode.PHOTO) }
        modeNight.setOnClickListener { setMode(Mode.NIGHT) }
        modeMoon.setOnClickListener { setMode(Mode.MOON) }
        aiButton = findViewById(R.id.aiButton)
        modeMacro = findViewById(R.id.modeMacro)
        modeMacro.setOnClickListener { setMode(Mode.MACRO) }
        findViewById<TextView>(R.id.modeVideo).setOnClickListener {
            startActivity(Intent(this, VideoActivity::class.java))
        }
        val preferences = getPreferences(MODE_PRIVATE)
        engine = Engine.values().firstOrNull { it.name == preferences.getString("engine", null) } ?: Engine.NPU
        quality = Quality.values().firstOrNull { it.name == preferences.getString("quality", null) } ?: Quality.HIGH
        showAiState()
        aiButton.setOnClickListener { pickEngine() }
        ring = ShutterRing(this)
        shutterButton.addView(ring, FrameLayout.LayoutParams(-1, -1))
        formatButton = findViewById(R.id.formatButton)
        saveFormat = SaveFormat.values().firstOrNull { it.name == preferences.getString("format", null) } ?: SaveFormat.RAW_JPG
        formatButton.text = saveFormat.label
        formatButton.setOnClickListener { pickFormat() }
        lutButton = findViewById(R.id.lutButton)
        selectLut(preferences.getString("lut", null) ?: "Без LUT")
        lutButton.setOnClickListener { pickLut() }
        ContextCompat.registerReceiver(
            this, aiReceiver, IntentFilter(AiService.ACTION), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        captureManager = RawBurstCaptureManager(this)
        setupZoom()
        setMode(Mode.PHOTO)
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

    @SuppressLint("ClickableViewAccessibility")
    private fun setupZoom() {
        zoomControl = findViewById(R.id.zoomControl)
        zoomControl.onZoom = { applyZoom(it) }
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                applyZoom(zoom * detector.scaleFactor)
                return true
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                tapFocus(e.x, e.y)
                return true
            }
        })
        previewView.setOnTouchListener { _, e ->
            pinch.onTouchEvent(e)
            if (!pinch.isInProgress) taps.onTouchEvent(e)
            true
        }
    }

    private fun tapFocus(x: Float, y: Float) {
        if (!cameraReady || mode == Mode.MOON) return
        val nx = 0.5f + (x / previewView.width - 0.5f) / viewScale
        val ny = 0.5f + (y / previewView.height - 0.5f) / viewScale
        captureManager.focusAt(nx, ny, mode == Mode.MACRO)
        showFocusRing(x, y)
    }

    private fun showFocusRing(x: Float, y: Float) {
        val parent = previewView.parent as ViewGroup
        val size = dp(64)
        val ring = focusRing ?: View(this).also {
            it.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(2), 0xFFFFD60A.toInt())
            }
            parent.addView(it, FrameLayout.LayoutParams(size, size))
            focusRing = it
        }
        ring.animate().cancel()
        ring.x = previewView.left + x - size / 2
        ring.y = previewView.top + y - size / 2
        ring.alpha = 1f
        ring.scaleX = 1.4f
        ring.scaleY = 1.4f
        ring.animate().scaleX(1f).scaleY(1f).setDuration(200).withEndAction {
            ring.animate().alpha(0f).setStartDelay(1200).setDuration(300).start()
        }.setStartDelay(0).start()
    }

    private fun applyZoom(value: Float) {
        if (value != zoom) captureManager.clearFocus()
        zoom = value.coerceIn(1f, 100f)
        // сколько может — кропает камера, остальное растягиваем на экране
        viewScale = zoom / captureManager.setZoom(zoom)
        previewView.setTransform(Matrix().apply {
            setScale(viewScale, viewScale, previewView.width / 2f, previewView.height / 2f)
        })
        previewView.invalidate()
        zoomControl.zoom = zoom
    }

    private fun showAiState() {
        aiButton.text = engine.chip
        aiButton.setTextColor(if (engine == Engine.OFF) 0x99FFFFFF.toInt() else 0xFFFFD54F.toInt())
    }

    private fun pickFormat() {
        val sheet = BottomSheet(this, "Формат снимка")
        val descriptions = listOf(
            "Обработанный JPG и RAW (DNG) рядом",
            "Только DNG для редактора, без обработки и ИИ",
            "Только готовое фото"
        )
        sheet.show {
            SaveFormat.values().forEachIndexed { i, value ->
                card(value.label, descriptions[i], value == saveFormat) {
                    saveFormat = value
                    formatButton.text = value.label
                    getPreferences(MODE_PRIVATE).edit().putString("format", value.name).apply()
                    dismiss()
                }
            }
        }
    }

    private fun selectEngine(value: Engine) {
        engine = value
        showAiState()
        getPreferences(MODE_PRIVATE).edit().putString("engine", engine.name).apply()
        if (engine != Engine.OFF && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun pickEngine() {
        val sheet = BottomSheet(this, "Обработка")
        val processors = listOf(Engine.NPU, Engine.GPU, Engine.CPU)
        fun BottomSheet.build() {
            fun refresh() {
                clear()
                build()
            }
            val preferences = getPreferences(MODE_PRIVATE)
            val model = when (engine) { Engine.ADCSR -> 1; Engine.OFF -> 2; else -> 0 }
            val processor = if (engine in processors) processors.indexOf(engine)
            else preferences.getInt("processor", 0)

            section("Выбор модели:")
            segmented(listOf("x4plus", "AdcSR", "Без ИИ"), model) {
                selectEngine(when (it) { 0 -> processors[processor]; 1 -> Engine.ADCSR; else -> Engine.OFF })
                refresh()
            }
            note(
                when (model) {
                    0 -> "Real-ESRGAN x4plus: быстрая, чистит шум и подчёркивает детали"
                    1 -> "Диффузия, дорисовывает фактуры. Долго; первый раз скачает 914 МБ"
                    else -> "Только склейка кадров и шумодав"
                }
            )
            section("Выбор устройства расчёта:")
            segmented(listOf("Hexagon", "GPU", "CPU"), if (model == 1) 2 else processor, model == 0) {
                preferences.edit().putInt("processor", it).apply()
                selectEngine(processors[it])
                refresh()
            }
            if (model == 1) note("AdcSR пока считает только на CPU")
            section("Качество:")
            segmented(Quality.values().map { it.label }, quality.ordinal) {
                quality = Quality.values()[it]
                preferences.edit().putString("quality", quality.name).apply()
                refresh()
            }
            note("Выше качество — меньше шумодава и мыла, больше резкости и дольше расчёт")
        }
        sheet.show { build() }
    }

    private fun selectLut(name: String) {
        lutName = name
        lutButton.text = if (name == "Без LUT") "LUT" else name
        getPreferences(MODE_PRIVATE).edit().putString("lut", name).apply()
        LutPreview.apply(previewView, Luts.load(lutDir, name))
    }

    /** Открывает и закрывает ленту LUT с миниатюрами текущего кадра. */
    private fun pickLut() {
        val parent = previewView.parent as ViewGroup
        lutStrip?.let {
            parent.removeView(it)
            lutStrip = null
            zoomControl.visibility = View.VISIBLE
            return
        }
        val frame = previewView.getBitmap(90, 120) ?: return
        val strip = LutStrip(this)
        lutStrip = strip
        zoomControl.visibility = View.GONE
        parent.addView(strip, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.BOTTOM))
        strip.show(frame, lutDir, lutName, { selectLut(it) }, { lutImport.launch(arrayOf("*/*")) })
    }

    private fun progress(value: Float, note: String = "") {
        if (value - postedProgress < 0.01f) return
        postedProgress = value
        runOnUiThread {
            thumbView.progressTo(value)
            statusText.text = "${(value * 100).toInt()}% $note"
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
                    applyZoom(zoom)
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
            append("RAW полного разрешения: ${captureManager.fullResolutionRaw()}\n")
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

    private fun setMode(value: Mode) {
        mode = value
        val on = 0xFFFFD54F.toInt()
        val off = 0x99FFFFFF.toInt()
        modePhoto.setTextColor(if (value == Mode.PHOTO) on else off)
        modeNight.setTextColor(if (value == Mode.NIGHT) on else off)
        modeMoon.setTextColor(if (value == Mode.MOON) on else off)
        modeMacro.setTextColor(if (value == Mode.MACRO) on else off)
        captureManager.clearFocus()
        captureManager.setMoonPreview(value == Mode.MOON)
        if (value == Mode.MOON && zoom < 5f) applyZoom(10f)
        if (value == Mode.MACRO && cameraReady) {
            if (zoom < 2f) applyZoom(2f)
            captureManager.focusAt(0.5f, 0.5f, true)
        }
    }

    /** Сколько кадров серии можно держать в памяти одновременно вместе с буферами слияния. */
    private fun maxFramesForMemory(shotZoom: Float): Int {
        val raw = rawSize ?: return 4
        val wh = raw.width.toLong() * raw.height
        val maxMem = Runtime.getRuntime().maxMemory()
        // слияние: ~8 байт на пиксель RAW на буферы + 2 байта на каждый кадр серии; проявка: ~13 байт на пиксель
        // при зуме от 2× добавляются буферы сверхразрешения
        val extra = if (shotZoom >= 2f) (24f * wh / (shotZoom * shotZoom)).toLong() + 3L * wh else 0L
        val budget = (maxMem * 0.8).toLong() - 8L * wh - 40L * 1024 * 1024 - extra
        return (budget / (2L * wh)).toInt().coerceIn(1, 12)
    }

    /** Кадр видоискателя для миниатюры, пока идёт обработка. */
    private fun snapshot(): Bitmap? = previewView.getBitmap(192, 256)?.let { full ->
        val w = (full.width / viewScale).toInt().coerceIn(8, full.width)
        val h = (full.height / viewScale).toInt().coerceIn(8, full.height)
        makeThumb(Bitmap.createBitmap(full, (full.width - w) / 2, (full.height - h) / 2, w, h), deviceOrientation)
    }

    private fun runCapture() {
        capturing = true
        val shot = Shot(mode, jpegOrientation(), saveFormat, zoom, engine, lutName, snapshot(), quality)
        setShutterEnabled(false)
        postedProgress = 0f
        thumbView.start(shot.thumb)
        progress(0.03f)
        if (shot.mode == Mode.MOON) captureMoon(shot) else captureSeries(shot)
    }

    private fun captureFailed(message: String?) {
        stopRing()
        runOnUiThread {
            capturing = false
            thumbView.finish(null)
            statusText.text = "Ошибка съёмки"
            lastCaptureInfo = "Ошибка: $message"
            setShutterEnabled(true)
            updateDebug()
        }
    }

    private fun startRing(estimateMs: Long) {
        shutterButton.alpha = 1f
        ring.start(estimateMs)
        captureManager.onFrame = { done, total -> runOnUiThread { ring.frames(done, total) } }
    }

    private fun stopRing() {
        captureManager.onFrame = null
        runOnUiThread {
            ring.finish()
            if (!shutterButton.isEnabled) shutterButton.alpha = 0.4f
        }
    }

    private fun captureSeries(shot: Shot) {
        val night = shot.mode == Mode.NIGHT
        // Только RAW: слияния нет, хватит 3 кадров, чтобы выбрать самый резкий.
        val memoryFrames = maxFramesForMemory(shot.zoom)
        val maxFrames = if (shot.format.jpg) memoryFrames else minOf(3, memoryFrames)
        val plan = captureManager.planBurst(night, maxFrames, protectHighlights = shot.format.jpg)
        statusText.text = if (night) "Не двигайся…" else "Снимаю…"
        startRing(plan.frames * maxOf(plan.exposureNs / 1_000_000L, 33L) + 400L)
        captureManager.captureBurst(
            frameCount = plan.frames,
            exposureTimeNs = plan.exposureNs,
            iso = plan.iso,
            onResult = { frames ->
                stopRing()
                processor.execute { processBurst(frames, plan.note, plan.minGain, shot) }
            },
            onError = { e -> captureFailed(e.message) }
        )
    }

    /** Луна: сначала пробный кадр для замера яркости, потом серия. */
    private fun captureMoon(shot: Shot) {
        statusText.text = "Луна: замер…"
        startRing(2000L)
        val (exposure, iso) = captureManager.moonExposure()
        measureMoon(shot, exposure, iso, 0)
    }

    private fun measureMoon(shot: Shot, exposure: Long, iso: Int, attempt: Int) {
        captureManager.captureBurst(
            frameCount = 1,
            exposureTimeNs = exposure,
            iso = iso,
            infinityFocus = true,
            onResult = { test ->
                processor.execute {
                    try {
                        val peak = Moon.peak(test.first(), shot.zoom)
                        if (peak >= 0.98f && attempt < 3) {
                            // пересвет: замер бесполезен, сильно убавляем и меряем снова
                            measureMoon(shot, captureManager.clampExposure(exposure / 5), iso, attempt + 1)
                            return@execute
                        }
                        // пересвет — сильно убавляем, иначе целимся в 70% яркости
                        val scale = (0.7f / peak.coerceAtLeast(0.03f)).coerceIn(0.25f, 4f)
                        val corrected = captureManager.clampExposure((exposure * scale).toLong())
                        val count = if (shot.format.jpg) minOf(10, maxFramesForMemory(shot.zoom)) else 3
                        captureManager.captureBurst(
                            frameCount = count,
                            exposureTimeNs = corrected,
                            iso = iso,
                            infinityFocus = true,
                            onResult = { frames ->
                                val note = "%d × 1/%d с, ISO %d".format(count, 1_000_000_000L / corrected, iso)
                                stopRing()
                                processor.execute { processBurst(frames, note, 1f, shot) }
                            },
                            onError = { e -> captureFailed(e.message) }
                        )
                    } catch (e: Exception) {
                        captureFailed(e.message)
                    }
                }
            },
            onError = { e -> captureFailed(e.message) }
        )
    }

    /** Слияние серии, проявка, сохранение JPEG и DNG. Выполняется в потоке [processor]. */
    private fun processBurst(frames: MutableList<RawFrame>, note: String, minGain: Float, shot: Shot) {
        progress(0.15f)
        val format = shot.format
        val shotZoom = shot.zoom
        val jpegDeg = shot.jpegDeg
        val night = shot.mode == Mode.NIGHT
        val info = StringBuilder()
        info.append("Режим: ${shot.mode.label}; $note\n")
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
            } else if (shot.mode == Mode.MOON) {
                val moon = Moon.stack(frames, shotZoom) { progress(0.15f + 0.6f * it) }
                if (moon != null) {
                    bitmap = moon.image
                    ref = moon.ref
                    info.append(moon.report)
                    frames.clear()
                } else {
                    info.append("Луна не найдена — обычная обработка\n")
                }
            }
            if (format.jpg && bitmap == null && frames.isNotEmpty()) {
                val merged = try {
                    RawMerger.merge(frames, count, shotZoom) { progress(0.15f + 0.25f * it) }
                } catch (oom: OutOfMemoryError) {
                    null
                }
                if (merged != null) {
                    ref = merged.ref
                    info.append(merged.report).append('\n')
                    info.append("Слияние: %.1f с\n".format((System.currentTimeMillis() - t0) / 1000.0))
                    bitmap = SimpleDebayer.develop(
                        merged.image, merged.ref,
                        SimpleDebayer.Options(
                            night = night, minGain = minGain, crop = merged.crop,
                            denoiseStrength = if (shot.ai != Engine.OFF) shot.quality.denoiseAi else shot.quality.denoisePlain,
                            sharpen = shot.quality.sharpen,
                            progress = { progress(0.4f + 0.5f * it) }
                        )
                    )
                }
            }
            if (format.jpg && bitmap == null) {
                // одиночный кадр (или слияние не вместилось в память)
                val one = ref ?: firstFrame
                if (one != null) {
                    ref = one
                    frames.clear()
                    bitmap = SimpleDebayer.toPreviewBitmap(one)?.let { full ->
                        val w = (full.width / shotZoom).toInt().coerceAtLeast(16)
                        val h = (full.height / shotZoom).toInt().coerceAtLeast(12)
                        Bitmap.createBitmap(full, (full.width - w) / 2, (full.height - h) / 2, w, h)
                    }
                    info.append("Слияния нет — обработан один кадр\n")
                }
            }
        } catch (oom: OutOfMemoryError) {
            info.append("Не хватило памяти для обработки\n")
        } catch (e: Exception) {
            info.append("Ошибка обработки: ${e.message}\n")
        }

        if (shotZoom > 1.001f) info.append("Зум: %.1f×\n".format(shotZoom))
        // кадр для ИИ сохраняем в файл: дальше его подхватит отдельный процесс, когда память уже свободна
        var aiInput: File? = null
        bitmap = bitmap?.let { native ->
            try {
                if (shot.ai != Engine.OFF) {
                    val file = File(cacheDir, "ai_$t0.png")
                    file.outputStream().use { native.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    aiInput = file
                }
                var out = native
                val side = max(out.width, out.height)
                if (shotZoom > 1.001f && side < 2048) {
                    out = Sharpen.resize(out, out.width * 2048 / side, out.height * 2048 / side)
                }
                Luts.load(lutDir, shot.lut)?.let { out = Luts.apply(out, it) }
                out
            } catch (oom: OutOfMemoryError) {
                info.append("Не хватило памяти на LUT/увеличение\n")
                native
            }
        }
        progress(0.96f)

        var jpegUri: Uri? = null
        var dngUri: Uri? = null
        var thumb: Bitmap? = null
        var aiName: String? = null
        var aiExif = 1
        val r = ref
        val bmp = bitmap
        if (r != null) {
            val baseName = "camaiapi_${System.currentTimeMillis()}"
            val exif = exifOrientationFor(jpegDeg)
            aiName = baseName
            aiExif = exif
            if (format.jpg && bmp != null) {
                try {
                    jpegUri = GallerySaver.saveJpeg(this, bmp, baseName, exif)
                    thumb = makeThumb(bmp, jpegDeg)
                } catch (e: Exception) {
                    info.append("Ошибка JPEG: ${e.message}\n")
                }
                info.append(if (jpegUri != null) "JPEG сохранён в галерею\n" else "Не удалось сохранить JPEG\n")
                if (shot.mode != Mode.MOON) info.append(SimpleDebayer.lastReport).append('\n')
            }
            if (format.raw) {
                // DNG опорного кадра — отдельно, чтобы его сбой не ломал JPEG.
                dngUri = try { GallerySaver.saveDng(this, r, baseName, jpegDeg, shotZoom) } catch (e: Exception) { null }
                info.append(if (dngUri != null) "DNG (опорный кадр) сохранён\n" else "DNG не сохранён\n")
                if (thumb == null && dngUri != null) thumb = shot.thumb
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
            thumbView.finish(thumb)
            capturing = false
            val input = aiInput
            val name = aiName
            if (input != null && name != null && jpegUri != null) {
                // обычный снимок уже в галерее; ИИ-копия появится рядом
                thumbView.start(thumb)
                statusText.text = "ИИ запускается…"
                try {
                    AiService.start(this, input, name, aiExif, shot.ai.name, shot.lut, if (shotZoom > 1.001f) 2048 else 0, shot.quality.name)
                } catch (e: Exception) {
                    thumbView.finish(thumb)
                    lastCaptureInfo += "\nИИ не запустился: ${e.message}"
                }
            } else {
                input?.delete()
            }
            setShutterEnabled(true)
            updateDebug()
        }
    }

    override fun onDestroy() {
        unregisterReceiver(aiReceiver)
        super.onDestroy()
        processor.shutdown()
        captureManager.close()
    }
}
