package com.lumiamoon.camera.ui

import android.graphics.Bitmap
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.lumiamoon.camera.physics.ExposurePlan
import com.lumiamoon.camera.physics.SensorCapabilities

private val MetroBlack = Color(0xFF000000)
private val MetroSurface = Color(0xCC0D0D0D)
private val LumiaCyan = Color(0xFF1BA1E2)
private val LumiaAmber = Color(0xFFF0A30A)
private val MetroWhite = Color(0xFFFFFFFF)
private val MetroMuted = Color(0xFFAAAAAA)

@Composable
fun LumiaCameraScreen(
    capabilities: SensorCapabilities,
    plan: ExposurePlan,
    dreamFactor: Float,
    saveFits: Boolean,
    isCapturing: Boolean,
    statusText: String,
    progress: Float,
    lastThumbnail: Bitmap?,
    onDreamChange: (Float) -> Unit,
    onToggleFits: () -> Unit,
    onCaptureClick: () -> Unit,
    onCancelClick: () -> Unit,
    onPreviewReady: (TextureView) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MetroBlack)
    ) {
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).also(onPreviewReady)
            },
            modifier = Modifier.fillMaxSize()
        )

        // Top Metro Telemetry Strip
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(MetroSurface)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "LUMIA MOON // ${capabilities.hardwareLevelLabel}",
                    color = LumiaCyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp
                )
                Text(
                    text = plan.captureModeLabel,
                    color = if (plan.captureModeLabel == "FAST BURST") LumiaAmber else MetroMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                HudMetric("SHUTTER", formatShutter(plan.frameExposureSec))
                HudMetric("ISO", "${plan.targetIso}")
                HudMetric("SAMPLES", "${plan.frameCount}x")
                HudMetric("TOTAL", "${"%.1f".format(plan.totalExposureSec)}s")
                HudMetric("LIFT", "+${"%.1f".format(plan.evLiftStops)} EV")
                HudMetric("SNR+", "+${"%.1f".format(plan.snrGainDb)}dB")
            }
        }

        // Bottom Controls
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(MetroSurface)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (isCapturing || statusText.isNotEmpty()) {
                Text(
                    text = statusText,
                    color = if (isCapturing) LumiaAmber else MetroMuted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
                if (isCapturing) {
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { progress.coerceIn(0f, 1f) },
                        color = LumiaCyan,
                        trackColor = Color(0xFF222222),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "REALISM",
                    color = if (dreamFactor < 0.35f) LumiaCyan else MetroMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp
                )
                Text(
                    text = dreamLabel(dreamFactor),
                    color = MetroWhite,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Light
                )
                Text(
                    text = "DREAM",
                    color = if (dreamFactor > 0.65f) LumiaAmber else MetroMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp
                )
            }

            Slider(
                value = dreamFactor,
                onValueChange = onDreamChange,
                valueRange = 0f..1f,
                colors = SliderDefaults.colors(
                    thumbColor = if (dreamFactor > 0.5f) LumiaAmber else LumiaCyan,
                    activeTrackColor = if (dreamFactor > 0.5f) LumiaAmber else LumiaCyan,
                    inactiveTrackColor = Color(0xFF333333)
                ),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(2.dp))
                        .background(if (saveFits) LumiaCyan else Color.Transparent)
                        .border(1.dp, if (saveFits) LumiaCyan else MetroMuted, RoundedCornerShape(2.dp))
                        .clickable { onToggleFits() }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = if (saveFits) "FITS ON" else "JPG ONLY",
                        color = MetroWhite,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp
                    )
                }

                // Shutter button doubles as STOP & DEVELOP button during long bursts
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .border(3.dp, if (isCapturing) LumiaAmber else MetroWhite, CircleShape)
                        .padding(6.dp)
                        .clip(CircleShape)
                        .background(if (isCapturing) LumiaAmber else MetroWhite)
                        .clickable {
                            if (isCapturing) onCancelClick() else onCaptureClick()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (isCapturing) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .background(MetroBlack, RoundedCornerShape(3.dp))
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .border(1.dp, MetroMuted, RoundedCornerShape(2.dp))
                        .background(Color(0xFF1A1A1A)),
                    contentAlignment = Alignment.Center
                ) {
                    if (lastThumbnail != null) {
                        Image(
                            bitmap = lastThumbnail.asImageBitmap(),
                            contentDescription = "Last shot",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Text("NO\nSHOT", color = MetroMuted, fontSize = 9.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun HudMetric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(text = label, color = MetroMuted, fontSize = 9.sp, letterSpacing = 0.6.sp)
        Text(
            text = value,
            color = MetroWhite,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace
        )
    }
}

private fun formatShutter(sec: Double): String {
    return if (sec >= 0.8) "${"%.2f".format(sec)}s"
    else "1/${maxOf(1, (1.0 / sec).toInt())}s"
}

private fun dreamLabel(d: Float): String = when {
    d < 0.25f -> "True Night (${(d * 100).toInt()}%)"
    d < 0.55f -> "Twilight Lift (${(d * 100).toInt()}%)"
    d < 0.85f -> "Moonlit Day (${(d * 100).toInt()}%)"
    else -> "Sunny Dream (${(d * 100).toInt()}%)"
}
