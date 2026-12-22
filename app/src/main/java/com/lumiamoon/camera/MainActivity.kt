package com.lumiamoon.camera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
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
import androidx.lifecycle.lifecycleScope
import com.lumiamoon.camera.camera.Camera2Controller
import com.lumiamoon.camera.physics.ExposurePhysics
import com.lumiamoon.camera.physics.ExposurePlan
import com.lumiamoon.camera.processing.ImageStacker
import com.lumiamoon.camera.storage.MediaStorageHelper
import com.lumiamoon.camera.ui.LumiaCameraScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var cameraController: Camera2Controller

    private var hasPermission = mutableStateOf(false)
    private var dreamFactor = mutableStateOf(0.75f) // Default near "Moonlit Day"
    private var saveFits = mutableStateOf(true)
    private var isCapturing = mutableStateOf(false)
    private var statusText = mutableStateOf("")
    private var progress = mutableStateOf(0f)
    private var lastThumbnail = mutableStateOf<Bitmap?>(null)

    private var meteredExpNs = mutableStateOf(33_000_000L)
    private var meteredIso = mutableStateOf(400)
    private var meteredLuma = mutableStateOf(0.06)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission.value = granted
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
                    dreamFactor.value
                ) {
                    derivedStateOf {
                        ExposurePhysics.computePlan(
                            caps = cameraController.capabilities,
                            measuredExposureNs = meteredExpNs.value,
                            measuredIso = meteredIso.value,
                            medianLuma01 = meteredLuma.value,
                            dreamFactor = dreamFactor.value
                        )
                    }
                }

                LumiaCameraScreen(
                    capabilities = cameraController.capabilities,
                    plan = plan,
                    dreamFactor = dreamFactor.value,
                    saveFits = saveFits.value,
                    isCapturing = isCapturing.value,
                    statusText = statusText.value,
                    progress = progress.value,
                    lastThumbnail = lastThumbnail.value,
                    onDreamChange = { dreamFactor.value = it },
                    onToggleFits = { saveFits.value = !saveFits.value },
                    onCaptureClick = { startStackedCapture(plan) },
                    onPreviewReady = { tv -> cameraController.start(tv) }
                )
            }
        }
    }

    private fun startStackedCapture(plan: ExposurePlan) {
        if (isCapturing.value) return
        isCapturing.value = true
        progress.value = 0f
        statusText.value = "Capturing ${plan.frameCount} handheld frames..."

        lifecycleScope.launch {
            try {
                val frames = cameraController.captureBurst(
                    frameCount = plan.frameCount,
                    targetExposureNs = plan.frameExposureNs,
                    targetIso = plan.targetIso
                ) { done, total ->
                    runOnUiThread {
                        progress.value = (done.toFloat() / total) * 0.55f
                        statusText.value = "Frame $done / $total captured..."
                    }
                }

                if (frames.isEmpty()) {
                    statusText.value = "Capture failed — try again."
                    isCapturing.value = false
                    return@launch
                }

                statusText.value = "Aligning & stacking linear master..."
                val result = withContext(Dispatchers.Default) {
                    ImageStacker.stackJpegFrames(
                        jpegBytesList = frames,
                        evLiftStops = plan.evLiftStops,
                        dreamFactor = dreamFactor.value
                    ) { p ->
                        runOnUiThread { progress.value = 0.55f + p * 0.40f }
                    }
                }

                withContext(Dispatchers.IO) {
                    MediaStorageHelper.saveJpeg(this@MainActivity, result.finalBitmap)
                    if (saveFits.value) {
                        MediaStorageHelper.saveFits(
                            context = this@MainActivity,
                            width = result.width,
                            height = result.height,
                            linearRgb = result.linearRgb,
                            exposureSecPerFrame = plan.frameExposureSec,
                            frameCount = frames.size,
                            iso = plan.targetIso,
                            dreamFactor = dreamFactor.value
                        )
                    }
                }

                lastThumbnail.value = result.finalBitmap
                progress.value = 1f
                statusText.value = if (saveFits.value) {
                    "Saved JPG + FITS (${frames.size}x stack)"
                } else {
                    "Saved JPG (${frames.size}x stack)"
                }
            } catch (e: Exception) {
                statusText.value = "Error: ${e.message}"
            } finally {
                isCapturing.value = false
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraController.release()
    }
}
