package com.lumiamoon.camera.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import com.lumiamoon.camera.physics.SensorCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Manages Android Camera2 API preview, hardware capability querying,
 * live AE metering telemetry, and constant-memory streaming burst capture
 * supporting up to 400 sharp handheld samples.
 */
class Camera2Controller(
    private val context: Context,
    private val onTelemetry: (exposureNs: Long, iso: Int, luma01: Double) -> Unit
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraId: String? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    @Volatile
    private var cancelBurstFlag = false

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

    private var lastFrameDeferred: CompletableDeferred<ByteArray>? = null
    private var frameCountTick = 0

    fun requestCancelBurst() {
        cancelBurstFlag = true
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
        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        val chosenJpeg = chooseReasonableSize(jpegSizes, targetMax = 1600)

        imageReader = ImageReader.newInstance(
            chosenJpeg.width,
            chosenJpeg.height,
            ImageFormat.JPEG,
            4
        ).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                val buffer = img.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                img.close()
                lastFrameDeferred?.complete(bytes)
            }, bgHandler)
        }

        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                cameraDevice = camera
                createPreviewSession(camera, textureView, chosenJpeg)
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

    private fun createPreviewSession(camera: CameraDevice, textureView: TextureView, jpegSize: Size) {
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(minOf(jpegSize.width, 1280), minOf(jpegSize.height, 960))
        val previewSurface = Surface(texture)
        val captureSurface = imageReader!!.surface

        camera.createCaptureSession(
            listOf(previewSurface, captureSurface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(previewSurface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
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
                            val approxLuma = (0.18 * (10_000_000.0 / maxOf(exp, 1_000_000L))).coerceIn(0.008, 0.35)
                            onTelemetry(exp, iso, approxLuma)
                        }
                    }, bgHandler)
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {}
            },
            bgHandler
        )
    }

    /**
     * Streams up to 400 handheld frames one-by-one into [onFrameBytes] so RAM usage stays constant.
     * Can be stopped cleanly mid-burst via [requestCancelBurst].
     */
    suspend fun captureBurstStreaming(
        frameCount: Int,
        targetExposureNs: Long,
        targetIso: Int,
        onFrameBytes: suspend (done: Int, total: Int, bytes: ByteArray) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        val camera = cameraDevice ?: return@withContext 0
        val session = captureSession ?: return@withContext 0
        val targetSurface = imageReader?.surface ?: return@withContext 0

        cancelBurstFlag = false
        var captured = 0

        for (i in 0 until frameCount) {
            if (cancelBurstFlag) break
            val deferred = CompletableDeferred<ByteArray>()
            lastFrameDeferred = deferred

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(targetSurface)
                set(CaptureRequest.JPEG_QUALITY, 94.toByte())
                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                if (capabilities.hasOis) {
                    set(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                }
                if (capabilities.supportsManualExposure) {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExposureNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 2)
                }
            }

            session.capture(builder.build(), null, bgHandler)
            val bytes = deferred.await()
            captured++
            onFrameBytes(captured, frameCount, bytes)
        }
        captured
    }

    private fun chooseReasonableSize(sizes: List<Size>, targetMax: Int): Size {
        if (sizes.isEmpty()) return Size(1280, 720)
        return sizes
            .filter { maxOf(it.width, it.height) <= targetMax }
            .maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { abs(maxOf(it.width, it.height) - targetMax) }!!
    }

    fun release() {
        cancelBurstFlag = true
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        imageReader?.close()
        imageReader = null
        bgThread?.quitSafely()
        bgThread = null
    }
}
