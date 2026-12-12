package com.example.camaiapi

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.camaiapi.capture.RawBurstCaptureManager
import com.example.camaiapi.ui.AutoFitTextureView

/**
 * Тестовый экран ЭТАПА 1: показывает живое превью с камеры и по кнопке
 * снимает серию RAW-кадров. Когда появятся следующие этапы пайплайна,
 * этот экран станет основой настоящего UI приложения.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var captureButton: Button
    private lateinit var previewView: AutoFitTextureView
    private lateinit var captureManager: RawBurstCaptureManager
    private var cameraReady = false

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) tryOpenCamera() else statusText.text = "Нет разрешения на камеру"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        captureButton = findViewById(R.id.captureButton)
        previewView = findViewById(R.id.previewView)
        captureManager = RawBurstCaptureManager(this)
        captureButton.isEnabled = false

        previewView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    tryOpenCamera()
                } else {
                    requestCameraPermission.launch(Manifest.permission.CAMERA)
                }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        captureButton.setOnClickListener {
            if (!cameraReady) return@setOnClickListener
            runCaptureTest()
        }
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
        // Соотношение сторон превью = соотношение сторон итогового RAW-кадра,
        // иначе получаем перекошенную картинку, как на первом скриншоте.
        previewView.setAspectRatio(rawSize.width, rawSize.height)
        val previewSize = captureManager.choosePreviewStreamSize(cameraId, rawSize)
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)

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

    private fun runCaptureTest() {
        statusText.text = "Снимаю 4 RAW-кадра…"
        captureButton.isEnabled = false
        captureManager.captureBurst(
            frameCount = 4,
            onResult = { frames ->
                runOnUiThread {
                    val first = frames.firstOrNull()
                    statusText.text = buildString {
                        append("Получено кадров: ${frames.size}\n")
                        if (first != null) {
                            append("Размер: ${first.width}x${first.height}\n")
                            append("ISO: ${first.isoSensitivity}, выдержка: ${first.exposureTimeNanos} нс\n")
                            append("CFA: ${first.colorFilterArrangement}, whiteLevel: ${first.whiteLevel}\n")
                            append("blackLevel: ${first.blackLevelPattern?.joinToString() ?: "нет данных"}")
                        }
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
