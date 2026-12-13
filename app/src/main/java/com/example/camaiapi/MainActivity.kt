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
import androidx.exifinterface.media.ExifInterface
import com.example.camaiapi.capture.RawBurstCaptureManager
import com.example.camaiapi.process.GallerySaver
import com.example.camaiapi.process.SimpleDebayer
import com.example.camaiapi.ui.AutoFitTextureView
import kotlin.math.max

/**
 * Тестовый экран ЭТАПА 1: живое превью с камеры (9:16, обрезка по центру,
 * с поворотом под сенсор), кнопка снимает серию RAW-кадров, первый кадр
 * черновым демозаиком превращается в JPEG и сохраняется в галерею.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var captureButton: Button
    private lateinit var previewView: AutoFitTextureView
    private lateinit var captureManager: RawBurstCaptureManager

    private var cameraReady = false
    private var currentPreviewSize: Size? = null

    // Поворот сенсора в градусах (обычно 90 у задней камеры). Если после сборки
    // картинка повернётся НЕ в ту сторону (например, вверх ногами или зеркально
    // не так) — поменяй это значение на 270 (или -90), это единственное место.
    private var sensorRotationDeg = 90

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
        // Окно теперь во весь экран (см. activity_main.xml) — лишнее по краям
        // обрезается в configureTransform, а не остаётся чёрными полями.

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
        if (previewView.isAvailable && hasAllPermissions() && !cameraReady) {
            tryOpenCamera()
        }
    }

    override fun onPause() {
        super.onPause()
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
        sensorRotationDeg = captureManager.getSensorOrientation(cameraId)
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
                    cameraReady = true
                    captureButton.isEnabled = true
                    updateReadyStatus()
                }
            },
            onError = { e ->
                runOnUiThread { statusText.text = "Ошибка открытия камеры: ${e.message}" }
            }
        )
    }

    /**
     * Заполнение ВСЕГО окна (во весь экран, БЕЗ чёрных полей) потоком камеры,
     * с обрезкой лишнего по краям — как в обычных приложениях камеры (сравни
     * со скриншотами штатной камеры, которые ты присылал). БЕЗ поворота: на
     * этом устройстве превью (SurfaceTexture) само уже приходит правильно
     * развёрнутым. Поворот остаётся только для EXIF у сохранённого RAW-кадра
     * (exifOrientationFor) — это отдельный путь данных, без HAL-коррекции.
     *
     * 1. TextureView по умолчанию растягивает весь буфер НЕравномерно под размеры
     *    View, не глядя на реальные пропорции буфера. Это растяжение отменяем —
     *    возвращаем содержимому его настоящие пропорции.
     * 2. Центрируем результат относительно центра View.
     * 3. Равномерно масштабируем, используя БОЛЬШИЙ из двух коэффициентов (max,
     *    не min) — это даёт "заполнить целиком" с обрезкой лишнего, а не поля.
     */
    private fun configureTransform(viewWidth: Int, viewHeight: Int, bufferSize: Size) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val cx = viewWidth / 2f
        val cy = viewHeight / 2f
        val matrix = Matrix()

        matrix.setScale(
            bufferSize.width.toFloat() / viewWidth,
            bufferSize.height.toFloat() / viewHeight
        )
        matrix.postTranslate(cx - bufferSize.width / 2f, cy - bufferSize.height / 2f)

        val fillScale = max(
            viewWidth.toFloat() / bufferSize.width,
            viewHeight.toFloat() / bufferSize.height
        )
        matrix.postScale(fillScale, fillScale, cx, cy)

        previewView.setTransform(matrix)

        // Временная диагностика: чтобы в следующий раз сверяться по точным числам,
        // а не на глаз по скриншоту. Убрать, когда разберёмся с ориентацией.
        lastTransformDebug = "окно=${viewWidth}x$viewHeight буфер=${bufferSize.width}x${bufferSize.height} " +
            "fillScale=${"%.3f".format(fillScale)} sensorOrientation=$sensorRotationDeg"
        runOnUiThread { updateReadyStatus() }
    }

    private var lastTransformDebug = ""

    private fun updateReadyStatus() {
        if (cameraReady) {
            statusText.text = if (lastTransformDebug.isNotEmpty()) "Камера готова\n$lastTransformDebug" else "Камера готова"
        }
    }

    private fun exifOrientationFor(degrees: Int): Int = when (degrees) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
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
                                this, bitmap, "camaiapi_${System.currentTimeMillis()}",
                                exifOrientationFor(sensorRotationDeg)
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
