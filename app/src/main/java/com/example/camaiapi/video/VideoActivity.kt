package com.example.camaiapi.video

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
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
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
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
        addChip(chip("+LUT") { importLut() })
        root.addView(chips, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = dp(120) })

        recordButton = View(this).apply { setOnClickListener { if (recorder == null) startRecording() else stopRecording() } }
        showRecordState(false)
        root.addView(recordButton, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(32) })

        timeText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; setShadowLayer(4f, 0f, 0f, Color.BLACK) }
        root.addView(timeText, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(48) })
        setContentView(root)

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
        renderer = VideoRenderer(view.holder.surface) { target -> main.post { openCamera(target) } }.also {
            it.light = light
            it.setLut(loadLut(lutName))
        }
    }

    private fun stop() {
        if (recorder != null) stopRecording()
        session?.close(); session = null
        camera?.close(); camera = null
        renderer?.release(); renderer = null
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(target: Surface) {
        if (!resumed || renderer == null || camera != null) return
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return
        val ranges = manager.getCameraCharacteristics(id).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        // низкая нижняя граница fps позволяет камере в темноте удлинить выдержку
        val fps: Range<Int>? = ranges?.filter { it.upper == 30 }?.minByOrNull { it.lower }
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
                                if (fps != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                                request.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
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
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(1080, 1920)
            r.setVideoFrameRate(30)
            r.setVideoEncodingBitRate(20_000_000)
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

    private fun pickLut() {
        val names = Luts.builtIn.map { it.first } + (lutDir.list()?.map { it.removeSuffix(".cube") } ?: emptyList())
        AlertDialog.Builder(this).setTitle("LUT").setItems(names.toTypedArray()) { _, i ->
            lutName = names[i]
            lutChip.text = lutName
            renderer?.setLut(loadLut(lutName))
        }.show()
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
