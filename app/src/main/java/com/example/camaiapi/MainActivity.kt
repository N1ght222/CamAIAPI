package com.example.camaiapi

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.camaiapi.capture.RawBurstCaptureManager
import com.example.camaiapi.process.GallerySaver
import com.example.camaiapi.process.SimpleDebayer
import com.example.camaiapi.ui.AutoFitTextureView
import kotlin.math.max

/**
 * Тестовый экран ЭТАПА 1: живое превью с камеры (9:16, обрезка по центру,
 * без чёрных полос), кнопка снимает серию RAW-кадров, первый кадр черновым
 * демозаиком превращается в JPEG и сохраняется в галерею — просто чтобы
 * видеть результат, пока не готово настоящее слияние (HDR+).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var captureButton: Button
    private lateinit var previewView: AutoFitTextureView
    private lateinit var captureManager: RawBurstCaptureManager

    private var cameraReady = false
    private var currentPreviewSize: Size? = null

    // Соотношение сторон ОКНА показа (не сенсора) — здесь можно будет переключать
    // на 1:1 и другие варианты позже, когда дойдём до выбора формата в UI.
    private val targetPreviewAspect = Size(9, 16)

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideSystemBars()
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        captureButton = findViewById(R.id.captureButton)
        previewView = findViewById(R.id.previewView)
        captureManager = RawBurstCaptureManager(this)
        captureButton.isEnabled = false
        previewView.setAspectRatio(targetPreviewAspect.width, targetPreviewAspect.height)

        previewView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                if (hasAllPermissions()) tryOpenCamera() else requestPermissions.launch(requiredPermissions())
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                currentPreviewSize?.let { configureTransform(width, height, it) }
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        captureButton.setOnClickListener {
            if (!cameraReady) return@setOnClickListener
            runCaptureTest()
        }
    }

    // Скрывает статус-бар и навигацию; смахивание с края временно их вернёт.
    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars() // система может сбросить режим при возврате фокуса
    }

    override fun onResume() {
        super.onResume()
        // Если surface уже существует (вернулись из фона, не первый запуск) — переоткрываем
        // камеру здесь, а не ждём onSurfaceTextureAvailable, который в этом случае не вызовется.
        if (previewView.isAvailable && hasAllPermissions() && !cameraReady) {
            tryOpenCamera()
        }
    }

    override fun onPause() {
        super.onPause()
        // ВАЖНО: камеру нужно отпускать уже здесь, а не только в onDestroy — иначе при
        // возврате в приложение без закрытия процесса получаем "камера уже используется".
        cameraReady = false
        captureButton.isEnabled = false
        captureManager.close()
    }

    private fun tryOpenCamera() {
        val texture = previewView.surfaceTexture ?: return
        val cameraId = captureManager.findRawCapableBackCameraId()
        if (cameraId == null) {
            statusText.text = "Задняя камера не поддерживает RAW_SENSOR на этом устройстве"
            return
        }
        val rawSize = captureManager.getRawSize(cameraId)
        if (rawSize == null) {
            statusText.text = "Не удалось определить размер RAW у камеры $cameraId"
            return
        }
        // Поток с камеры запрашиваем в его родном соотношении (обычно 4:3) — обрезку под
        // 9:16 экрана делает Matrix в configureTransform, а не сам HW-стрим.
        val previewSize = captureManager.choosePreviewStreamSize(cameraId, rawSize)
        currentPreviewSize = previewSize
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewView.post { configureTransform(previewView.width, previewView.height, previewSize) }

        statusText.text = "Открываю камеру $cameraId…"
        captureManager.open(
            cameraId = cameraId,
            previewSurface = Surface(texture),
            onOpened = {
                runOnUiThread {
                    statusText.text = "Камера готова"
                    cameraReady = true
                    captureButton.isEnabled = true
                }
            },
            onError = { e ->
                runOnUiThread { statusText.text = "Ошибка открытия камеры: ${e.message}" }
            }
        )
    }

    // Обрезка потока камеры (bufferSize) по центру, чтобы заполнить previewView без
    // искажений и без чёрных полос. Ориентацию НЕ трогаем — на этом устройстве превью
    // и так показывалось правильной стороной без поворота, трогать то, что уже работает,
    // лишний риск.
    private fun configureTransform(viewWidth: Int, viewHeight: Int, bufferSize: Size) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val scale = max(
            viewWidth.toFloat() / bufferSize.width,
            viewHeight.toFloat() / bufferSize.height
        )
        val scaledW = bufferSize.width * scale
        val scaledH = bufferSize.height * scale
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate((viewWidth - scaledW) / 2f, (viewHeight - scaledH) / 2f)
        }
        previewView.setTransform(matrix)
    }

    private fun runCaptureTest() {
        statusText.text = "Снимаю 4 RAW-кадра…"
        captureButton.isEnabled = false
        captureManager.captureBurst(
            frameCount = 4,
            onResult = { frames ->
                val first = frames.firstOrNull()
                var saveMessage = ""
                if (first != null) {
                    try {
                        val bitmap = SimpleDebayer.toPreviewBitmap(first)
                        saveMessage = if (bitmap != null) {
                            val uri = GallerySaver.saveJpeg(
                                this, bitmap, "camaiapi_${System.currentTimeMillis()}"
                            )
                            if (uri != null) "\nСохранено в галерею (черновое качество)" else "\nНе удалось сохранить в галерею"
                        } else {
                            "\nДемозаик не смог собрать картинку (неожиданный формат пикселей)"
                        }
                    } catch (e: Exception) {
                        saveMessage = "\nОшибка демозаика/сохранения: ${e.message}"
                    }
                }
                runOnUiThread {
                    statusText.text = buildString {
                        append("Получено кадров: ${frames.size}\n")
                        if (first != null) {
                            append("Размер: ${first.width}x${first.height}\n")
                            append("ISO: ${first.isoSensitivity}, выдержка: ${first.exposureTimeNanos} нс\n")
                            append("CFA: ${first.colorFilterArrangement}, whiteLevel: ${first.whiteLevel}\n")
                            append("blackLevel: ${first.blackLevelPattern?.joinToString() ?: "нет данных"}")
                        }
                        append(saveMessage)
                    }
                    captureButton.isEnabled = true
                }
            },
            onError = { e ->
                runOnUiThread {
                    statusText.text = "Ошибка: ${e.message}"
                    captureButton.isEnabled = true
                }
            }
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        captureManager.close()
    }
}
