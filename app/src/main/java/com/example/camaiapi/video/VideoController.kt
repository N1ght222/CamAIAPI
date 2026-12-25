package com.example.camaiapi.video

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.camaiapi.ui.BottomSheet
import com.example.camaiapi.ui.LutStrip
import java.io.File

/**
 * Режим видео внутри основного экрана: камера → GPU (шумодав, свет, LUT, стабилизация) → кодер.
 * [onStatus] — строка сверху, [onRecording] — для анимации кнопки спуска.
 */
class VideoController(
    private val activity: AppCompatActivity,
    private val container: FrameLayout,
    private val orientation: () -> Int,
    private val onReady: () -> Unit,
    private val onStatus: (String) -> Unit,
    private val onRecording: (Boolean) -> Unit,
    private val onImportLut: () -> Unit
) : SurfaceHolder.Callback {

    val view = SurfaceView(activity)
    private val main = Handler(Looper.getMainLooper())
    private var renderer: VideoRenderer? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var request: CaptureRequest.Builder? = null
    private var characteristics: CameraCharacteristics? = null
    private var active = false
    private var surfaceReady = false

    private var recorder: MediaRecorder? = null
    private var file: ParcelFileDescriptor? = null
    private var videoUri: Uri? = null
    private var startedAt = 0L

    var zoom = 1f
        private set
    var light = true
        set(value) {
            field = value
            renderer?.light = value
        }
    private var lutName = "Без LUT"
    private var strip: LutStrip? = null

    private var shortSide = 1080
    private var fps = 30
    private var hevc = true
    private var quality = 1
    private var stabilization = 2 // 0 — выкл, 1 — системная, 2 — Super Steady
    private var steady: Stabilizer? = null
    private var denoise = true
    private var longExposure = false
    private val longSide get() = shortSide * 16 / 9

    private val lutDir = File(activity.filesDir, "luts")
    private val preferences = activity.getSharedPreferences("video", Context.MODE_PRIVATE)

    val isRecording get() = recorder != null

    init {
        view.visibility = View.GONE
        view.holder.setFixedSize(1080, 1920)
        view.holder.addCallback(this)
        container.addView(view, 1, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        loadSettings()
    }

    fun label(): String = "${if (shortSide == 2160) "4K" else "${shortSide}p"}·$fps"

    fun open() {
        active = true
        // кадр 9:16 целиком помещаем в область видоискателя
        var height = container.height
        var width = height * 9 / 16
        if (width > container.width) {
            width = container.width
            height = width * 16 / 9
        }
        if (width > 0) view.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
        view.visibility = View.VISIBLE
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        start()
    }

    fun close() {
        active = false
        stop()
        hideLuts()
        view.visibility = View.GONE
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun surfaceCreated(holder: SurfaceHolder) { surfaceReady = true; start() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) { surfaceReady = false; stop() }

    private fun start() {
        if (!active || !surfaceReady || renderer != null) return
        steady = if (stabilization == 2) createStabilizer()?.also { it.zoom = zoom; it.start() } else null
        renderer = VideoRenderer(view.holder.surface, shortSide, longSide, steady) { target ->
            main.post { openCamera(target) }
        }.also {
            it.light = light
            it.denoise = denoise
            it.setLut(Luts.load(lutDir, lutName))
        }
    }

    private fun stop() {
        if (recorder != null) stopRecording()
        request = null
        session?.close(); session = null
        camera?.close(); camera = null
        renderer?.release(); renderer = null
        steady?.release(); steady = null
    }

    private fun backCamera(manager: CameraManager): String? = manager.cameraIdList.firstOrNull {
        manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    }

    private fun toast(message: String) { Toast.makeText(activity, message, Toast.LENGTH_LONG).show() }

    @SuppressLint("MissingPermission")
    private fun openCamera(target: Surface) {
        if (!active || renderer == null || camera != null) return
        val manager = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = backCamera(manager) ?: return
        val chars = manager.getCameraCharacteristics(id)
        characteristics = chars
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        // постоянные fps — чёткое движение; низкая нижняя граница — светлее, но со смазом
        val matching = ranges?.filter { it.upper == fps }
        var range: Range<Int>? = if (longExposure) matching?.minByOrNull { it.lower } else matching?.maxByOrNull { it.lower }
        if (range == null && fps == 60) range = Range(60, 60)
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!active || renderer == null) { device.close(); return }
                    camera = device
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(listOf(target), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (camera !== device) return
                            session = s
                            try {
                                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                builder.addTarget(target)
                                range?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                                builder.set(
                                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                    if (stabilization == 1) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                    else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                                )
                                request = builder
                                applyZoom()
                                main.postDelayed({ if (active) onReady() }, 200)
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

    private fun maxZoom(): Float {
        val chars = characteristics ?: return 10f
        val ratio = if (Build.VERSION.SDK_INT >= 30) chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper else null
        return ratio ?: chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f
    }

    private fun applyZoom() {
        val builder = request ?: return
        val chars = characteristics ?: return
        if (Build.VERSION.SDK_INT >= 30) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
        } else {
            chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { a ->
                val w = (a.width() / zoom).toInt()
                val h = (a.height() / zoom).toInt()
                builder.set(
                    CaptureRequest.SCALER_CROP_REGION,
                    Rect((a.width() - w) / 2, (a.height() - h) / 2, (a.width() + w) / 2, (a.height() + h) / 2)
                )
            }
        }
        try {
            session?.setRepeatingRequest(builder.build(), null, main)
        } catch (e: Exception) {
            toast("Зум не применился: ${e.message}")
        }
    }

    /** Возвращает фактический зум: камера ограничивает его своим максимумом. */
    fun setZoom(value: Float): Float {
        zoom = value.coerceIn(1f, maxZoom())
        steady?.zoom = zoom
        applyZoom()
        return zoom
    }

    fun toggleRecord() {
        if (recorder == null) startRecording() else stopRecording()
    }

    private val ticker = object : Runnable {
        override fun run() {
            val s = (SystemClock.elapsedRealtime() - startedAt) / 1000
            onStatus("● %02d:%02d · %d fps".format(s / 60, s % 60, renderer?.measuredFps ?: 0))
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
                val uri = activity.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("нет доступа к галерее")
                videoUri = uri
                activity.contentResolver.openFileDescriptor(uri, "rw") ?: error("файл не открылся")
            } else {
                ParcelFileDescriptor.open(
                    File(activity.getExternalFilesDir(Environment.DIRECTORY_MOVIES), name),
                    ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE
                )
            }
            file = target
            val audio = activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            @Suppress("DEPRECATION")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(activity) else MediaRecorder()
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
            r.setOrientationHint(orientation())
            r.setOutputFile(target.fileDescriptor)
            r.prepare()
            val input = r.surface
            r.start()
            gl.startEncoding(input)
            startedAt = SystemClock.elapsedRealtime()
            main.post(ticker)
            hideLuts()
            onRecording(true)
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
        onStatus("Видео")
        recorder?.release(); recorder = null
        file?.close(); file = null
        videoUri?.let { uri ->
            if (!ok) activity.contentResolver.delete(uri, null, null)
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activity.contentResolver.update(
                    uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null
                )
            }
        }
        videoUri = null
        onRecording(false)
    }

    /** Картинка-образец (небо, кожа, зелень, серый), на которой видно, что делает LUT. */
    private fun sample(): Bitmap {
        val image = Bitmap.createBitmap(90, 120, Bitmap.Config.ARGB_8888)
        val colors = intArrayOf(0xFF5B9BE0.toInt(), 0xFFE7B08D.toInt(), 0xFF4E8A3A.toInt(), 0xFF808080.toInt(), 0xFF101010.toInt())
        val paint = Paint().apply { shader = LinearGradient(0f, 0f, 30f, 120f, colors, null, Shader.TileMode.CLAMP) }
        android.graphics.Canvas(image).drawPaint(paint)
        return image
    }

    fun selectLut(name: String) {
        lutName = name
        renderer?.setLut(Luts.load(lutDir, name))
    }

    private fun hideLuts() {
        strip?.let { container.removeView(it) }
        strip = null
    }

    fun toggleLuts() {
        if (strip != null) {
            hideLuts()
            return
        }
        val created = LutStrip(activity)
        strip = created
        val gap = (56 * activity.resources.displayMetrics.density).toInt()
        container.addView(created, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = gap })
        created.show(sample(), lutDir, lutName, { selectLut(it) }, onImportLut)
    }

    private fun loadSettings() {
        shortSide = preferences.getInt("size", 1080)
        fps = preferences.getInt("fps", 30)
        hevc = preferences.getBoolean("hevc", true)
        quality = preferences.getInt("quality", 1)
        stabilization = preferences.getInt("stab", 2)
        denoise = preferences.getBoolean("denoise", true)
        longExposure = preferences.getBoolean("long", false)
    }

    private fun createStabilizer(): Stabilizer? {
        val manager = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = backCamera(manager) ?: return null
        val chars = manager.getCameraCharacteristics(id)
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val realtime = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        // длинная сторона кадра соответствует ширине сенсора
        return Stabilizer(
            activity, focal / sensor.width * longSide, shortSide, longSide,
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
        val manager = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = backCamera(manager) ?: return listOf(1080) to listOf(30)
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
        val rates = listOf(24, 30, 60).filter { rate -> ranges?.any { it.upper == rate } == true }.toMutableList()
        // прошивка может не объявить 60 fps в диапазонах экспозиции, хотя поток такой скорости отдаёт
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val fast = map?.getOutputMinFrameDuration(android.graphics.SurfaceTexture::class.java, Size(longSide, shortSide)) ?: 0L
        if (60 !in rates && fast in 1L..16_700_000L) rates.add(60)
        return sizes.ifEmpty { listOf(1080) } to rates.ifEmpty { listOf(30) }
    }

    fun showSettings(onChanged: () -> Unit) {
        if (recorder != null) {
            toast("Сначала останови запись")
            return
        }
        val (sizes, rates) = supported()
        val sheet = BottomSheet(activity, "Настройки видео")
        fun BottomSheet.build() {
            fun changed() {
                preferences.edit()
                    .putInt("size", shortSide).putInt("fps", fps).putBoolean("hevc", hevc).putInt("quality", quality)
                    .putInt("stab", stabilization).putBoolean("denoise", denoise).putBoolean("long", longExposure)
                    .apply()
                // камеру и OpenGL перезапускаем с новыми параметрами
                stop()
                start()
                onChanged()
                clear()
                build()
            }
            val switch = listOf("Выкл", "Вкл")
            section("Разрешение")
            segmented(sizes.map { if (it == 2160) "4K" else "${it}p" }, sizes.indexOf(shortSide)) { shortSide = sizes[it]; changed() }
            section("Кадров в секунду")
            segmented(rates.map { "$it" }, rates.indexOf(fps)) { fps = rates[it]; changed() }
            section("Стабилизация")
            segmented(listOf("Выкл", "Системная", "Super Steady"), stabilization) { stabilization = it; changed() }
            extra {
                section("Кодек")
                segmented(listOf("H.264", "H.265"), if (hevc) 1 else 0) { hevc = it == 1; changed() }
                section("Качество (битрейт)")
                segmented(listOf("Экономное", "Высокое", "Максимум"), quality) { quality = it; changed() }
                section("Шумодав по времени")
                segmented(switch, if (denoise) 1 else 0) { denoise = it == 1; changed() }
                section("Длинная выдержка в темноте (светлее, но смаз)")
                segmented(switch, if (longExposure) 1 else 0) { longExposure = it == 1; changed() }
            }
        }
        sheet.show { build() }
    }
}
