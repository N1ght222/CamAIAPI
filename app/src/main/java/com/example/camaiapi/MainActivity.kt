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
import com.example.camaiapi.process.ToneMatch
import androidx.activity.OnBackPressedCallback
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import java.io.File
import com.example.camaiapi.ui.ProgressThumbView
import com.example.camaiapi.ui.ZoomControlView
import com.example.camaiapi.video.VideoController
import com.example.camaiapi.ui.MoonFinderView
import com.example.camaiapi.ui.RecordDot
import com.example.camaiapi.ui.pressable
import android.app.ActivityManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.widget.ImageView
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

    private enum class Mode(val label: String) { PHOTO("фото"), NIGHT("ночь"), MACRO("макро"), MOON("луна"), VIDEO("видео") }

    /** Настройки снимка, зафиксированные в момент нажатия на затвор. */
    private class Shot(
        val mode: Mode, val jpegDeg: Int, val format: SaveFormat,
        val zoom: Float, val ai: Engine, val lut: String, val thumb: Bitmap?,
        val quality: Quality, val processor: String
    )

    private var saveFormat = SaveFormat.RAW_JPG
    private lateinit var formatButton: TextView
    private lateinit var aiButton: TextView
    private lateinit var zoomControl: ZoomControlView
    private enum class Engine { X4, ADCSR, OFF }

    private var engine = Engine.X4
    private var processorChoice = "NPU"
    private var frameCount = 0 // 0 — авто
    private var moonArrows = true
    private var aiStrength = 70
    private var aiPasses = 1
    private var retryNpu = false
    private var zoomBeforeMoon = 1f
    private var phoneProcessing = true // до 5× кадр обрабатывает камера телефона
    private var autoNight = true
    private lateinit var nightBadge: TextView

    /** Значок «авто-ночь» на видоискателе, как в штатной камере. */
    private val nightWatch = object : Runnable {
        override fun run() {
            val on = autoNight && mode == Mode.PHOTO && zoom < 5f && cameraReady && captureManager.isDark()
            nightBadge.visibility = if (on) View.VISIBLE else View.GONE
            nightBadge.postDelayed(this, 500)
        }
    }
    private lateinit var moonExit: TextView
    private lateinit var video: VideoController
    private lateinit var moonFinder: MoonFinderView
    private lateinit var recordDot: RecordDot
    private lateinit var modeVideo: TextView
    private var cover: ImageView? = null
    private val hideCoverTimeout = Runnable { hideCover() }
    private val audioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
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
                val name = Luts.importCube(this, uri, lutDir)
                if (mode == Mode.VIDEO) video.selectLut(name) else selectLut(name)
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
            thumbView.removeCallbacks(aiWatchdog)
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
            android.widget.Toast.makeText(this@MainActivity, text, android.widget.Toast.LENGTH_LONG).show()
            if (mode != Mode.VIDEO) {
                statusText.text = if (text.startsWith("ИИ не справился")) "ИИ не вышел (см. i)" else "Готово ✓"
            }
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
    private var mainCameraId: String? = null
    private var wide: Pair<String, Float>? = null // id ширика и его зум
    private var wideChecked = false
    private var onWide = false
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
        modeVideo = findViewById(R.id.modeVideo)
        modeVideo.setOnClickListener { setMode(Mode.VIDEO) }
        val preferences = getPreferences(MODE_PRIVATE)
        engine = Engine.values().firstOrNull { it.name == preferences.getString("model", null) } ?: Engine.X4
        processorChoice = preferences.getString("proc", null) ?: "NPU"
        frameCount = preferences.getInt("frames", 0)
        moonArrows = preferences.getBoolean("moonArrows", true)
        aiStrength = preferences.getInt("strength", 70)
        aiPasses = preferences.getInt("passes", 1)
        phoneProcessing = preferences.getBoolean("phoneProcessing", true)
        autoNight = preferences.getBoolean("autoNight", true)
        quality = Quality.values().firstOrNull { it.name == preferences.getString("quality", null) } ?: Quality.HIGH
        showAiState()
        aiButton.setOnClickListener {
            if (mode == Mode.VIDEO) {
                video.light = !video.light
                showAiState()
            } else {
                pickEngine()
            }
        }
        ring = ShutterRing(this)
        shutterButton.addView(ring, FrameLayout.LayoutParams(-1, -1))
        formatButton = findViewById(R.id.formatButton)
        saveFormat = SaveFormat.values().firstOrNull { it.name == preferences.getString("format", null) } ?: SaveFormat.RAW_JPG
        formatButton.text = saveFormat.label
        formatButton.setOnClickListener {
            if (mode == Mode.VIDEO) video.showSettings { formatButton.text = video.label() } else pickFormat()
        }
        lutButton = findViewById(R.id.lutButton)
        selectLut(preferences.getString("lut", null) ?: "Без LUT")
        lutButton.setOnClickListener { if (mode == Mode.VIDEO) video.toggleLuts() else pickLut() }
        ContextCompat.registerReceiver(
            this, aiReceiver, IntentFilter(AiService.ACTION), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        captureManager = RawBurstCaptureManager(this)
        setupZoom()
        setupVideo()
        setMode(Mode.PHOTO)
        listOf(aiButton, formatButton, lutButton, modePhoto, modeNight, modeMacro, modeMoon, modeVideo, infoButton, thumbView)
            .forEach { it.pressable() }
        Updater.check(this, false)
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
            if (mode == Mode.VIDEO) {
                video.toggleRecord()
                return@setOnClickListener
            }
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
        zoomControl.onZoom = {
            if (mode == Mode.VIDEO) {
                zoomControl.zoom = video.setZoom(it)
            } else {
                applyZoom(it)
            }
        }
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

    @SuppressLint("ClickableViewAccessibility")
    private fun setupVideo() {
        val container = previewView.parent as FrameLayout
        video = VideoController(
            this, container,
            orientation = { deviceOrientation },
            onReady = { hideCover(); if (mode == Mode.VIDEO) setShutterEnabled(true) },
            onStatus = { if (mode == Mode.VIDEO) statusText.text = it },
            onRecording = { recording ->
                recordDot.setRecording(recording)
                modePhoto.isEnabled = !recording
                listOf(modePhoto, modeNight, modeMacro, modeMoon, modeVideo).forEach {
                    it.isEnabled = !recording
                    it.animate().alpha(if (recording) 0.2f else 1f).setDuration(200).start()
                }
            },
            onImportLut = { lutImport.launch(arrayOf("*/*")) }
        )
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomControl.zoom = video.setZoom(video.zoom * detector.scaleFactor)
                return true
            }
        })
        video.view.setOnTouchListener { _, e -> pinch.onTouchEvent(e); true }
        moonFinder = MoonFinderView(this)
        moonFinder.visibility = View.GONE
        container.addView(moonFinder, FrameLayout.LayoutParams(-1, -1))
        moonExit = TextView(this).apply {
            text = "✕ Выйти из «Луны»"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = android.view.Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setBackgroundResource(R.drawable.bg_chip)
            visibility = View.GONE
            setOnClickListener { setMode(Mode.PHOTO) }
        }
        container.addView(moonExit, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.START).apply {
            setMargins(dp(10), dp(10), 0, 0)
        })
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    video.isRecording -> video.toggleRecord()
                    mode != Mode.PHOTO -> setMode(Mode.PHOTO)
                    else -> finish()
                }
            }
        })
        nightBadge = TextView(this).apply {
            text = "☾ Авто-ночь"
            setTextColor(0xFFFFD60A.toInt())
            textSize = 13f
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setBackgroundResource(R.drawable.bg_chip)
            visibility = View.GONE
        }
        container.addView(nightBadge, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(10)
        })
        recordDot = RecordDot(this)
        recordDot.alpha = 0f
        shutterButton.addView(recordDot, FrameLayout.LayoutParams(-1, -1))
    }

    /** Размытый кадр поверх видоискателя, пока камера перестраивается: плавный переход вместо рывка. */
    private fun showCover(snapshot: Bitmap?) {
        val container = previewView.parent as FrameLayout
        val view = cover ?: ImageView(this).also {
            it.scaleType = ImageView.ScaleType.FIT_XY
            container.addView(it, 2, FrameLayout.LayoutParams(-1, -1))
            cover = it
        }
        view.animate().cancel()
        view.setBackgroundColor(Color.BLACK)
        view.setImageBitmap(snapshot)
        view.imageAlpha = 170
        view.visibility = View.VISIBLE
        view.alpha = 0f
        view.animate().alpha(1f).setDuration(160).start()
        view.removeCallbacks(hideCoverTimeout)
        view.postDelayed(hideCoverTimeout, 2500)
    }

    private fun hideCover() {
        val view = cover ?: return
        view.removeCallbacks(hideCoverTimeout)
        view.animate().alpha(0f).setDuration(380).withEndAction { view.visibility = View.GONE }.start()
    }

    private fun enterVideo() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            audioPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
        if (lutStrip != null) pickLut()
        showCover(previewView.getBitmap(36, 48))
        setShutterEnabled(false)
        cameraReady = false
        opening = false
        captureManager.close()
        previewView.visibility = View.INVISIBLE
        focusRing?.alpha = 0f
        shutterInner.animate().alpha(0f).setDuration(200).start()
        recordDot.animate().alpha(1f).setDuration(200).start()
        video.open()
        zoomControl.ultraWide = null
        zoomControl.zoom = video.zoom
        statusText.text = "Видео"
        formatButton.text = video.label()
        showAiState()
    }

    private fun exitVideo() {
        showCover(null)
        video.close()
        previewView.visibility = View.VISIBLE
        shutterInner.animate().alpha(1f).setDuration(200).start()
        recordDot.animate().alpha(0f).setDuration(200).start()
        setShutterEnabled(false)
        formatButton.text = saveFormat.label
        zoomControl.ultraWide = wide?.second
        zoomControl.zoom = zoom
        showAiState()
        tryOpenCamera()
    }

    /** Стрелки к луне работают только в режиме «Луна». */
    private fun updateMoonFinder() {
        if (mode == Mode.MOON && moonArrows && cameraReady) {
            moonFinder.start(
                { previewView.getBitmap(270, 360) }, captureManager.focalFractions(), { lensZoom() }, { viewScale },
                // луна в центре — приближаем
                onCentered = { if (mode == Mode.MOON) applyZoom(10f) }
            )
        } else {
            moonFinder.stop()
        }
    }

    private fun tapFocus(x: Float, y: Float) {
        if (!cameraReady) return
        if (mode == Mode.MOON) {
            if (moonArrows) moonFinder.select(x / previewView.width, y / previewView.height)
            return
        }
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

    /** Зум внутри открытой камеры: на ширике 1× — это весь его кадр. */
    private fun lensZoom(): Float {
        val ratio = wide?.second ?: 1f
        return if (onWide) (zoom / ratio).coerceAtLeast(1f) else zoom.coerceAtLeast(1f)
    }

    private fun switchLens(toWide: Boolean) {
        val id = (if (toWide) wide?.first else mainCameraId) ?: return
        val raw = captureManager.getRawSize(id) ?: return
        onWide = toWide
        showCover(if (cameraReady) previewView.getBitmap(36, 48) else null)
        cameraReady = false
        opening = false
        setShutterEnabled(false)
        captureManager.close()
        configureCamera(id, raw)
        tryOpenCamera()
    }

    private fun applyZoom(value: Float) {
        if (value != zoom) captureManager.clearFocus()
        zoom = value.coerceIn(wide?.second ?: 1f, 100f)
        val wantWide = wide != null && zoom < 0.999f
        if (wantWide != onWide && cameraReady) {
            zoomControl.zoom = zoom
            switchLens(wantWide)
            return
        }
        // сколько может — кропает камера, остальное растягиваем на экране
        viewScale = lensZoom() / captureManager.setZoom(lensZoom())
        previewView.setTransform(Matrix().apply {
            setScale(viewScale, viewScale, previewView.width / 2f, previewView.height / 2f)
        })
        previewView.invalidate()
        zoomControl.zoom = zoom
        showAiState()
    }

    private fun showAiState() {
        val inVideo = mode == Mode.VIDEO
        val waiting = !inVideo && engine != Engine.OFF && zoom < 5f
        val active = if (inVideo) video.light else engine != Engine.OFF && !waiting
        aiButton.text = when {
            inVideo -> if (video.light) "Свет вкл" else "Свет выкл"
            engine == Engine.OFF -> "ИИ выкл"
            waiting -> "ИИ с 5×"
            else -> (if (engine == Engine.X4) "x4 " else "AdcSR ") + processorChoice
        }
        aiButton.setTextColor(if (active) 0xFFFFD54F.toInt() else 0x99FFFFFF.toInt())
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

    private fun selectEngine(value: Engine, processor: String) {
        if (processor == "NPU") retryNpu = true
        engine = value
        processorChoice = processor
        showAiState()
        getPreferences(MODE_PRIVATE).edit().putString("model", engine.name).putString("proc", processor).apply()
        if (engine != Engine.OFF && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun pickEngine() {
        val sheet = BottomSheet(this, "Обработка")
        fun BottomSheet.build() {
            fun refresh() {
                clear()
                build()
            }
            val preferences = getPreferences(MODE_PRIVATE)
            val processors = listOf("NPU", "CPU")

            section("Выбор модели:")
            segmented(listOf("x4plus", "AdcSR", "Без ИИ"), engine.ordinal) {
                selectEngine(Engine.values()[it], processorChoice)
                refresh()
            }
            note(
                when (engine) {
                    Engine.X4 -> "Real-ESRGAN x4plus: быстрая, чистит шум и подчёркивает детали"
                    Engine.ADCSR -> "Диффузия, дорисовывает фактуры. Долго; первый раз скачает 914 МБ"
                    Engine.OFF -> "Только склейка кадров и шумодав"
                }
            )
            section("Выбор устройства расчёта:")
            segmented(listOf("Hexagon NPU", "CPU"), processors.indexOf(processorChoice), engine != Engine.OFF) {
                selectEngine(engine, processors[it])
                refresh()
            }
            if (engine != Engine.OFF) {
                val strengths = listOf(25, 50, 70, 100)
                section("Сила ИИ:")
                segmented(strengths.map { "$it%" }, strengths.indexOf(aiStrength).coerceAtLeast(0)) {
                    aiStrength = strengths[it]
                    preferences.edit().putInt("strength", aiStrength).apply()
                    refresh()
                }
                section("Проходы AdcSR:")
                segmented(listOf("1", "2"), aiPasses - 1, engine == Engine.ADCSR) {
                    aiPasses = it + 1
                    preferences.edit().putInt("passes", aiPasses).apply()
                    refresh()
                }
                note("Меньше силы — ближе к оригиналу. Второй проход: больше фактуры, примерно в 5 раз дольше")
            }
            if (engine == Engine.ADCSR) note("Для NPU первый раз скачается ещё 1 ГБ (нужен запуск «AdcSR NPU» в GitHub)")
            note("ИИ включается только от 5×")
            section("Качество:")
            segmented(Quality.values().map { it.label }, quality.ordinal) {
                quality = Quality.values()[it]
                preferences.edit().putString("quality", quality.name).apply()
                refresh()
            }
            extra {
                val counts = listOf(0, 4, 8, 12)
                section("Кадров в серии:")
                segmented(listOf("Авто", "4", "8", "12"), counts.indexOf(frameCount).coerceAtLeast(0)) {
                    frameCount = counts[it]
                    preferences.edit().putInt("frames", frameCount).apply()
                    refresh()
                }
                note("Авто: 8, в темноте 12. Больше кадров — меньше шума")
                section("До 5× обрабатывает:")
                segmented(listOf("Камера телефона", "Наш алгоритм"), if (phoneProcessing) 0 else 1) {
                    phoneProcessing = it == 0
                    preferences.edit().putBoolean("phoneProcessing", phoneProcessing).apply()
                    refresh()
                }
                section("Авто-ночь:")
                segmented(listOf("Выкл", "Вкл"), if (autoNight) 1 else 0) {
                    autoNight = it == 1
                    preferences.edit().putBoolean("autoNight", autoNight).apply()
                    refresh()
                }
                section("Стрелки к луне:")
                segmented(listOf("Выкл", "Вкл"), if (moonArrows) 1 else 0) {
                    moonArrows = it == 1
                    preferences.edit().putBoolean("moonArrows", moonArrows).apply()
                    updateMoonFinder()
                    refresh()
                }
                card("Проверить обновления", "Скачает новую сборку прямо в приложении", false) {
                    dismiss()
                    Updater.check(this@MainActivity, true)
                }
            }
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
        publishPending()
        nightBadge.removeCallbacks(nightWatch)
        nightBadge.post(nightWatch)
        if (mode == Mode.VIDEO) video.open()
        if (previewView.isAvailable && hasAllPermissions() && !cameraReady) {
            tryOpenCamera()
        }
    }

    override fun onPause() {
        super.onPause()
        orientationListener.disable()
        video.close()
        moonFinder.stop()
        nightBadge.removeCallbacks(nightWatch)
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
        mainCameraId = id
        configureCamera(id, raw)
    }

    private fun configureCamera(id: String, raw: Size) {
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
        if (mode == Mode.VIDEO || opening || cameraReady) return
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
                    if (!wideChecked) {
                        wideChecked = true
                        wide = mainCameraId?.let { captureManager.findUltraWide(it) }
                        zoomControl.ultraWide = wide?.second
                    }
                    applyZoom(zoom)
                    if (!cameraReady) return@runOnUiThread // applyZoom переключает на другую камеру
                    hideCover()
                    updateMoonFinder()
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
                    if (onWide) {
                        // прошивка не пускает в скрытый ширик: убираем кнопку и возвращаемся
                        wide = null
                        zoomControl.ultraWide = null
                        zoom = 1f
                        switchLens(false)
                        statusText.text = "Широкий угол недоступен"
                    }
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
            append(cameraModes)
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
        val previous = mode
        if (video.isRecording) return
        mode = value
        // выбранный режим плавно увеличивается
        listOf(modePhoto, modeNight, modeMacro, modeMoon, modeVideo).forEachIndexed { i, item ->
            val selected = listOf(Mode.PHOTO, Mode.NIGHT, Mode.MACRO, Mode.MOON, Mode.VIDEO)[i] == value
            item.animate().scaleX(if (selected) 1.12f else 1f).scaleY(if (selected) 1.12f else 1f).setDuration(220).start()
        }
        val on = 0xFFFFD54F.toInt()
        val off = 0x99FFFFFF.toInt()
        modePhoto.setTextColor(if (value == Mode.PHOTO) on else off)
        modeNight.setTextColor(if (value == Mode.NIGHT) on else off)
        modeMoon.setTextColor(if (value == Mode.MOON) on else off)
        modeMacro.setTextColor(if (value == Mode.MACRO) on else off)
        modeVideo.setTextColor(if (value == Mode.VIDEO) on else off)
        if (value == Mode.VIDEO) {
            moonFinder.stop()
            moonExit.visibility = View.GONE
            if (previous == Mode.MOON) zoom = zoomBeforeMoon
            if (previous != Mode.VIDEO) enterVideo()
            return
        }
        captureManager.clearFocus()
        captureManager.setMoonPreview(value == Mode.MOON)
        if (previous == Mode.VIDEO) exitVideo()
        moonExit.visibility = if (value == Mode.MOON) View.VISIBLE else View.GONE
        if (value == Mode.MOON && previous != Mode.MOON) {
            zoomBeforeMoon = zoom
            // со стрелками ищем на 1×, без них сразу приближаем
            val start = if (moonArrows) 1f else 10f
            if (cameraReady) applyZoom(start) else zoom = start
        }
        if (value != Mode.MOON && previous == Mode.MOON) {
            if (cameraReady) applyZoom(zoomBeforeMoon) else zoom = zoomBeforeMoon
        }
        updateMoonFinder()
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
        val night = autoNight && mode == Mode.PHOTO && zoom < 5f && captureManager.isDark()
        val actual = if (night) Mode.NIGHT else mode
        val phone = phoneProcessing && zoom < 5f && saveFormat.jpg &&
            (actual == Mode.PHOTO || actual == Mode.MACRO) && captureManager.canCaptureProcessed()
        val shot = Shot(
            actual, jpegOrientation(), saveFormat, lensZoom(), if (zoom < 5f) Engine.OFF else engine,
            lutName, snapshot(), quality, processorChoice
        )
        setShutterEnabled(false)
        postedProgress = 0f
        thumbView.start(shot.thumb)
        progress(0.03f)
        when {
            shot.mode == Mode.MOON -> captureMoon(shot)
            phone -> capturePhone(shot)
            else -> captureSeries(shot)
        }
    }

    /** До 5×: всю обработку делает процессор камеры телефона; DNG снимаем отдельным кадром следом. */
    private fun capturePhone(shot: Shot) {
        statusText.text = "Снимаю…"
        startRing(700L)
        captureManager.captureProcessed(
            shot.jpegDeg,
            onResult = { bytes ->
                if (shot.format.raw) {
                    captureManager.captureBurst(
                        frameCount = 1,
                        onResult = { frames -> processor.execute { savePhone(bytes, frames.firstOrNull(), shot) } },
                        onError = { _ -> processor.execute { savePhone(bytes, null, shot) } }
                    )
                } else {
                    processor.execute { savePhone(bytes, null, shot) }
                }
            },
            onError = { e -> captureFailed(e.message) }
        )
    }

    private fun savePhone(bytes: ByteArray, raw: RawFrame?, shot: Shot) {
        stopRing()
        progress(0.4f)
        val name = "camaiapi_${System.currentTimeMillis()}"
        var uri: Uri? = null
        var thumb: Bitmap? = null
        val info = StringBuilder("Обработка телефона, зум %.1f×\n".format(shot.zoom))
        try {
            val orientation = android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
                .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)
            val degrees = when (orientation) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
            val lut = Luts.load(lutDir, shot.lut)
            uri = if (lut == null) {
                GallerySaver.saveJpegBytes(this, bytes, name)
            } else {
                val picture = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                GallerySaver.saveJpeg(this, Luts.apply(picture, lut), name, if (orientation == 0) 1 else orientation)
            }
            val small = BitmapFactory.Options().apply { inSampleSize = 8 }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, small)?.let { thumb = makeThumb(it, degrees) }
            info.append(if (uri != null) "JPEG сохранён\n" else "Не удалось сохранить JPEG\n")
            if (raw != null) {
                val dng = GallerySaver.saveDng(this, raw, name, shot.jpegDeg, shot.zoom)
                info.append(if (dng != null) "DNG сохранён\n" else "DNG не сохранён\n")
            }
        } catch (e: Throwable) {
            info.append("Ошибка: ${e.message}\n")
        }
        runOnUiThread {
            capturing = false
            lastCaptureInfo = info.toString()
            if (uri != null) lastSavedUri = uri
            thumbView.finish(thumb)
            statusText.text = if (uri != null) "Сохранено ✓" else "Ошибка сохранения"
            setShutterEnabled(true)
            updateDebug()
        }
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
        val plan = captureManager.planBurst(night, maxFrames, protectHighlights = shot.format.jpg, wanted = frameCount)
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
        bitmap = bitmap?.let { developed ->
            var native = developed
            try {
                val seen = shot.thumb
                if (seen != null && (shot.mode == Mode.PHOTO || shot.mode == Mode.MACRO)) {
                    native = ToneMatch.apply(developed, seen)
                }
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
        var fallback: File? = null // обычный снимок, который ждёт результата ИИ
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
                    if (aiInput != null) {
                        // в галерею пойдёт только итог ИИ; обычный снимок держим про запас
                        val folder = File(filesDir, "pending").apply { mkdirs() }
                        val file = File(folder, "${baseName}_$exif.jpg")
                        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                        fallback = file
                    } else {
                        jpegUri = GallerySaver.saveJpeg(this, bmp, baseName, exif)
                    }
                    thumb = makeThumb(bmp, jpegDeg)
                } catch (e: Exception) {
                    info.append("Ошибка JPEG: ${e.message}\n")
                }
                info.append(
                    when {
                        fallback != null -> "Ждём ИИ: в галерею попадёт итоговый снимок\n"
                        jpegUri != null -> "JPEG сохранён в галерею\n"
                        else -> "Не удалось сохранить JPEG\n"
                    }
                )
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
        val complete = (!format.jpg || jpegUri != null || fallback != null) && (!format.raw || dngUri != null)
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
            val spare = fallback
            if (input != null && name != null && spare != null) {
                thumbView.start(thumb)
                statusText.text = "ИИ запускается…"
                try {
                    AiService.start(
                        this, input, spare, name, aiExif, shot.ai.name, shot.processor, shot.lut,
                        if (shotZoom > 1.001f) 2048 else 0, shot.quality.name, aiStrength, aiPasses, retryNpu
                    )
                    retryNpu = false
                    aiStartedAt = System.currentTimeMillis()
                    thumbView.removeCallbacks(aiWatchdog)
                    thumbView.postDelayed(aiWatchdog, 15_000)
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

    private var aiStartedAt = 0L
    private val cameraModes by lazy { captureManager.describeCameras() }

    /** Если процесс ИИ убит системой, ответа не будет: замечаем это сами и отдаём обычный снимок. */
    private val aiWatchdog = object : Runnable {
        override fun run() {
            val manager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val alive = manager.runningAppProcesses?.any { it.processName.endsWith(":ai") } == true
            if (!alive && System.currentTimeMillis() - aiStartedAt > 15_000 && !capturing) {
                thumbView.finish(null)
                statusText.text = "ИИ остановлен системой — сохранён обычный снимок"
                lastCaptureInfo += "\nПроцесс ИИ завершился без результата (не хватило памяти или сбой)"
                publishPending(true)
                updateDebug()
                return
            }
            thumbView.postDelayed(this, 5000)
        }
    }

    /** Снимки, которые ИИ так и не обработал (процесс убит), отдаём в галерею как есть. */
    private fun publishPending(force: Boolean = false) {
        if (capturing) return
        val manager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        if (manager.runningAppProcesses?.any { it.processName.endsWith(":ai") } == true) return
        processor.execute {
            File(filesDir, "pending").listFiles()?.forEach { file ->
                if (!force && System.currentTimeMillis() - file.lastModified() < 60_000) return@forEach
                try {
                    val picture = BitmapFactory.decodeFile(file.path) ?: return@forEach
                    val base = file.nameWithoutExtension
                    val exif = base.substringAfterLast('_').toIntOrNull() ?: 1
                    if (GallerySaver.saveJpeg(this, picture, base.substringBeforeLast('_'), exif) != null) file.delete()
                } catch (e: Exception) {
                    android.util.Log.w("MainActivity", "не удалось восстановить снимок: $e")
                }
            }
        }
    }

    override fun onDestroy() {
        unregisterReceiver(aiReceiver)
        super.onDestroy()
        processor.shutdown()
        captureManager.close()
    }
}
