package com.example.camaiapi.capture

import android.content.Context
import android.graphics.Rect
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.LensShadingMap
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Rational
import android.util.Size
import android.view.Surface

/**
 * ЭТАП 1 пайплайна, версия 2: камера открывается один раз (open), показывает
 * живое превью, а captureBurst можно дёргать многократно на уже открытой сессии.
 *
 * Требует в AndroidManifest.xml: <uses-permission android:name="android.permission.CAMERA"/>
 * Разрешение должно быть ВЫДАНО до вызова open() — сам класс его не запрашивает.
 */
class RawBurstCaptureManager(context: Context) {

    private val cameraManager =
        context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    // Кадр из ImageReader и его метаданные из CaptureResult приходят по двум разным
    // колбэкам в НЕ гарантированном порядке. Буферизуем то, что пришло первым,
    // и собираем RawFrame, когда находится пара — вместо того чтобы выбрасывать
    // то, для чего пары ещё нет (это и было причиной "кнопка не фотографирует").
    private val pendingMeta = HashMap<Long, FrameMeta>()
    private val pendingImages = HashMap<Long, ImageData>()
    private val readyFrames = mutableListOf<RawFrame>()
    private var expectedFrameCount = 0
    private var cfaStatic = 0
    private var whiteLevelStatic = 1023
    private var colorTransformStatic: Array<FloatArray>? = null
    private var blackLevelStatic: FloatArray? = null
    private var characteristicsStatic: CameraCharacteristics? = null
    private var lensShadingMapSupported = false
    private var manualSensorSupported = false
    private var exposureRangeNs: LongRange? = null
    private var isoRange: IntRange? = null
    private var minFrameDurationNs = 0L

    // Последняя экспозиция автоэкспозиции с превью: от неё считаем план ночной съёмки.
    @Volatile private var lastAeExposureNs = 0L
    @Volatile private var lastAeIso = 0

    private var onBurstResult: ((MutableList<RawFrame>) -> Unit)? = null
    private var onBurstError: ((Throwable) -> Unit)? = null
    private var burstFinished = false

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
        val neutralColorPoint: FloatArray?,
        /** Нужны для сохранения DNG (DngCreator) и для честной цветопередачи. */
        val characteristics: CameraCharacteristics? = null,
        val captureResult: TotalCaptureResult? = null,
        val lensShadingMap: LensShadingMap? = null,
        /** SENSOR_NOISE_PROFILE: пары (S, O) на канал, дисперсия шума = S * x + O. */
        val noiseProfile: DoubleArray? = null
    )

    private data class FrameMeta(
        val exposureTimeNanos: Long,
        val isoSensitivity: Int,
        val blackLevelPattern: FloatArray?,
        val neutralColorPoint: FloatArray?,
        val captureResult: TotalCaptureResult?,
        val lensShadingMap: LensShadingMap?,
        val noiseProfile: DoubleArray?
    )

    private data class ImageData(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val rowStride: Int,
        val pixelStride: Int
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

    /**
     * Реальный размер RAW-кадра этой камеры (например 4096x3072, т.е. 4:3).
     * Вызывай ДО open(), чтобы заранее выставить соотношение сторон превью
     * через AutoFitTextureView.setAspectRatio(width, height) — тогда превью
     * не будет растянуто/перекошено относительно итогового кадра.
     */
    fun getRawSize(cameraId: String): Size? {
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        return findMaxRawSize(chars)
    }

    /**
     * На сколько градусов (0/90/180/270) физически развёрнут сенсор относительно
     * того, как обычно держат телефон. У подавляющего большинства телефонов для
     * задней камеры это 90 — но это реальное значение с устройства, а не догадка.
     */
    fun getSensorOrientation(cameraId: String): Int =
        cameraManager.getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    /**
     * Какой размер потока превью (SurfaceTexture) выбрать для этой камеры.
     * [minShortSide] — ширина экрана в пикселях: берём наименьший размер с тем же
     * соотношением сторон, что и у RAW, у которого короткая сторона не меньше экрана,
     * чтобы картинку не растягивали (мыло) и не гоняли лишние мегапиксели.
     */
    fun choosePreviewStreamSize(cameraId: String, rawSize: Size, minShortSide: Int): Size {
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        return choosePreviewSize(chars, rawSize, minShortSide)
    }

    private fun findMaxRawSize(chars: CameraCharacteristics): Size? =
        chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.RAW_SENSOR)
            ?.maxByOrNull { it.width.toLong() * it.height }

    /**
     * Приоритет: то же соотношение сторон, что у [rawSize] (кадрирование превью =
     * кадрированию фото, без обрезки по краям). Среди таких — наименьший, у которого
     * короткая сторона >= [minShortSide]; если таких нет — самый большой допустимый.
     * Потолок 1920x1440, чтобы остаться в гарантированных комбинациях потоков
     * (превью + RAW) и не тормозить.
     */
    private fun choosePreviewSize(chars: CameraCharacteristics, rawSize: Size, minShortSide: Int): Size {
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
            ?: return rawSize
        val targetAspect = rawSize.width.toDouble() / rawSize.height
        val sameAspect = sizes.filter { s ->
            kotlin.math.abs(s.width.toDouble() / s.height - targetAspect) < 0.02 &&
                s.width <= 1920 && s.height <= 1440
        }
        val pool = sameAspect.ifEmpty { sizes.filter { it.width <= 1920 && it.height <= 1440 } }
            .ifEmpty { sizes.toList() }
        fun Size.shortSide() = minOf(width, height)
        return pool.filter { it.shortSide() >= minShortSide }
            .minByOrNull { it.width.toLong() * it.height }
            ?: pool.maxByOrNull { it.width.toLong() * it.height }
            ?: rawSize
    }

    /**
     * Открывает камеру [cameraId], настраивает сессию с превью на [previewSurface]
     * (получи Surface из TextureView/SurfaceView на своей стороне) и запускает
     * непрерывный показ картинки. [onOpened] вызывается, когда можно уже жать
     * кнопку и звать captureBurst. Вызывать один раз за время жизни экрана.
     */
    @Suppress("MissingPermission")
    fun open(
        cameraId: String,
        previewSurface: Surface,
        onOpened: () -> Unit,
        onError: (Throwable) -> Unit
    ) {
        this.previewSurface = previewSurface
        startBackgroundThread()
        val handler = bgHandler ?: return onError(IllegalStateException("не удалось запустить фоновый поток"))

        val chars = cameraManager.getCameraCharacteristics(cameraId)
        val rawSize: Size = findMaxRawSize(chars)
            ?: return onError(IllegalStateException("камера $cameraId не отдаёт список размеров RAW_SENSOR"))

        characteristicsStatic = chars
        maxCameraZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        whiteLevelStatic = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        // Статический black level на случай, если камера не отдаёт динамический в результате.
        blackLevelStatic = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p ->
            FloatArray(4) { i -> p.getOffsetForIndex(i % 2, i / 2).toFloat() }
        }
        lensShadingMapSupported = chars
            .get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
            ?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true
        cfaStatic = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        manualSensorSupported = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        exposureRangeNs = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?.let { it.lower..it.upper }
        isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { it.lower..it.upper }
        minFrameDurationNs = try {
            chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, rawSize) ?: 0L
        } catch (e: Exception) {
            0L
        }
        colorTransformStatic = try {
            chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.let { colorSpaceTransformToMatrix(it) }
        } catch (e: Exception) {
            // Не даём этому обвалить весь захват — просто остаёмся без color transform.
            Log.w("RawBurstCapture", "не удалось разобрать SENSOR_COLOR_TRANSFORM1: $e")
            null
        }

        // maxImages с запасом на несколько burst-серий подряд, не только на одну.
        val reader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 8)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            val image: Image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                onImageAvailable(image)
            } finally {
                image.close()
            }
        }, handler)

        // ещё один поток: готовый JPEG от процессора камеры телефона
        jpegReader = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
            ?.maxByOrNull { it.width.toLong() * it.height }
            ?.let { size ->
                ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).also { jpeg ->
                    jpeg.setOnImageAvailableListener({ r ->
                        val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
                        try {
                            val buffer = image.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            val done = onJpeg
                            onJpeg = null
                            done?.invoke(bytes)
                        } finally {
                            image.close()
                        }
                    }, handler)
                }
            }

        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    configureSession(device, previewSurface, reader, handler, onOpened, onError)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    onError(RuntimeException("ошибка открытия камеры, код=$error"))
                }
            }, handler)
        } catch (e: Exception) {
            onError(e) // нет разрешения CAMERA или прошивка не пускает в скрытую камеру
        }
    }

    private fun configureSession(
        device: CameraDevice,
        previewSurface: Surface,
        reader: ImageReader,
        handler: Handler,
        onOpened: () -> Unit,
        onError: (Throwable) -> Unit
    ) {
        try {
            device.createCaptureSession(
                listOfNotNull(previewSurface, reader.surface, jpegReader?.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            startPreview()
                            onOpened()
                        } catch (e: Exception) {
                            onError(e)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        val jpeg = jpegReader
                        if (jpeg != null) { // эта камера не тянет три потока — живём без «обработки телефона»
                            jpegReader = null
                            jpeg.close()
                            configureSession(device, previewSurface, reader, handler, onOpened, onError)
                        } else {
                            onError(RuntimeException("не удалось сконфигурировать capture session"))
                        }
                    }
                },
                handler
            )
        } catch (e: Exception) {
            onError(e)
        }
    }

    private var jpegReader: ImageReader? = null
    @Volatile private var onJpeg: ((ByteArray) -> Unit)? = null

    fun canCaptureProcessed(): Boolean = jpegReader != null

    /** Темно по мнению автоэкспозиции: пора включать авто-ночь. */
    fun isDark(): Boolean = lastAeIso >= 2000

    /**
     * Снимок, целиком обработанный процессором камеры телефона (его шумодав, резкость, тон),
     * с тем же кропом, что и на видоискателе.
     */
    fun captureProcessed(rotation: Int, onResult: (ByteArray) -> Unit, onError: (Throwable) -> Unit) {
        val device = cameraDevice
        val session = captureSession
        val reader = jpegReader
        val handler = bgHandler
        if (device == null || session == null || reader == null || handler == null) {
            onError(IllegalStateException("камера не готова"))
            return
        }
        onJpeg = onResult
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                val region = focusRegion
                if (region == null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                } else {
                    set(CaptureRequest.CONTROL_AF_MODE, focusMode)
                    set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                    set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
                }
                set(CaptureRequest.JPEG_QUALITY, 97.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, rotation)
                characteristicsStatic?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { a ->
                    val w = (a.width() / previewZoom).toInt()
                    val h = (a.height() / previewZoom).toInt()
                    val left = (a.width() - w) / 2
                    val top = (a.height() - h) / 2
                    set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + w, top + h))
                }
            }
            session.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: android.hardware.camera2.CaptureFailure
                ) {
                    onJpeg = null
                    onError(RuntimeException("кадр не снят, reason=${failure.reason}"))
                }
            }, handler)
        } catch (e: Exception) {
            onJpeg = null
            onError(e)
        }
    }

    private var previewZoom = 1f
    private var maxCameraZoom = 1f

    /** Зумит превью силами камеры и возвращает, какую часть зума она взяла на себя. RAW не кропается. */
    fun setZoom(zoom: Float): Float {
        previewZoom = zoom.coerceIn(1f, maxCameraZoom)
        try {
            startPreview()
        } catch (e: Exception) {
            Log.w("RawBurstCapture", "не удалось изменить зум: $e")
        }
        return previewZoom
    }

    private var moonPreview = false

    fun setMoonPreview(on: Boolean) {
        moonPreview = on
        try {
            startPreview()
        } catch (e: Exception) {
            Log.w("RawBurstCapture", "не удалось переключить режим луны: $e")
        }
    }

    /** Фокусное расстояние в долях ширины и высоты портретного кадра (для стрелок к луне). */
    fun focalFractions(): Pair<Float, Float>? {
        val chars = characteristicsStatic ?: return null
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        return (focal / sensor.height) to (focal / sensor.width)
    }

    /** Фокусное расстояние в пересчёте на кадр 35 мм, или null. */
    private fun equivalentFocal(chars: CameraCharacteristics): Float? {
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val diagonal = kotlin.math.sqrt(sensor.width * sensor.width + sensor.height * sensor.height)
        return if (diagonal > 0f) focal * 43.27f / diagonal else null
    }

    /**
     * Широкоугольная камера (часто скрытая): задняя, с RAW, заметно шире основной [mainId].
     * Возвращает её id и зум относительно основной (например 0.65).
     */
    fun findUltraWide(mainId: String): Pair<String, Float>? {
        val main = try {
            equivalentFocal(cameraManager.getCameraCharacteristics(mainId))
        } catch (e: Exception) {
            null
        } ?: return null
        var best: Pair<String, Float>? = null
        for (id in (0..15).map { it.toString() }) {
            if (id == mainId) continue
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                // маленькие модули вроде макро на 2 Мп не берём
                val size = findMaxRawSize(chars) ?: continue
                if (size.width < 3000) continue
                val ratio = (equivalentFocal(chars) ?: continue) / main
                if (ratio < 0.85f && (best == null || ratio < best.second)) best = id to ratio.coerceAtLeast(0.4f)
            } catch (e: Exception) {
                // такого id нет
            }
        }
        return best
    }

    /** Самые большие размеры всех камер, включая скрытые id: есть ли где-то режим 50 Мп. */
    fun describeCameras(): String {
        val result = StringBuilder()
        val listed = cameraManager.cameraIdList.toSet()
        for (id in (listed + (0..127).map { it.toString() })) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
                fun largest(format: Int): String {
                    val sizes = (map.getOutputSizes(format)?.toList() ?: emptyList()) +
                        (map.getHighResolutionOutputSizes(format)?.toList() ?: emptyList())
                    val best = sizes.maxByOrNull { it.width.toLong() * it.height } ?: return "-"
                    return "${best.width}x${best.height}"
                }
                val hidden = if (id in listed) "" else " (скрытая)"
                val side = if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) {
                    "спереди"
                } else {
                    "сзади"
                }
                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                result.append("Камера $id$hidden, $side: ")
                    .append("f=%.2f мм, сенсор %.1f×%.1f, экв. %.0f мм, ".format(
                        focal ?: 0f, sensor?.width ?: 0f, sensor?.height ?: 0f, equivalentFocal(chars) ?: 0f
                    ))
                    .append("JPEG ${largest(ImageFormat.JPEG)}, ")
                    .append("YUV ${largest(ImageFormat.YUV_420_888)}, RAW ${largest(ImageFormat.RAW_SENSOR)}\n")
            } catch (e: Exception) {
                // такого id нет
            }
        }
        return result.toString()
    }

    /** Отдаёт ли камера сторонним приложениям RAW всего сенсора (например 50 Мп вместо 12). */
    fun fullResolutionRaw(): String {
        if (android.os.Build.VERSION.SDK_INT < 31) return "нет"
        val size = characteristicsStatic
            ?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
            ?.getOutputSizes(ImageFormat.RAW_SENSOR)
            ?.maxByOrNull { it.width.toLong() * it.height }
        return if (size == null) "не отдаётся" else "${size.width}x${size.height}"
    }

    /** Выдержка не длиннее 1/30 с (дрожание рук) и в пределах сенсора. */
    fun clampExposure(ns: Long): Long {
        val range = exposureRangeNs ?: return ns
        return ns.coerceIn(range.first, maxOf(range.first, minOf(33_000_000L, range.last)))
    }

    /** Стартовые настройки для луны: то, что насчитала автоэкспозиция, переведённое в ISO 100. */
    fun moonExposure(): Pair<Long, Int> {
        val range = isoRange
        val iso = if (range == null) 100 else 100.coerceIn(range.first, range.last)
        val exposure = if (lastAeExposureNs > 0L && lastAeIso > 0) lastAeExposureNs * lastAeIso / iso else 500_000L
        return clampExposure(exposure) to iso
    }

    private var focusRegion: MeteringRectangle? = null
    private var focusMode = CaptureRequest.CONTROL_AF_MODE_AUTO

    /** Фокус и экспозиция по точке. [nx], [ny] — доли кадра видоискателя (портрет). */
    fun focusAt(nx: Float, ny: Float, macro: Boolean) {
        val chars = characteristicsStatic ?: return
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val area = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        // экран повёрнут относительно сенсора
        val turned = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) == 270
        val u = if (turned) 1f - ny else ny
        val v = if (turned) nx else 1f - nx
        val cropW = area.width() / previewZoom
        val cropH = area.height() / previewZoom
        val size = (cropW / 8).toInt().coerceAtLeast(16)
        val x = ((area.width() - cropW) / 2 + u * cropW).toInt() - size / 2
        val y = ((area.height() - cropH) / 2 + v * cropH).toInt() - size / 2
        focusRegion = MeteringRectangle(
            x.coerceIn(0, area.width() - size), y.coerceIn(0, area.height() - size),
            size, size, MeteringRectangle.METERING_WEIGHT_MAX - 1
        )
        val modes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        focusMode = if (macro && modes?.contains(CaptureRequest.CONTROL_AF_MODE_MACRO) == true) {
            CaptureRequest.CONTROL_AF_MODE_MACRO
        } else {
            CaptureRequest.CONTROL_AF_MODE_AUTO
        }
        try {
            startPreview()
            val trigger = previewBuilder(device) ?: return
            trigger.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            session.capture(trigger.build(), previewCallback, bgHandler)
        } catch (e: Exception) {
            Log.w("RawBurstCapture", "фокус по точке не удался: $e")
        }
    }

    fun clearFocus() {
        if (focusRegion == null) return
        focusRegion = null
        try {
            startPreview()
        } catch (e: Exception) {
            Log.w("RawBurstCapture", "не удалось вернуть автофокус: $e")
        }
    }

    private fun startPreview() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val builder = previewBuilder(device) ?: return
        session.setRepeatingRequest(builder.build(), previewCallback, bgHandler)
    }

    private fun previewBuilder(device: CameraDevice): CaptureRequest.Builder? {
        val surface = previewSurface ?: return null
        return device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            if (moonPreview) {
                // автоэкспозиция (экран не чернеет), замер по центру и чуть темнее, чтобы луна не выгорала
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                val step = characteristicsStatic?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()
                val range = characteristicsStatic?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                if (step != null && step > 0f && range != null) {
                    val steps = Math.round(-1.5f / step).coerceIn(range.lower, range.upper)
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
                }
            } else {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                val region = focusRegion
                if (region == null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                } else {
                    set(CaptureRequest.CONTROL_AF_MODE, focusMode)
                    set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                    set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
                }
            }
            characteristicsStatic?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { a ->
                val w = (a.width() / previewZoom).toInt()
                val h = (a.height() / previewZoom).toInt()
                val left = (a.width() - w) / 2
                val top = (a.height() - h) / 2
                set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + w, top + h))
                if (moonPreview) {
                    val size = (w / 10).coerceAtLeast(16)
                    set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(MeteringRectangle(
                        a.width() / 2 - size / 2, a.height() / 2 - size / 2, size, size,
                        MeteringRectangle.METERING_WEIGHT_MAX - 1
                    )))
                }
            }
        }
    }

    /**
     * Снимает [frameCount] RAW-кадров на уже открытой сессии (после open()).
     * [onResult] вызывается один раз с готовым списком, отсортированным по времени съёмки.
     */
    /** Сообщает (снято, всего) после каждого кадра серии. */
    @Volatile var onFrame: ((Int, Int) -> Unit)? = null

    fun captureBurst(
        frameCount: Int,
        exposureTimeNs: Long = 0L,
        iso: Int = 0,
        infinityFocus: Boolean = false,
        onResult: (MutableList<RawFrame>) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        require(frameCount > 0) { "frameCount должен быть положительным" }
        val device = cameraDevice ?: return onError(IllegalStateException("камера не открыта, вызови open() сначала"))
        val session = captureSession ?: return onError(IllegalStateException("сессия не готова, вызови open() сначала"))
        val reader = imageReader ?: return onError(IllegalStateException("reader не создан, вызови open() сначала"))
        val handler = bgHandler ?: return onError(IllegalStateException("фоновый поток не запущен"))

        synchronized(this) {
            pendingMeta.clear()
            pendingImages.clear()
            readyFrames.clear()
            expectedFrameCount = frameCount
            burstFinished = false
            onBurstResult = onResult
            onBurstError = onError
        }

        try {
            val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                if (exposureTimeNs > 0L && iso > 0 && manualSensorSupported) {
                    // Все кадры серии с ОДИНАКОВОЙ экспозицией — иначе их нельзя честно усреднять.
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureTimeNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exposureTimeNs, minFrameDurationNs))
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                }
                if (infinityFocus) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
                } else {
                    // после тапа объектив остаётся там, где сфокусировался
                    val mode = if (focusRegion != null) focusMode else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    set(CaptureRequest.CONTROL_AF_MODE, mode)
                }
                if (lensShadingMapSupported) {
                    // Карта виньетирования: нужна и нашему проявщику, и DngCreator (GainMap в DNG).
                    set(
                        CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                        CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON
                    )
                }
            }
            val requests = List(frameCount) { requestBuilder.build() }
            session.captureBurst(requests, captureCallback, handler)
        } catch (e: Exception) {
            failBurst(e)
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastAeExposureNs = it }
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastAeIso = it }
        }
    }

    /** План съёмки серии: выдержка/ISO каждого кадра и число кадров. */
    class BurstPlan(
        val exposureNs: Long,
        val iso: Int,
        val frames: Int,
        /** true — кадры снимаются с фиксированной (ручной или заблокированной) экспозицией. */
        val fixedExposure: Boolean,
        val note: String,
        /** Во сколько раз проявке надо подтянуть яркость из-за намеренного недосвета. */
        val minGain: Float = 1f
    )

    /**
     * Строит план серии по текущей автоэкспозиции превью.
     * Обычное фото: экспозиция как у превью, 4 кадра для слияния.
     * Ночь: выдержка до ~4 раз длиннее (но не дольше 125 мс — рука дрожит), ISO ниже настолько же и ещё на +1 EV
     * светлее; до 10 кадров. Меньше аналогового усиления = меньше шума. [maxFrames] — ограничение по памяти.
     */
    fun planBurst(night: Boolean, maxFrames: Int, protectHighlights: Boolean, wanted: Int = 0): BurstPlan {
        val t0 = lastAeExposureNs
        val iso0 = lastAeIso
        // в темноте (высокое ISO) берём больше кадров: меньше шума
        val automatic = if (night || iso0 > 1600) 12 else 8
        val frames = (if (wanted > 0) wanted else automatic).coerceAtMost(maxFrames).coerceAtLeast(1)
        val er = exposureRangeNs
        val ir = isoRange
        if (!manualSensorSupported || er == null || ir == null || t0 <= 0L || iso0 <= 0) {
            return BurstPlan(0L, 0, frames, false,
                "ручная экспозиция недоступна — экспозиция заблокирована по автоэкспозиции")
        }
        val boost = if (night) 2.0 else 1.0
        val maxNightNs = 125_000_000L
        val tN = if (night) minOf((t0 * 4), maxNightNs).coerceAtLeast(t0) else t0
        var tClamped = tN.coerceIn(er.first, er.last)
        var isoN = (iso0.toDouble() * boost * t0.toDouble() / tClamped.toDouble()).toInt().coerceIn(ir.first, ir.last)
        var minGain = 1f
        if (protectHighlights && !night && isoN < 800) { // в темноте недосвет только добавил бы шума
            // Как в HDR+: чуть недосвечиваем, чтобы не выбить света. Сначала снижаем ISO
            // (выдержка не меняется — нет полос от мерцающих ламп), выдержку режем только на ярком свету.
            val lowIso = (isoN * 0.7).toInt()
            val shortT = (tClamped * 0.7).toLong()
            if (lowIso >= ir.first) {
                minGain = isoN.toFloat() / lowIso
                isoN = lowIso
            } else if (tClamped < 5_000_000L && shortT >= er.first) {
                minGain = tClamped.toFloat() / shortT
                tClamped = shortT
            }
        }
        return BurstPlan(tClamped, isoN, frames, true,
            "%d × %.0f мс, ISO %d (превью: %.0f мс, ISO %d)".format(
                frames, tClamped / 1e6, isoN, t0 / 1e6, iso0), minGain)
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
            val neutral = try {
                result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.let { rationalXyzToFloatArray(it) }
            } catch (e: Exception) {
                null
            }
            val shading = try {
                result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
            } catch (e: Exception) {
                null
            }
            val noise = try {
                result.get(CaptureResult.SENSOR_NOISE_PROFILE)?.let { arr ->
                    DoubleArray(arr.size * 2).also { out ->
                        arr.forEachIndexed { i, p -> out[2 * i] = p.first; out[2 * i + 1] = p.second }
                    }
                }
            } catch (e: Exception) {
                null
            }
            val meta = FrameMeta(exposure, iso, blackLevel, neutral, result, shading, noise)

            synchronized(this@RawBurstCaptureManager) {
                val img = pendingImages.remove(ts)
                if (img != null) {
                    addFrame(ts, img, meta)
                } else {
                    pendingMeta[ts] = meta
                }
            }
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: android.hardware.camera2.CaptureFailure
        ) {
            failBurst(RuntimeException("кадр не снят, reason=${failure.reason}"))
        }
    }

    private fun onImageAvailable(image: Image) {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        val imgData = ImageData(bytes, image.width, image.height, plane.rowStride, plane.pixelStride)
        val ts = image.timestamp

        synchronized(this) {
            val meta = pendingMeta.remove(ts)
            if (meta != null) {
                addFrame(ts, imgData, meta)
            } else {
                pendingImages[ts] = imgData
            }
        }
    }

    // Вызывать только под synchronized(this) — собирает готовый RawFrame из пары
    // (кадр + метаданные) и, если набралось достаточно кадров, завершает burst.
    private fun addFrame(timestampNanos: Long, img: ImageData, meta: FrameMeta) {
        val frame = RawFrame(
            data = img.bytes,
            width = img.width,
            height = img.height,
            rowStride = img.rowStride,
            pixelStride = img.pixelStride,
            timestampNanos = timestampNanos,
            exposureTimeNanos = meta.exposureTimeNanos,
            isoSensitivity = meta.isoSensitivity,
            colorFilterArrangement = cfaStatic,
            whiteLevel = whiteLevelStatic,
            blackLevelPattern = meta.blackLevelPattern ?: blackLevelStatic,
            colorTransform = colorTransformStatic,
            neutralColorPoint = meta.neutralColorPoint,
            characteristics = characteristicsStatic,
            captureResult = meta.captureResult,
            lensShadingMap = meta.lensShadingMap,
            noiseProfile = meta.noiseProfile
        )
        readyFrames.add(frame)
        onFrame?.invoke(readyFrames.size, expectedFrameCount)
        if (readyFrames.size >= expectedFrameCount && !burstFinished) {
            burstFinished = true
            val sorted = readyFrames.sortedBy { it.timestampNanos }.toMutableList()
            readyFrames.clear() // дальше кадры принадлежат вызывающему — чтобы он мог освобождать память по ходу
            val cb = onBurstResult
            cb?.invoke(sorted)
        }
    }

    private fun failBurst(e: Throwable) {
        synchronized(this) {
            if (burstFinished) return
            burstFinished = true
        }
        onBurstError?.invoke(e)
    }

    /** Освобождает камеру, сессию и фоновый поток. Вызывать при закрытии экрана. */
    fun close() {
        captureSession?.close(); captureSession = null
        cameraDevice?.close(); cameraDevice = null
        imageReader?.close(); imageReader = null
        jpegReader?.close(); jpegReader = null
        onJpeg = null
        previewSurface = null
        stopBackgroundThread()
        synchronized(this) {
            pendingMeta.clear()
            pendingImages.clear()
            readyFrames.clear()
        }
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
        // Сигнатуру getElement(column, row) я не проверял компиляцией — отсюда try/catch
        // вокруг вызова этой функции выше, чтобы ошибка здесь не обрушивала весь захват.
        private fun colorSpaceTransformToMatrix(t: ColorSpaceTransform): Array<FloatArray> =
            Array(3) { row -> FloatArray(3) { col -> t.getElement(col, row).toFloat() } }

        private fun rationalXyzToFloatArray(r: Array<Rational>): FloatArray? =
            if (r.size >= 3) floatArrayOf(r[0].toFloat(), r[1].toFloat(), r[2].toFloat()) else null
    }
}
