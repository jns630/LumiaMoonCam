package com.lumiamoon.camera

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.lumiamoon.camera.camera.Camera2Controller
import com.lumiamoon.camera.physics.ExposurePhysics
import com.lumiamoon.camera.physics.ExposurePlan
import com.lumiamoon.camera.physics.ManualSettings
import com.lumiamoon.camera.processing.RawSensorStacker
import com.lumiamoon.camera.processing.StackResult
import com.lumiamoon.camera.processing.StreamingStacker
import com.lumiamoon.camera.storage.MediaStorageHelper
import com.lumiamoon.camera.ui.LumiaCameraScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var cameraController: Camera2Controller
    private var textureViewRef: TextureView? = null

    private var hasPermission = mutableStateOf(false)
    private var dreamFactor = mutableStateOf(0.65f)
    private var manualSettings = mutableStateOf(ManualSettings(enabled = false))
    private var saveFits = mutableStateOf(true)
    private var useRaw16Bit = mutableStateOf(true)
    private var brightnessGain = mutableStateOf(1f)
    private var astroMode = mutableStateOf(false)
    private var catVisionMode = mutableStateOf(false)
    private var isCapturing = mutableStateOf(false)
    private var statusText = mutableStateOf("")
    private var progress = mutableStateOf(0f)
    private var lastThumbnail = mutableStateOf<Bitmap?>(null)
    private var lastSavedUri = mutableStateOf<Uri?>(null)

    private var meteredExpNs = mutableStateOf(33_000_000L)
    private var meteredIso = mutableStateOf(400)
    private var meteredLuma = mutableStateOf(0.06)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission.value = granted
        if (granted) {
            textureViewRef?.let { cameraController.start(it) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        cameraController = Camera2Controller(this) { expNs, iso, luma ->
            meteredExpNs.value = expNs
            meteredIso.value = iso
            meteredLuma.value = luma
        }

        hasPermission.value = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission.value) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }

        setContent {
            if (!hasPermission.value) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Camera permission required for LumiaMoonCam.",
                        color = Color.White,
                        modifier = Modifier.padding(24.dp)
                    )
                }
            } else {
                val plan by remember(
                    meteredExpNs.value,
                    meteredIso.value,
                    meteredLuma.value,
                    dreamFactor.value,
                    manualSettings.value
                ) {
                    derivedStateOf {
                        ExposurePhysics.computePlan(
                            caps = cameraController.capabilities,
                            measuredExposureNs = meteredExpNs.value,
                            measuredIso = meteredIso.value,
                            medianLuma01 = meteredLuma.value,
                            dreamFactor = dreamFactor.value,
                            manual = manualSettings.value
                        )
                    }
                }

                // Live manual preview feedback
                LaunchedEffect(manualSettings.value) {
                    if (!isCapturing.value) {
                        val m = manualSettings.value
                        cameraController.updatePreview(
                            manualEnabled = m.enabled,
                            manualExposureNs = (m.shutterSec * 1_000_000_000.0).toLong(),
                            manualIso = m.iso
                        )
                    }
                }

                LumiaCameraScreen(
                    capabilities = cameraController.capabilities,
                    plan = plan,
                    dreamFactor = dreamFactor.value,
                    manual = manualSettings.value,
                    saveFits = saveFits.value,
                    useRaw16Bit = useRaw16Bit.value,
                    brightnessGain = brightnessGain.value,
                    astroMode = astroMode.value,
                    catVisionMode = catVisionMode.value,
                    isCapturing = isCapturing.value,
                    statusText = statusText.value,
                    progress = progress.value,
                    lastThumbnail = lastThumbnail.value,
                    onDreamChange = { dreamFactor.value = it },
                    onManualChange = { manualSettings.value = it },
                    onToggleFits = { saveFits.value = !saveFits.value },
                    onToggleRaw16Bit = { useRaw16Bit.value = !useRaw16Bit.value },
                    onCycleBrightnessGain = {
                        brightnessGain.value = when (brightnessGain.value) {
                            1f -> 2f
                            2f -> 4f
                            4f -> 10f
                            10f -> 20f
                            else -> 1f
                        }
                    },
                    onToggleAstro = { astroMode.value = !astroMode.value },
                    onToggleCatVision = { catVisionMode.value = !catVisionMode.value },
                    onCaptureClick = { startStackedCapture(plan) },
                    onCancelClick = {
                        cameraController.requestCancelBurst()
                        statusText.value = "Stopping burst & developing..."
                    },
                    onTapToFocus = { nx, ny -> cameraController.triggerFocusAndMeter(nx, ny) },
                    onThumbnailClick = {
                        lastSavedUri.value?.let { uri ->
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, "image/jpeg")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            try { startActivity(intent) } catch (_: Exception) {}
                        }
                    },
                    onPreviewReady = { tv ->
                        textureViewRef = tv
                        cameraController.start(tv)
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasPermission.value) {
            textureViewRef?.let { cameraController.start(it) }
        }
    }

    override fun onPause() {
        super.onPause()
        cameraController.release()
    }

    private fun startStackedCapture(plan: ExposurePlan) {
        if (isCapturing.value) return
        isCapturing.value = true
        progress.value = 0f
        statusText.value = "${plan.captureModeLabel}: starting video-rate burst..."

        lifecycleScope.launch {
            try {
                val doRaw = useRaw16Bit.value && cameraController.capabilities.supportsRawSensor
                val displayRotDeg = when (windowManager.defaultDisplay?.rotation) {
                    Surface.ROTATION_90 -> 90
                    Surface.ROTATION_180 -> 180
                    Surface.ROTATION_270 -> 270
                    else -> 0
                }
                val finalRotation = (cameraController.capabilities.sensorOrientation - displayRotDeg + 360) % 360

                val result: StackResult
                if (doRaw) {
                    val rawStacker = RawSensorStacker(maxStackDim = 2048)
                    val captured = cameraController.captureRawBurstStreaming(
                        frameCount = plan.frameCount,
                        targetExposureNs = plan.frameExposureNs,
                        targetIso = plan.targetIso,
                        isDaylightAuto = plan.isDaylightScene && !manualSettings.value.enabled,
                        isManual = manualSettings.value.enabled
                    ) { done, total, fps, frame ->
                        rawStacker.addRawFrame(frame)
                        runOnUiThread {
                            progress.value = (done.toFloat() / total) * 0.90f
                            val nrX = kotlin.math.sqrt(done.toDouble())
                            statusText.value = "RAW16 ${plan.captureModeLabel}: $done/$total @ ${"%.1f".format(fps)} fps (NR ${"%.1f".format(nrX)}x)"
                        }
                    }
                    if (captured == 0 || rawStacker.framesAccumulated == 0) {
                        statusText.value = "RAW capture failed — toggle YUV8 or retry."
                        isCapturing.value = false
                        return@launch
                    }
                    statusText.value = "Developing ${rawStacker.framesAccumulated}x RAW16 master..."
                    result = withContext(Dispatchers.Default) {
                        rawStacker.finalize(
                            evLiftStops = plan.evLiftStops,
                            dreamFactor = dreamFactor.value,
                            isDaylightScene = plan.isDaylightScene && !manualSettings.value.enabled,
                            astroMode = astroMode.value,
                            catVisionMode = catVisionMode.value,
                            rotationDegrees = finalRotation,
                            brightnessGain = brightnessGain.value
                        )
                    }
                } else {
                    val stacker = StreamingStacker()
                    val captured = cameraController.captureVideoBurstStreaming(
                        frameCount = plan.frameCount,
                        targetExposureNs = plan.frameExposureNs,
                        targetIso = plan.targetIso,
                        isDaylightAuto = plan.isDaylightScene && !manualSettings.value.enabled,
                        isManual = manualSettings.value.enabled
                    ) { done, total, fps, frame ->
                        stacker.addYuvFrame(
                            yPlane = frame.y,
                            uPlane = frame.u,
                            vPlane = frame.v,
                            w = frame.width,
                            h = frame.height,
                            yRowStride = frame.yRowStride,
                            uRowStride = frame.uRowStride,
                            vRowStride = frame.vRowStride,
                            uPixelStride = frame.uPixelStride,
                            vPixelStride = frame.vPixelStride
                        )
                        runOnUiThread {
                            progress.value = (done.toFloat() / total) * 0.90f
                            val nrX = kotlin.math.sqrt(done.toDouble())
                            statusText.value = if (total == 1) {
                                "Developing photo..."
                            } else {
                                "${plan.captureModeLabel}: $done/$total @ ${"%.1f".format(fps)} fps (NR ${"%.1f".format(nrX)}x)"
                            }
                        }
                    }
                    if (captured == 0 || stacker.framesAccumulated == 0) {
                        statusText.value = "Capture failed — try again."
                        isCapturing.value = false
                        return@launch
                    }
                    statusText.value = "Developing ${stacker.framesAccumulated}x linear master..."
                    result = withContext(Dispatchers.Default) {
                        stacker.finalize(
                            evLiftStops = plan.evLiftStops,
                            dreamFactor = dreamFactor.value,
                            isDaylightScene = plan.isDaylightScene && !manualSettings.value.enabled,
                            astroMode = astroMode.value,
                            catVisionMode = catVisionMode.value,
                            rotationDegrees = finalRotation,
                            brightnessGain = brightnessGain.value
                        )
                    }
                }

                val savedUri = withContext(Dispatchers.IO) {
                    val uri = MediaStorageHelper.saveJpeg(this@MainActivity, result.finalBitmap)
                    if (saveFits.value) {
                        MediaStorageHelper.saveFits(
                            context = this@MainActivity,
                            width = result.width,
                            height = result.height,
                            linearRgb = result.linearRgb,
                            exposureSecPerFrame = plan.frameExposureSec,
                            frameCount = result.stackedFrameCount,
                            iso = plan.targetIso,
                            dreamFactor = dreamFactor.value
                        )
                    }
                    uri
                }

                lastThumbnail.value = result.finalBitmap
                lastSavedUri.value = savedUri
                progress.value = 1f
                val boostTag = if (brightnessGain.value > 1f) "${brightnessGain.value.toInt()}x " else ""
                val tag = boostTag + (if (catVisionMode.value) "CAT " else "") + (if (astroMode.value) "ASTRO " else "")
                statusText.value = if (saveFits.value) {
                    "Saved ${tag}JPG + FITS (${result.stackedFrameCount}x)"
                } else {
                    "Saved ${tag}JPG (${result.stackedFrameCount}x)"
                }
            } catch (e: Exception) {
                statusText.value = "Error: ${e.message}"
            } finally {
                isCapturing.value = false
            }
        }
    }
}
