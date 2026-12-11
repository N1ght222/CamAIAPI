package com.example.camaiapi.capture

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Rational
import android.util.Size

class RawBurstCaptureManager(context: Context) {

    private val cameraManager =
        context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private val pendingMeta = HashMap<Long, FrameMeta>()
    private val readyFrames = mutableListOf<RawFrame>()
    private var expectedFrameCount = 0

    private var onResult: ((List<RawFrame>) -> Unit)? = null
    private var onError: ((Throwable) -> Unit)? = null
    private var finished = false

    data class RawFrame(
        val data: ByteArray,
        val width: Int,
        val height: Int,
        val rowStride: Int,
        val pixelStride: Int,
        val timestampNanos: Long,
        val exposureTimeNanos: Long,
        val isoSensitivity: Int,
        val colorFilterArrangement: Int,
        val whiteLevel: Int,
        val blackLevelPattern: FloatArray?,
        val colorTransform: Array<FloatArray>?,
        val neutralColorPoint: FloatArray?
    )

    private data class FrameMeta(
        val exposureTimeNanos: Long,
        val isoSensitivity: Int,
        val blackLevelPattern: FloatArray?,
        val neutralColorPoint: FloatArray?
    )

    fun findRawCapableBackCameraId(): String? {
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            val supportsRaw = caps?.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW
            ) == true
            if (facing == CameraCharacteristics.LENS_FACING_BACK && supportsRaw) return id
        }
        return null
    }

    @Suppress("MissingPermission")
    fun captureBurst(
        cameraId: String,
        frameCount: Int,
        onResult: (List<RawFrame>) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        require(frameCount > 0) { "frameCount должен быть положительным" }
        this.onResult = onResult
        this.onError = onError
        this.expectedFrameCount = frameCount
        this.finished = false
        pendingMeta.clear()
        readyFrames.clear()

        startBackgroundThread()
        val handler = bgHandler ?: return fail(IllegalStateException("не удалось запустить фоновый поток"))

        val chars = cameraManager.getCameraCharacteristics(cameraId)
        val rawSize: Size = chars
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.RAW_SENSOR)
            ?.maxByOrNull { it.width.toLong() * it.height }
            ?: return fail(IllegalStateException("камера $cameraId не отдаёт список размеров RAW_SENSOR"))

        val whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        val staticColorTransform = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
            ?.let { colorSpaceTransformToMatrix(it) }

        val reader = ImageReader.newInstance(
            rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, frameCount + 2
        )
        imageReader = reader

        reader.setOnImageAvailableListener({ r ->
            val image: Image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                onImageAvailable(image, whiteLevel, cfa, staticColorTransform)
            } finally {
                image.close()
            }
        }, handler)

        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    openSessionAndFire(device, reader, frameCount, handler)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    fail(RuntimeException("ошибка открытия камеры, код=$error"))
                }
            }, handler)
        } catch (e: SecurityException) {
            fail(e)
        }
    }

    private fun openSessionAndFire(device: CameraDevice, reader: ImageReader, frameCount: Int, handler: Handler) {
        val target = reader.surface
        try {
            device.createCaptureSession(
                listOf(target),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(target)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        val requests = List(frameCount) { requestBuilder.build() }
                        try {
                            session.captureBurst(requests, captureCallback, handler)
                        } catch (e: Exception) {
                            fail(e)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        fail(RuntimeException("не удалось сконфигурировать capture session"))
                    }
                },
                handler
            )
        } catch (e: Exception) {
            fail(e)
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            val blackLevel = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
            val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
                ?.let { rationalXyzToFloatArray(it) }
            synchronized(pendingMeta) {
                pendingMeta[ts] = FrameMeta(exposure, iso, blackLevel, neutral)
            }
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: android.hardware.camera2.CaptureFailure
        ) {
            fail(RuntimeException("кадр не снят, reason=${failure.reason}"))
        }
    }

    private fun onImageAvailable(
        image: Image,
        whiteLevel: Int,
        cfa: Int,
        staticColorTransform: Array<FloatArray>?
    ) {
        val meta = synchronized(pendingMeta) { pendingMeta.remove(image.timestamp) } ?: run {
            return
        }
        val plane = image.planes[0]
        val buffer = plane.buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)

        val frame = RawFrame(
            data = bytes,
            width = image.width,
            height = image.height,
            rowStride = plane.rowStride,
            pixelStride = plane.pixelStride,
            timestampNanos = image.timestamp,
            exposureTimeNanos = meta.exposureTimeNanos,
            isoSensitivity = meta.isoSensitivity,
            colorFilterArrangement = cfa,
            whiteLevel = whiteLevel,
            blackLevelPattern = meta.blackLevelPattern,
            colorTransform = staticColorTransform,
            neutralColorPoint = meta.neutralColorPoint
        )

        synchronized(readyFrames) {
            readyFrames.add(frame)
            if (readyFrames.size >= expectedFrameCount && !finished) {
                finished = true
                val sorted = readyFrames.sortedBy { it.timestampNanos }
                onResult?.invoke(sorted)
                close()
            }
        }
    }

    private fun fail(e: Throwable) {
        if (finished) return
        finished = true
        onError?.invoke(e)
        close()
    }

    fun close() {
        captureSession?.close(); captureSession = null
        cameraDevice?.close(); cameraDevice = null
        imageReader?.close(); imageReader = null
        stopBackgroundThread()
    }

    private fun startBackgroundThread() {
        val thread = HandlerThread("RawBurstCapture").also { it.start() }
        bgThread = thread
        bgHandler = Handler(thread.looper)
    }

    private fun stopBackgroundThread() {
        bgThread?.quitSafely()
        try {
            bgThread?.join(500)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        bgThread = null
        bgHandler = null
    }

    companion object {
        private fun colorSpaceTransformToMatrix(t: ColorSpaceTransform): Array<FloatArray> =
            Array(3) { row -> FloatArray(3) { col -> t.getElement(col, row).toFloat() } }

        private fun rationalXyzToFloatArray(r: Array<Rational>): FloatArray? =
            if (r.size >= 3) floatArrayOf(r[0].toFloat(), r[1].toFloat(), r[2].toFloat()) else null
    }
}
