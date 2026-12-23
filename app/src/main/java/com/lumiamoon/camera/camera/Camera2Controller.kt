package com.lumiamoon.camera.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import com.lumiamoon.camera.physics.SensorCapabilities
import com.lumiamoon.camera.processing.RawFrameData
import kotlinx.coroutines.CompletableDeferred
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlin.math.abs

data class YuvFrameData(
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
    val width: Int,
    val height: Int,
    val yRowStride: Int,
    val uRowStride: Int,
    val vRowStride: Int,
    val uPixelStride: Int,
    val vPixelStride: Int
)

/**
 * Rock-solid Camera2 controller:
 * - Safe lifecycle open/close (survives app switch & screen lock)
 * - Proper sensor orientation & aspect-ratio TextureView matrix (no stretching/sideways preview)
 * - Non-blocking Channel-based video-rate YUV_420_888 burst (24–30+ fps)
 * - Live manual exposure preview updates + tap-to-focus/meter
 */
class Camera2Controller(
    private val context: Context,
    private val onTelemetry: (exposureNs: Long, iso: Int, luma01: Double) -> Unit
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraId: String? = null
    private var sensorActiveArray: Rect? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var yuvReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var rawCfaPattern: Int = CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
    private var rawBlackLevel: FloatArray = floatArrayOf(64f, 64f, 64f, 64f)
    private var rawWhiteLevel: Float = 1023f
    private var lastRGain: Float = 1.6f
    private var lastGGain: Float = 1.0f
    private var lastBGain: Float = 1.5f
    // Mild default sRGB separation matrix used until Camera2 reports live COLOR_CORRECTION_TRANSFORM
    private var lastCcm: FloatArray = floatArrayOf(
        1.55f, -0.45f, -0.10f,
        -0.18f, 1.32f, -0.14f,
        -0.06f, -0.42f, 1.48f
    )
    private var bgHandler: Handler? = null
    private var activeTextureView: TextureView? = null
    private var chosenSize: Size = Size(1280, 720)

    private var targetFpsRange: Range<Int> = Range(24, 30)

    @Volatile
    private var burstActive = false
    @Volatile
    private var burstTargetCount = 0
    @Volatile
    private var burstCapturedCount = 0
    @Volatile
    private var burstStartMs = 0L

    private var frameChannel: Channel<YuvFrameData>? = null
    private var rawChannel: Channel<RawFrameData>? = null
    @Volatile
    private var rawBurstActive = false

    var capabilities: SensorCapabilities = SensorCapabilities(
        minExposureNs = 100_000L,
        maxExposureNs = 1_000_000_000L,
        minIso = 100,
        maxIso = 1600,
        apertureFNumber = 1.8f,
        focalLengthMm = 4.0f,
        sensorOrientation = 90,
        hasOis = false,
        hardwareLevelLabel = "UNKNOWN",
        supportsManualExposure = false
    )
        private set

    private var frameCountTick = 0

    fun requestCancelBurst() {
        burstActive = false
        rawBurstActive = false
        frameChannel?.close()
        rawChannel?.close()
    }

    fun start(textureView: TextureView) {
        release()
        activeTextureView = textureView
        bgThread = HandlerThread("LumiaMoonCamBg").apply { start() }
        bgHandler = Handler(bgThread!!.looper)
        queryBackCamera()
        if (textureView.isAvailable) {
            openCamera(textureView)
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    openCamera(textureView)
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    configureTransform(textureView, chosenSize)
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
    }

    private fun queryBackCamera() {
        for (id in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            cameraId = id
            sensorActiveArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
            val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            val orient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()

            targetFpsRange = fpsRanges
                .filter { it.upper >= 24 }
                .minByOrNull { abs(it.lower - 24) + abs(it.upper - 30) }
                ?: fpsRanges.lastOrNull()
                ?: Range(15, 30)

            val manualSupported = caps.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
            )
            val rawCapable = caps.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW
            )
            rawCfaPattern = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
                ?: CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
            val blPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            if (blPattern != null) {
                rawBlackLevel = floatArrayOf(
                    blPattern.getOffsetForIndex(0, 0).toFloat(),
                    blPattern.getOffsetForIndex(1, 0).toFloat(),
                    blPattern.getOffsetForIndex(0, 1).toFloat(),
                    blPattern.getOffsetForIndex(1, 1).toFloat()
                )
            }
            rawWhiteLevel = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()

            val hwLabel = when (hwLevel) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                else -> "LEGACY"
            }

            capabilities = SensorCapabilities(
                minExposureNs = expRange?.lower ?: 100_000L,
                maxExposureNs = expRange?.upper ?: 1_000_000_000L,
                minIso = isoRange?.lower ?: 100,
                maxIso = isoRange?.upper ?: 1600,
                apertureFNumber = apertures?.firstOrNull() ?: 1.8f,
                focalLengthMm = focals?.firstOrNull() ?: 4.0f,
                sensorOrientation = orient,
                hasOis = oisModes?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true,
                hardwareLevelLabel = hwLabel,
                supportsManualExposure = manualSupported,
                supportsRawSensor = rawCapable
            )
            break
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(textureView: TextureView) {
        val id = cameraId ?: return
        val handler = bgHandler ?: return
        val chars = manager.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        chosenSize = chooseReasonableSize(yuvSizes, targetMax = 1280)

        val rawSizes = if (capabilities.supportsRawSensor) {
            map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty()
        } else emptyList()
        if (rawSizes.isNotEmpty()) {
            val chosenRaw = rawSizes.maxByOrNull { it.width * it.height }!!
            rawReader = ImageReader.newInstance(
                chosenRaw.width,
                chosenRaw.height,
                ImageFormat.RAW_SENSOR,
                3
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        if (!rawBurstActive) return@setOnImageAvailableListener
                        if (burstCapturedCount >= burstTargetCount) {
                            rawBurstActive = false
                            rawChannel?.close()
                            return@setOnImageAvailableListener
                        }
                        val p0 = img.planes[0]
                        val buf = p0.buffer.order(ByteOrder.LITTLE_ENDIAN)
                        val shortCount = buf.remaining() / 2
                        val shorts = ShortArray(shortCount)
                        buf.asShortBuffer().get(shorts)

                        val frame = RawFrameData(
                            pixels = shorts,
                            width = img.width,
                            height = img.height,
                            rowStridePixels = p0.rowStride / 2,
                            cfaPattern = rawCfaPattern,
                            blackLevel = rawBlackLevel.copyOf(),
                            whiteLevel = rawWhiteLevel,
                            rGain = lastRGain,
                            gGain = lastGGain,
                            bGain = lastBGain,
                            ccm3x3 = lastCcm.copyOf()
                        )
                        if (rawChannel?.trySend(frame)?.isSuccess == true) {
                            burstCapturedCount++
                            if (burstCapturedCount >= burstTargetCount) {
                                rawBurstActive = false
                                rawChannel?.close()
                            }
                        }
                    } finally {
                        img.close()
                    }
                }, handler)
            }
        } else {
            rawReader = null
        }

        yuvReader = ImageReader.newInstance(
            chosenSize.width,
            chosenSize.height,
            ImageFormat.YUV_420_888,
            4
        ).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (!burstActive) return@setOnImageAvailableListener
                    if (burstCapturedCount >= burstTargetCount) {
                        burstActive = false
                        frameChannel?.close()
                        return@setOnImageAvailableListener
                    }

                    val p0 = img.planes[0]
                    val p1 = img.planes[1]
                    val p2 = img.planes[2]

                    val yBytes = ByteArray(p0.buffer.remaining()).also { p0.buffer.get(it) }
                    val uBytes = ByteArray(p1.buffer.remaining()).also { p1.buffer.get(it) }
                    val vBytes = ByteArray(p2.buffer.remaining()).also { p2.buffer.get(it) }

                    val frame = YuvFrameData(
                        y = yBytes,
                        u = uBytes,
                        v = vBytes,
                        width = img.width,
                        height = img.height,
                        yRowStride = p0.rowStride,
                        uRowStride = p1.rowStride,
                        vRowStride = p2.rowStride,
                        uPixelStride = p1.pixelStride,
                        vPixelStride = p2.pixelStride
                    )

                    if (frameChannel?.trySend(frame)?.isSuccess == true) {
                        burstCapturedCount++
                        if (burstCapturedCount >= burstTargetCount) {
                            burstActive = false
                            frameChannel?.close()
                        }
                    }
                } finally {
                    img.close()
                }
            }, handler)
        }

        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    configureTransform(textureView, chosenSize)
                    createPreviewSession(camera, textureView, chosenSize)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, handler)
        } catch (_: Exception) {
        }
    }

    private fun configureTransform(textureView: TextureView, previewSize: Size) {
        val viewW = textureView.width.toFloat()
        val viewH = textureView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return

        val matrix = Matrix()
        val rot = capabilities.sensorOrientation
        val bufW = if (rot == 90 || rot == 270) previewSize.height.toFloat() else previewSize.width.toFloat()
        val bufH = if (rot == 90 || rot == 270) previewSize.width.toFloat() else previewSize.height.toFloat()

        val scale = maxOf(viewW / bufW, viewH / bufH)
        val scaledW = bufW * scale
        val scaledH = bufH * scale
        val dx = (viewW - scaledW) / 2f
        val dy = (viewH - scaledH) / 2f

        matrix.setScale(scaledW / viewW, scaledH / viewH)
        matrix.postTranslate(dx, dy)
        textureView.post { textureView.setTransform(matrix) }
    }

    private fun createPreviewSession(camera: CameraDevice, textureView: TextureView, yuvSize: Size) {
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(yuvSize.width, yuvSize.height)
        val pSurface = Surface(texture)
        previewSurface = pSurface
        val ySurface = yuvReader?.surface ?: return

        val surfaces = mutableListOf(pSurface, ySurface)
        rawReader?.surface?.let { surfaces.add(it) }

        try {
            camera.createCaptureSession(
                surfaces,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        updatePreview(manualEnabled = false, manualExposureNs = 0L, manualIso = 0)
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {}
                },
                bgHandler
            )
        } catch (_: Exception) {
        }
    }

    fun updatePreview(manualEnabled: Boolean, manualExposureNs: Long, manualIso: Int) {
        if (burstActive) return
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurface = previewSurface ?: return
        val handler = bgHandler ?: return

        try {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
                if (manualEnabled && capabilities.supportsManualExposure && manualExposureNs > 0L) {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualExposureNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, manualIso.coerceIn(capabilities.minIso, capabilities.maxIso))
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                }
            }.build()

            session.setRepeatingRequest(req, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    frameCountTick++
                    if (frameCountTick % 8 != 0) return
                    val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 33_000_000L
                    val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 400
                    result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { gains ->
                        val gMid = maxOf(0.01f, (gains.greenEven + gains.greenOdd) * 0.5f)
                        // Normalize gains relative to green so overall exposure stays neutral
                        lastRGain = (gains.red / gMid).coerceIn(0.8f, 3.5f)
                        lastGGain = 1.0f
                        lastBGain = (gains.blue / gMid).coerceIn(0.8f, 3.5f)
                    }
                    result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { ccm ->
                        val m = FloatArray(9)
                        var idx = 0
                        var valid = true
                        for (row in 0..2) {
                            var rowSum = 0f
                            for (col in 0..2) {
                                // Android ColorSpaceTransform.getElement takes (column, row)
                                val rat = ccm.getElement(col, row)
                                val v = if (rat.denominator != 0) rat.toFloat() else (if (row == col) 1f else 0f)
                                if (!v.isFinite()) { valid = false }
                                m[idx++] = v
                                rowSum += v
                            }
                            if (rowSum < 0.25f || rowSum > 2.5f) valid = false
                        }
                        if (valid) lastCcm = m
                    }
                    val approxLuma = if (exp < 2_000_000L) 0.22
                    else (0.18 * (10_000_000.0 / maxOf(exp, 1_000_000L))).coerceIn(0.008, 0.35)
                    onTelemetry(exp, iso, approxLuma)
                }
            }, handler)
        } catch (_: Exception) {
        }
    }

    fun triggerFocusAndMeter(normX: Float, normY: Float) {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurface = previewSurface ?: return
        val activeRect = sensorActiveArray ?: return
        val handler = bgHandler ?: return

        val cx = (normX.coerceIn(0f, 1f) * activeRect.width()).toInt()
        val cy = (normY.coerceIn(0f, 1f) * activeRect.height()).toInt()
        val half = (minOf(activeRect.width(), activeRect.height()) * 0.08f).toInt()
        val rect = Rect(
            (cx - half).coerceAtLeast(0),
            (cy - half).coerceAtLeast(0),
            (cx + half).coerceAtMost(activeRect.width()),
            (cy + half).coerceAtMost(activeRect.height())
        )
        val metering = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX))

        try {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                set(CaptureRequest.CONTROL_AF_REGIONS, metering)
                set(CaptureRequest.CONTROL_AE_REGIONS, metering)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            }.build()
            session.capture(req, null, handler)
        } catch (_: Exception) {
        }
    }

    /**
     * Streams uncompressed YUV frames through a bounded Channel so Camera2 never stalls.
     */
    suspend fun captureVideoBurstStreaming(
        frameCount: Int,
        targetExposureNs: Long,
        targetIso: Int,
        isDaylightAuto: Boolean,
        isManual: Boolean,
        onFrame: suspend (done: Int, total: Int, fps: Double, frame: YuvFrameData) -> Unit
    ): Int = withContext(Dispatchers.Default) {
        val camera = cameraDevice ?: return@withContext 0
        val session = captureSession ?: return@withContext 0
        val pSurface = previewSurface ?: return@withContext 0
        val ySurface = yuvReader?.surface ?: return@withContext 0
        val handler = bgHandler ?: return@withContext 0

        val channel = Channel<YuvFrameData>(capacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        frameChannel = channel
        burstTargetCount = frameCount
        burstCapturedCount = 0
        burstStartMs = System.currentTimeMillis()
        burstActive = true

        val burstReq = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(pSurface)
            addTarget(ySurface)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
            set(CaptureRequest.CONTROL_AWB_LOCK, true)
            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            if (capabilities.hasOis) {
                set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            }
            if (capabilities.supportsManualExposure && (isManual || !isDaylightAuto)) {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExposureNs)
                set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
                set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(targetExposureNs, 1_000_000_000L / 30L))
            } else {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, if (isDaylightAuto) -1 else 2)
            }
        }.build()

        session.setRepeatingRequest(burstReq, null, handler)

        var processed = 0
        for (frame in channel) {
            processed++
            val elapsedSec = maxOf((System.currentTimeMillis() - burstStartMs) / 1000.0, 0.05)
            val fps = processed / elapsedSec
            onFrame(processed, frameCount, fps, frame)
        }

        burstActive = false
        frameChannel = null
        updatePreview(manualEnabled = isManual, manualExposureNs = targetExposureNs, manualIso = targetIso)
        processed
    }

    /**
     * Captures true linear uncompressed ImageFormat.RAW_SENSOR frames for maximum
     * 16-bit-class dynamic range stacking (saves directly into 16-bit linear FITS).
     */
    suspend fun captureRawBurstStreaming(
        frameCount: Int,
        targetExposureNs: Long,
        targetIso: Int,
        isDaylightAuto: Boolean,
        isManual: Boolean,
        onFrame: suspend (done: Int, total: Int, fps: Double, frame: RawFrameData) -> Unit
    ): Int = withContext(Dispatchers.Default) {
        val camera = cameraDevice ?: return@withContext 0
        val session = captureSession ?: return@withContext 0
        val pSurface = previewSurface ?: return@withContext 0
        val rSurface = rawReader?.surface ?: return@withContext 0
        val handler = bgHandler ?: return@withContext 0

        val channel = Channel<RawFrameData>(capacity = 2, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        rawChannel = channel
        burstTargetCount = frameCount
        burstCapturedCount = 0
        burstStartMs = System.currentTimeMillis()
        rawBurstActive = true

        val rawReq = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(pSurface)
            addTarget(rSurface)
            set(CaptureRequest.CONTROL_AWB_LOCK, true)
            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_OFF)
            set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_FAST)
            if (capabilities.hasOis) {
                set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            }
            if (capabilities.supportsManualExposure && (isManual || !isDaylightAuto)) {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExposureNs)
                set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
            } else {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
        }.build()

        session.setRepeatingRequest(rawReq, null, handler)

        var processed = 0
        for (frame in channel) {
            processed++
            val elapsedSec = maxOf((System.currentTimeMillis() - burstStartMs) / 1000.0, 0.05)
            val fps = processed / elapsedSec
            onFrame(processed, frameCount, fps, frame)
        }

        rawBurstActive = false
        rawChannel = null
        updatePreview(manualEnabled = isManual, manualExposureNs = targetExposureNs, manualIso = targetIso)
        processed
    }

    private fun chooseReasonableSize(sizes: List<Size>, targetMax: Int): Size {
        if (sizes.isEmpty()) return Size(1280, 720)
        return sizes
            .filter { maxOf(it.width, it.height) <= targetMax }
            .maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { abs(maxOf(it.width, it.height) - targetMax) }!!
    }

    fun release() {
        burstActive = false
        frameChannel?.close()
        frameChannel = null
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { yuvReader?.close() } catch (_: Exception) {}
        yuvReader = null
        try { rawReader?.close() } catch (_: Exception) {}
        rawReader = null
        try { previewSurface?.release() } catch (_: Exception) {}
        previewSurface = null
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
    }
}
