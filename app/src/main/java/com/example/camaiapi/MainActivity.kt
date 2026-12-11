package com.example.camaiapi

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.camaiapi.capture.RawBurstCaptureManager

/**
 * Временный тестовый экран только для проверки ЭТАПА 1 (burst-захват).
 * Когда появятся следующие этапы пайплайна (выравнивание, слияние), этот
 * экран заменится на настоящий UI приложения — пока это просто "кнопка и лог".
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var captureManager: RawBurstCaptureManager

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) runCaptureTest() else statusText.text = "Нет разрешения на камеру"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        captureManager = RawBurstCaptureManager(this)

        findViewById<Button>(R.id.captureButton).setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                runCaptureTest()
            } else {
                requestCameraPermission.launch(Manifest.permission.CAMERA)
            }
        }
    }

    private fun runCaptureTest() {
        statusText.text = "Ищу камеру с поддержкой RAW_SENSOR…"
        val cameraId = captureManager.findRawCapableBackCameraId()
        if (cameraId == null) {
            statusText.text = "Задняя камера не поддерживает RAW_SENSOR на этом устройстве"
            return
        }

        statusText.text = "Снимаю 4 RAW-кадра с камеры $cameraId…"
        captureManager.captureBurst(
            cameraId = cameraId,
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
                }
            },
            onError = { e ->
                runOnUiThread { statusText.text = "Ошибка: ${e.message}" }
            }
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        captureManager.close()
    }
}
