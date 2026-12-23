package com.lumiamoon.camera.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import com.lumiamoon.camera.physics.SensorCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

data class YuvFrameData(
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
    val width: Int,
    val height: Int,
    val yRowStride: Int,
    val uvRowStride: Int,
    val uvPixelStride: Int
)

/**
 * Video-rate Camera2 burst controller.
 * Streams uncompressed YUV_420_888 frames using setRepeatingRequest (24–30+ fps,
 * just like recording video) instead of slow TEMPLATE_STILL_CAPTURE JPEG calls.
 */
class Camera2Controller(
    private val context: Context,
    private val onTelemetry: (exposureNs: Long, iso: Int, luma01: Double) -> Unit
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraId: String? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var yuvReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var targetFpsRange: Range<Int> = Range(24, 30)

    @Volatile
    private var burstActive = false
    @Volatile
    private var burstTargetCount = 0
    @Volatile
    private var burstCapturedCount = 0
    @Volatile
    private var burstStartMs = 0L

    private var burstCallback: ((done: Int, total: Int, fps: Double, frame: YuvFrameData) -> Unit)? = null
    private var burstDoneDeferred: CompletableDeferred<Int>? = null

    var capabilities: SensorCapabilities = SensorCapabilities(
        minExposureNs = 100_000L,
        maxExposureNs = 1_000_000_000L,
        minIso = 100,
        maxIso = 1600,
        apertureFNumber = 1.8f,
        focalLengthMm = 4.0f,
        hasOis = false,
        hardwareLevelLabel = "UNKNOWN",
        supportsManualExposure = false
    )
        private set

    private var frameCountTick = 0

    fun requestCancelBurst() {
        if (burstActive) {
            burstActive = false
            burstDoneDeferred?.complete(burstCapturedCount)
        }
    }

    fun start(textureView: TextureView) {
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
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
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
            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
            val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()

            // Pick best video-rate burst range (prefer 24–30 fps)
            targetFpsRange = fpsRanges
                .filter { it.upper >= 24 }
                .minByOrNull { abs(it.lower - 24) + abs(it.upper - 30) }
                ?: fpsRanges.lastOrNull()
                ?: Range(15, 30)

            val manualSupported = caps.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
            )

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
                hasOis = oisModes?.contains(
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                ) == true,
                hardwareLevelLabel = hwLabel,
                supportsManualExposure = manualSupported
            )
            break
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(textureView: TextureView) {
        val id = cameraId ?: return
        val chars = manager.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        // 1280x720 hits reliable 24–30 fps stacking speed even on mid-range phones
        val chosenYuv = chooseReasonableSize(yuvSizes, targetMax = 1280)

        yuvReader = ImageReader.newInstance(
            chosenYuv.width,
            chosenYuv.height,
            ImageFormat.YUV_420_888,
            4
        ).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (!burstActive) return@setOnImageAvailableListener
                    if (burstCapturedCount >= burstTargetCount) {
                        burstActive = false
                        burstDoneDeferred?.complete(burstCapturedCount)
                        return@setOnImageAvailableListener
                    }

                    val yBuf = img.planes[0].buffer
                    val uBuf = img.planes[1].buffer
                    val vBuf = img.planes[2].buffer

                    val yBytes = ByteArray(yBuf.remaining()).also { yBuf.get(it) }
                    val uBytes = ByteArray(uBuf.remaining()).also { uBuf.get(it) }
                    val vBytes = ByteArray(vBuf.remaining()).also { vBuf.get(it) }

                    val frame = YuvFrameData(
                        y = yBytes,
                        u = uBytes,
                        v = vBytes,
                        width = img.width,
                        height = img.height,
                        yRowStride = img.planes[0].rowStride,
                        uvRowStride = img.planes[1].rowStride,
                        uvPixelStride = img.planes[1].pixelStride
                    )

                    burstCapturedCount++
                    val elapsedSec = maxOf((System.currentTimeMillis() - burstStartMs) / 1000.0, 0.05)
                    val fps = burstCapturedCount / elapsedSec
                    burstCallback?.invoke(burstCapturedCount, burstTargetCount, fps, frame)

                    if (burstCapturedCount >= burstTargetCount) {
                        burstActive = false
                        burstDoneDeferred?.complete(burstCapturedCount)
                    }
                } finally {
                    img.close()
                }
            }, bgHandler)
        }

        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                cameraDevice = camera
                createPreviewSession(camera, textureView, chosenYuv)
            }
            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                cameraDevice = null
            }
            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                cameraDevice = null
            }
        }, bgHandler)
    }

    private fun createPreviewSession(camera: CameraDevice, textureView: TextureView, yuvSize: Size) {
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(yuvSize.width, yuvSize.height)
        val pSurface = Surface(texture)
        previewSurface = pSurface
        val ySurface = yuvReader!!.surface

        camera.createCaptureSession(
            listOf(pSurface, ySurface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    startPreviewRepeating()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {}
            },
            bgHandler
        )
    }

    private fun startPreviewRepeating() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurface = previewSurface ?: return

        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(pSurface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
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
                val approxLuma = if (exp < 2_000_000L) 0.22
                else (0.18 * (10_000_000.0 / maxOf(exp, 1_000_000L))).coerceIn(0.008, 0.35)
                onTelemetry(exp, iso, approxLuma)
            }
        }, bgHandler)
    }

    /**
     * Streams frames at video rate (24–30+ fps) using setRepeatingRequest(TEMPLATE_RECORD)
     * directly into the YUV_420_888 ImageReader until [frameCount] frames arrive or cancelled.
     */
    suspend fun captureVideoBurstStreaming(
        frameCount: Int,
        targetExposureNs: Long,
        targetIso: Int,
        isDaylightAuto: Boolean,
        isManual: Boolean,
        onFrame: (done: Int, total: Int, fps: Double, frame: YuvFrameData) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        val camera = cameraDevice ?: return@withContext 0
        val session = captureSession ?: return@withContext 0
        val pSurface = previewSurface ?: return@withContext 0
        val ySurface = yuvReader?.surface ?: return@withContext 0

        val deferred = CompletableDeferred<Int>()
        burstDoneDeferred = deferred
        burstCallback = onFrame
        burstTargetCount = frameCount
        burstCapturedCount = 0
        burstStartMs = System.currentTimeMillis()
        burstActive = true

        val burstReq = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(pSurface)
            addTarget(ySurface)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            if (capabilities.hasOis) {
                set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
            }
            if (capabilities.supportsManualExposure && (isManual || !isDaylightAuto)) {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExposureNs)
                set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
                // Keep frame duration fast enough for 24–30 fps when shutter is short
                val minFrameDur = maxOf(targetExposureNs, 1_000_000_000L / 30L)
                set(CaptureRequest.SENSOR_FRAME_DURATION, minFrameDur)
            } else {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, if (isDaylightAuto) -1 else 2)
            }
        }.build()

        session.setRepeatingRequest(burstReq, null, bgHandler)
        val count = deferred.await()
        burstActive = false
        burstCallback = null

        // Restore normal viewfinder preview immediately after burst completes
        startPreviewRepeating()
        count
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
        burstDoneDeferred?.complete(burstCapturedCount)
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        yuvReader?.close()
        yuvReader = null
        previewSurface?.release()
        previewSurface = null
        bgThread?.quitSafely()
        bgThread = null
    }
}
