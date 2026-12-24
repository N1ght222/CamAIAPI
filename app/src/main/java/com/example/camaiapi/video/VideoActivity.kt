package com.example.camaiapi.video

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodecList
import android.graphics.Bitmap
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.camaiapi.ui.BottomSheet
import com.example.camaiapi.ui.LutStrip
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Range
import android.view.Gravity
import android.view.OrientationEventListener
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File

/** Видео 1080p30 с подсветкой тёмных участков и LUT. */
class VideoActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var view: SurfaceView
    private lateinit var recordButton: View
    private lateinit var lightChip: TextView
    private lateinit var lutChip: TextView
    private lateinit var timeText: TextView
    private val main = Handler(Looper.getMainLooper())

    private var renderer: VideoRenderer? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var resumed = false
    private var surfaceReady = false

    private var recorder: MediaRecorder? = null
    private var file: ParcelFileDescriptor? = null
    private var videoUri: Uri? = null
    private var startedAt = 0L
    private var deviceOrientation = 0
    private lateinit var orientation: OrientationEventListener

    private var light = true
    private var lutName = "Без LUT"
    private var strip: LutStrip? = null
    private lateinit var root: FrameLayout

    // настройки записи
    private var shortSide = 1080
    private var fps = 30
    private var hevc = true
    private var quality = 1
    private var stabilization = 2 // 0 — выкл, 1 — системная, 2 — Super Steady
    private var steady: Stabilizer? = null
    private var denoise = true
    private var longExposure = false
    private val longSide get() = shortSide * 16 / 9

    private val lutDir by lazy { File(filesDir, "luts").apply { mkdirs() } }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun chip(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply { setColor(0x88333333.toInt()); cornerRadius = dp(18).toFloat() }
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        loadSettings()
        view = SurfaceView(this)
        view.holder.setFixedSize(1080, 1920)
        view.holder.addCallback(this)
        val screenWidth = resources.displayMetrics.widthPixels
        root.addView(view, FrameLayout.LayoutParams(screenWidth, screenWidth * 16 / 9, Gravity.CENTER))

        val chips = LinearLayout(this).apply { gravity = Gravity.CENTER }
        fun addChip(c: TextView) = chips.addView(c, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(4), 0, dp(4), 0) })
        addChip(chip("ФОТО") { finish() })
        lightChip = chip("Свет: вкл") {
            light = !light
            renderer?.light = light
            lightChip.text = if (light) "Свет: вкл" else "Свет: выкл"
        }
        addChip(lightChip)
        lutChip = chip(lutName) { pickLut() }
        addChip(lutChip)
        addChip(chip("⚙ Настройки") { showSettings() })
        root.addView(chips, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = dp(120) })

        recordButton = View(this).apply { setOnClickListener { if (recorder == null) startRecording() else stopRecording() } }
        showRecordState(false)
        root.addView(recordButton, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(32) })

        timeText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; setShadowLayer(4f, 0f, 0f, Color.BLACK) }
        root.addView(timeText, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(48) })
        setContentView(root)

        // кнопки поднимаем над системной панелью навигации
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            fun lift(v: View, base: Int) {
                v.layoutParams = (v.layoutParams as FrameLayout.LayoutParams).apply { bottomMargin = dp(base) + bars.bottom }
            }
            lift(chips, 120)
            lift(recordButton, 32)
            timeText.layoutParams = (timeText.layoutParams as FrameLayout.LayoutParams).apply { topMargin = dp(16) + bars.top }
            insets
        }

        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(value: Int) {
                if (value != ORIENTATION_UNKNOWN) deviceOrientation = ((value + 45) / 90 * 90) % 360
            }
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
    }

    private fun showRecordState(recording: Boolean) {
        recordButton.background = GradientDrawable().apply {
            setColor(0xFFFF3B30.toInt())
            cornerRadius = dp(if (recording) 14 else 36).toFloat()
            setStroke(dp(if (recording) 16 else 5), Color.WHITE)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        orientation.enable()
        start()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        orientation.disable()
        stop()
    }

    override fun surfaceCreated(holder: SurfaceHolder) { surfaceReady = true; start() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) { surfaceReady = false; stop() }

    private fun start() {
        if (!resumed || !surfaceReady || renderer != null) return
        steady = if (stabilization == 2) createStabilizer()?.also { it.start() } else null
        renderer = VideoRenderer(view.holder.surface, shortSide, longSide, steady) { target -> main.post { openCamera(target) } }.also {
            it.light = light
            it.denoise = denoise
            it.setLut(loadLut(lutName))
        }
    }

    private fun stop() {
        if (recorder != null) stopRecording()
        session?.close(); session = null
        camera?.close(); camera = null
        renderer?.release(); renderer = null
        steady?.release(); steady = null
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(target: Surface) {
        if (!resumed || renderer == null || camera != null) return
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return
        val ranges = manager.getCameraCharacteristics(id).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        // постоянные fps — чёткое движение; низкая нижняя граница — светлее, но со смазом
        val matching = ranges?.filter { it.upper == fps }
        val range: Range<Int>? = if (longExposure) matching?.minByOrNull { it.lower } else matching?.maxByOrNull { it.lower }
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!resumed || renderer == null) { device.close(); return }
                    camera = device
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(listOf(target), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (camera !== device) return
                            session = s
                            try {
                                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                request.addTarget(target)
                                if (range != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                                request.set(
                                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                    if (stabilization == 1) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                    else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                                )
                                s.setRepeatingRequest(request.build(), null, main)
                            } catch (e: Exception) {
                                toast("Ошибка камеры: ${e.message}")
                            }
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) = toast("Камера не настроилась")
                    }, main)
                }
                override fun onDisconnected(device: CameraDevice) = device.close()
                override fun onError(device: CameraDevice, error: Int) { device.close(); toast("Ошибка камеры $error") }
            }, main)
        } catch (e: Exception) {
            toast("Не удалось открыть камеру: ${e.message}")
        }
    }

    private fun toast(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }

    private val ticker = object : Runnable {
        override fun run() {
            val s = (SystemClock.elapsedRealtime() - startedAt) / 1000
            timeText.text = "● %02d:%02d".format(s / 60, s % 60)
            main.postDelayed(this, 500)
        }
    }

    private fun startRecording() {
        val gl = renderer ?: return
        if (session == null) return
        val name = "camaiapi_${System.currentTimeMillis()}.mp4"
        try {
            val target = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/CamAIAPI")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("нет доступа к галерее")
                videoUri = uri
                contentResolver.openFileDescriptor(uri, "rw") ?: error("файл не открылся")
            } else {
                ParcelFileDescriptor.open(
                    File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), name),
                    ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE
                )
            }
            file = target
            val audio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            @Suppress("DEPRECATION")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            recorder = r
            if (audio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setVideoEncoder(if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(shortSide, longSide)
            r.setVideoFrameRate(fps)
            r.setVideoEncodingBitRate(bitrate())
            if (audio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioEncodingBitRate(192_000)
                r.setAudioSamplingRate(48_000)
            }
            r.setOrientationHint(deviceOrientation)
            r.setOutputFile(target.fileDescriptor)
            r.prepare()
            val input = r.surface
            r.start()
            gl.startEncoding(input)
            startedAt = SystemClock.elapsedRealtime()
            main.post(ticker)
            showRecordState(true)
        } catch (e: Exception) {
            toast("Запись не началась: ${e.message}")
            finishFile(false)
        }
    }

    private fun stopRecording() {
        renderer?.stopEncoding()
        val ok = try { recorder?.stop(); true } catch (e: Exception) { false }
        finishFile(ok)
        if (ok) toast("Видео сохранено")
    }

    private fun finishFile(ok: Boolean) {
        main.removeCallbacks(ticker)
        timeText.text = ""
        recorder?.release(); recorder = null
        file?.close(); file = null
        videoUri?.let { uri ->
            if (!ok) contentResolver.delete(uri, null, null)
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            }
        }
        videoUri = null
        showRecordState(false)
    }

    private fun loadLut(name: String): Lut? {
        val builtIn = Luts.builtIn.firstOrNull { it.first == name }
        if (builtIn != null) return builtIn.second()
        return try {
            File(lutDir, "$name.cube").bufferedReader().use { Luts.parseCube(it) }
        } catch (e: Exception) {
            toast("LUT не читается: ${e.message}")
            null
        }
    }

    /** Картинка-образец (небо, кожа, зелень, серый), на которой видно, что делает LUT. */
    private fun sample(): Bitmap {
        val image = Bitmap.createBitmap(90, 120, Bitmap.Config.ARGB_8888)
        val colors = intArrayOf(0xFF5B9BE0.toInt(), 0xFFE7B08D.toInt(), 0xFF4E8A3A.toInt(), 0xFF808080.toInt(), 0xFF101010.toInt())
        val paint = Paint().apply { shader = LinearGradient(0f, 0f, 30f, 120f, colors, null, Shader.TileMode.CLAMP) }
        android.graphics.Canvas(image).drawPaint(paint)
        return image
    }

    private fun pickLut() {
        strip?.let {
            root.removeView(it)
            strip = null
            return
        }
        val created = LutStrip(this)
        strip = created
        root.addView(created, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(72) })
        created.show(sample(), lutDir, lutName, { name ->
            lutName = name
            lutChip.text = name
            renderer?.setLut(loadLut(name))
        }, { importLut() })
    }

    private fun loadSettings() {
        val p = getPreferences(MODE_PRIVATE)
        shortSide = p.getInt("size", 1080)
        fps = p.getInt("fps", 30)
        hevc = p.getBoolean("hevc", true)
        quality = p.getInt("quality", 1)
        stabilization = p.getInt("stab", 2)
        denoise = p.getBoolean("denoise", true)
        longExposure = p.getBoolean("long", false)
    }

    private fun createStabilizer(): Stabilizer? {
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return null
        val chars = manager.getCameraCharacteristics(id)
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val realtime = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        // длинная сторона кадра соответствует ширине сенсора
        return Stabilizer(
            this, focal / sensor.width * longSide, shortSide, longSide,
            if (fps >= 60) 0.025f else 0.05f, realtime
        )
    }

    private fun bitrate(): Int {
        val base = when (shortSide) { 720 -> 8_000_000; 2160 -> 45_000_000; else -> 16_000_000 }
        val speed = if (fps >= 60) 1.5f else 1f
        return (base * speed * floatArrayOf(0.7f, 1f, 1.8f)[quality]).toInt()
    }

    /** Разрешения и fps, которые реально умеют камера и кодер этого телефона. */
    private fun supported(): Pair<List<Int>, List<Int>> {
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return listOf(1080) to listOf(30)
        val chars = manager.getCameraCharacteristics(id)
        val outputs = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
        val mime = if (hevc) "video/hevc" else "video/avc"
        val sizes = listOf(720, 1080, 2160).filter { side ->
            val long = side * 16 / 9
            outputs?.any { it.width == long && it.height == side } == true && encoders.any { codec ->
                mime in codec.supportedTypes &&
                    codec.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(side, long) == true
            }
        }
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val rates = listOf(24, 30, 60).filter { rate -> ranges?.any { it.upper == rate } == true }
        return sizes.ifEmpty { listOf(1080) } to rates.ifEmpty { listOf(30) }
    }

    private fun showSettings() {
        if (recorder != null) {
            toast("Сначала останови запись")
            return
        }
        val (sizes, rates) = supported()
        val sheet = BottomSheet(this, "Настройки видео")
        fun BottomSheet.build() {
            fun changed() {
                getPreferences(MODE_PRIVATE).edit()
                    .putInt("size", shortSide).putInt("fps", fps).putBoolean("hevc", hevc).putInt("quality", quality)
                    .putInt("stab", stabilization).putBoolean("denoise", denoise).putBoolean("long", longExposure)
                    .apply()
                // камеру и OpenGL перезапускаем с новыми параметрами
                stop()
                start()
                clear()
                build()
            }
            val switch = listOf("Выкл", "Вкл")
            section("Разрешение")
            segmented(sizes.map { if (it == 2160) "4K" else "${it}p" }, sizes.indexOf(shortSide)) { shortSide = sizes[it]; changed() }
            section("Кадров в секунду")
            segmented(rates.map { "$it" }, rates.indexOf(fps)) { fps = rates[it]; changed() }
            section("Кодек")
            segmented(listOf("H.264", "H.265"), if (hevc) 1 else 0) { hevc = it == 1; changed() }
            section("Качество (битрейт)")
            segmented(listOf("Экономное", "Высокое", "Максимум"), quality) { quality = it; changed() }
            section("Стабилизация")
            segmented(listOf("Выкл", "Системная", "Super Steady"), stabilization) { stabilization = it; changed() }
            note("Super Steady работает в любом разрешении и fps (по гироскопу), обрезает края на 17%")
            section("Шумодав по времени")
            segmented(switch, if (denoise) 1 else 0) { denoise = it == 1; changed() }
            section("Длинная выдержка в темноте (светлее, но смаз)")
            segmented(switch, if (longExposure) 1 else 0) { longExposure = it == 1; changed() }
        }
        sheet.show { build() }
    }

    private fun importLut() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        startActivityForResult(intent, 2)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (requestCode != 2 || resultCode != RESULT_OK) return
        try {
            val display = contentResolver.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
            } ?: "my.cube"
            val name = display.substringBeforeLast('.').replace('/', '_')
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("файл пуст")
            Luts.parseCube(bytes.inputStream().bufferedReader()) // проверка до сохранения
            File(lutDir, "$name.cube").writeBytes(bytes)
            lutName = name
            lutChip.text = name
            renderer?.setLut(loadLut(name))
        } catch (e: Exception) {
            toast("Не получилось загрузить LUT: ${e.message}")
        }
    }
}
