package com.lumiamoon.camera.ui

import android.graphics.Bitmap
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.lumiamoon.camera.physics.ExposurePlan
import com.lumiamoon.camera.physics.ManualSettings
import com.lumiamoon.camera.physics.SensorCapabilities
import kotlinx.coroutines.delay
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

private val MetroBlack = Color(0xFF000000)
private val MetroSurface = Color(0xDE0D0D0D)
private val ZoneBlue = Color(0xFF1B6CE2)
private val LumiaCyan = Color(0xFF1BA1E2)
private val LumiaAmber = Color(0xFFF0A30A)
private val AstroRed = Color(0xFFE51400)
private val LumiaGreen = Color(0xFF60A917)
private val MetroWhite = Color(0xFFFFFFFF)
private val MetroMuted = Color(0xFFAAAAAA)

private fun zoneColorFor(dream: Float): Color {
    val d = dream.coerceIn(0f, 1f)
    return when {
        d < 0.35f -> lerp(ZoneBlue, LumiaCyan, d / 0.35f)
        d < 0.70f -> lerp(LumiaCyan, LumiaAmber, (d - 0.35f) / 0.35f)
        else -> lerp(LumiaAmber, AstroRed, (d - 0.70f) / 0.30f)
    }
}

@Composable
fun LumiaCameraScreen(
    capabilities: SensorCapabilities,
    plan: ExposurePlan,
    dreamFactor: Float,
    manual: ManualSettings,
    saveFits: Boolean,
    useRaw16Bit: Boolean,
    brightnessGain: Float,
    astroMode: Boolean,
    catVisionMode: Boolean,
    isCapturing: Boolean,
    statusText: String,
    progress: Float,
    lastThumbnail: Bitmap?,
    onDreamChange: (Float) -> Unit,
    onManualChange: (ManualSettings) -> Unit,
    onToggleFits: () -> Unit,
    onToggleRaw16Bit: () -> Unit,
    onCycleBrightnessGain: () -> Unit,
    onToggleAstro: () -> Unit,
    onToggleCatVision: () -> Unit,
    onCaptureClick: () -> Unit,
    onCancelClick: () -> Unit,
    onTapToFocus: (Float, Float) -> Unit,
    onThumbnailClick: () -> Unit,
    onPreviewReady: (TextureView) -> Unit
) {
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var lastChanged by remember { mutableStateOf("") }
    val activeZoneColor = zoneColorFor(dreamFactor)

    LaunchedEffect(focusPoint) {
        if (focusPoint != null) {
            delay(1100)
            focusPoint = null
        }
    }

    LaunchedEffect(lastChanged) {
        if (lastChanged.isNotEmpty()) {
            delay(1800)
            lastChanged = ""
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MetroBlack)
            .onSizeChanged { viewSize = it }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    if (viewSize.width > 0 && viewSize.height > 0) {
                        focusPoint = offset
                        onTapToFocus(
                            offset.x / viewSize.width.toFloat(),
                            offset.y / viewSize.height.toFloat()
                        )
                    }
                }
            }
    ) {
        AndroidView(
            factory = { ctx -> TextureView(ctx).also(onPreviewReady) },
            modifier = Modifier.fillMaxSize()
        )

        focusPoint?.let { pt ->
            Box(
                modifier = Modifier
                    .offset { IntOffset((pt.x - 36).roundToInt(), (pt.y - 36).roundToInt()) }
                    .size(72.dp)
                    .border(1.5.dp, activeZoneColor, RoundedCornerShape(2.dp))
            )
        }

        // Top Metro Telemetry Strip with live highlight of changed parameter
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(MetroSurface)
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "LUMIA MOON // ${capabilities.hardwareLevelLabel}",
                    color = activeZoneColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.1.sp
                )
                val badgeColor = when (plan.captureModeLabel) {
                    "SUNLIGHT" -> LumiaGreen
                    "DAYLIGHT" -> LumiaCyan
                    "FAST BURST" -> LumiaAmber
                    "MANUAL" -> AstroRed
                    else -> MetroMuted
                }
                Text(
                    text = "${plan.captureModeLabel} • EV ${"%.1f".format(plan.measuredEv100)}",
                    color = badgeColor,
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
                HudMetric("SHUTTER", formatShutter(plan.frameExposureSec), highlight = lastChanged == "SHUTTER")
                HudMetric("ISO", "${plan.targetIso}", highlight = lastChanged == "ISO")
                HudMetric("SAMPLES", "${plan.frameCount}x", highlight = lastChanged == "SAMPLES")
                HudMetric("TOTAL", "${"%.2f".format(plan.totalExposureSec)}s", highlight = lastChanged == "SHUTTER" || lastChanged == "SAMPLES")
                val evPrefix = if (plan.evLiftStops >= 0) "+" else ""
                val liftLabel = if (brightnessGain > 1f) "${brightnessGain.toInt()}x" else "$evPrefix${"%.1f".format(plan.evLiftStops)} EV"
                HudMetric("LIFT", liftLabel, highlight = lastChanged == "EV" || lastChanged == "DREAM" || brightnessGain > 1f)
                HudMetric("SNR+", "+${"%.1f".format(plan.snrGainDb)}dB", highlight = lastChanged == "SAMPLES")
            }
            if (lastChanged.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "ADJUSTING: $lastChanged (live)",
                    color = activeZoneColor,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // Bottom Controls
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(MetroSurface)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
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
                    Spacer(modifier = Modifier.height(5.dp))
                    LinearProgressIndicator(
                        progress = { progress.coerceIn(0f, 1f) },
                        color = activeZoneColor,
                        trackColor = Color(0xFF222222),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ModeChip(
                    label = "AUTO PILOT",
                    active = !manual.enabled,
                    activeColor = ZoneBlue,
                    modifier = Modifier.weight(1f),
                    onClick = { onManualChange(manual.copy(enabled = false)) }
                )
                ModeChip(
                    label = "MANUAL",
                    active = manual.enabled,
                    activeColor = AstroRed,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onManualChange(
                            manual.copy(
                                enabled = true,
                                shutterSec = if (!manual.enabled) plan.frameExposureSec else manual.shutterSec,
                                iso = if (!manual.enabled) plan.targetIso else manual.iso,
                                frameCount = if (!manual.enabled) plan.frameCount else manual.frameCount,
                                evLiftStops = if (!manual.enabled) plan.evLiftStops else manual.evLiftStops
                            )
                        )
                    }
                )
            }

            // Full Manual Controls with exact - / + fine-step nudge buttons
            AnimatedVisibility(visible = manual.enabled) {
                val minSec = (capabilities.minExposureNs / 1_000_000_000.0).coerceAtLeast(1.0 / 16000.0)
                val maxSec = (capabilities.maxExposureNs / 1_000_000_000.0).coerceAtLeast(minSec * 2)
                val shutterPos = (ln(manual.shutterSec.coerceIn(minSec, maxSec) / minSec) /
                        ln(maxSec / minSec)).toFloat().coerceIn(0f, 1f)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    CompactNudgeSlider(
                        label = "SHUTTER",
                        valueText = formatShutter(manual.shutterSec),
                        value = shutterPos,
                        highlighted = lastChanged == "SHUTTER",
                        accentColor = activeZoneColor,
                        onMinus = {
                            val next = (manual.shutterSec / 2.0.pow(1.0 / 3.0)).coerceIn(minSec, maxSec)
                            lastChanged = "SHUTTER"
                            onManualChange(manual.copy(shutterSec = next))
                        },
                        onPlus = {
                            val next = (manual.shutterSec * 2.0.pow(1.0 / 3.0)).coerceIn(minSec, maxSec)
                            lastChanged = "SHUTTER"
                            onManualChange(manual.copy(shutterSec = next))
                        },
                        onValueChange = { frac ->
                            val newSec = minSec * (maxSec / minSec).pow(frac.toDouble())
                            lastChanged = "SHUTTER"
                            onManualChange(manual.copy(shutterSec = newSec))
                        }
                    )
                    CompactNudgeSlider(
                        label = "ISO",
                        valueText = "${manual.iso}",
                        value = ((manual.iso - capabilities.minIso).toFloat() /
                                maxOf(1, capabilities.maxIso - capabilities.minIso)).coerceIn(0f, 1f),
                        highlighted = lastChanged == "ISO",
                        accentColor = activeZoneColor,
                        onMinus = {
                            val step = if (manual.iso > 800) 100 else 50
                            val next = (manual.iso - step).coerceIn(capabilities.minIso, capabilities.maxIso)
                            lastChanged = "ISO"
                            onManualChange(manual.copy(iso = next))
                        },
                        onPlus = {
                            val step = if (manual.iso >= 800) 100 else 50
                            val next = (manual.iso + step).coerceIn(capabilities.minIso, capabilities.maxIso)
                            lastChanged = "ISO"
                            onManualChange(manual.copy(iso = next))
                        },
                        onValueChange = { frac ->
                            val iso = (capabilities.minIso +
                                    (capabilities.maxIso - capabilities.minIso) * frac).roundToInt()
                            lastChanged = "ISO"
                            onManualChange(manual.copy(iso = iso))
                        }
                    )
                    CompactNudgeSlider(
                        label = "SAMPLES",
                        valueText = "${manual.frameCount}x",
                        value = (ln(manual.frameCount.coerceIn(1, 10_000).toDouble()) / ln(10_000.0)).toFloat().coerceIn(0f, 1f),
                        highlighted = lastChanged == "SAMPLES",
                        accentColor = activeZoneColor,
                        onMinus = {
                            val n = manual.frameCount
                            val step = when {
                                n > 1000 -> 100
                                n > 100 -> 25
                                n > 20 -> 5
                                else -> 1
                            }
                            lastChanged = "SAMPLES"
                            onManualChange(manual.copy(frameCount = (n - step).coerceIn(1, 10_000)))
                        },
                        onPlus = {
                            val n = manual.frameCount
                            val step = when {
                                n >= 1000 -> 100
                                n >= 100 -> 25
                                n >= 20 -> 5
                                else -> 1
                            }
                            lastChanged = "SAMPLES"
                            onManualChange(manual.copy(frameCount = (n + step).coerceIn(1, 10_000)))
                        },
                        onValueChange = { frac ->
                            val n = (10_000.0.pow(frac.toDouble())).roundToInt().coerceIn(1, 10_000)
                            lastChanged = "SAMPLES"
                            onManualChange(manual.copy(frameCount = n))
                        }
                    )
                    CompactNudgeSlider(
                        label = "EV LIFT",
                        valueText = "${if (manual.evLiftStops >= 0) "+" else ""}${"%.1f".format(manual.evLiftStops)}",
                        value = ((manual.evLiftStops + 2.5) / 10.0).toFloat().coerceIn(0f, 1f),
                        highlighted = lastChanged == "EV",
                        accentColor = activeZoneColor,
                        onMinus = {
                            lastChanged = "EV"
                            onManualChange(manual.copy(evLiftStops = (manual.evLiftStops - 0.1).coerceIn(-2.5, 7.5)))
                        },
                        onPlus = {
                            lastChanged = "EV"
                            onManualChange(manual.copy(evLiftStops = (manual.evLiftStops + 0.1).coerceIn(-2.5, 7.5)))
                        },
                        onValueChange = { frac ->
                            val ev = -2.5 + frac * 10.0
                            lastChanged = "EV"
                            onManualChange(manual.copy(evLiftStops = ev))
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Blue (Realism) -> Red (Astro/Dream) Zone Slider
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "BLUE ZONE",
                    color = if (dreamFactor < 0.35f) ZoneBlue else MetroMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )
                Text(
                    text = dreamLabel(dreamFactor, plan.isDaylightScene, astroMode, catVisionMode),
                    color = activeZoneColor,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "RED ZONE",
                    color = if (dreamFactor >= 0.70f) AstroRed else MetroMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )
            }

            // Continuous Blue -> Cyan -> Amber -> Red gradient zone bar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .padding(top = 2.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(ZoneBlue, LumiaCyan, LumiaAmber, AstroRed)
                        )
                    )
            )

            Slider(
                value = dreamFactor,
                onValueChange = {
                    lastChanged = "DREAM"
                    onDreamChange(it)
                },
                valueRange = 0f..1f,
                colors = SliderDefaults.colors(
                    thumbColor = activeZoneColor,
                    activeTrackColor = activeZoneColor,
                    inactiveTrackColor = Color(0xFF2B2B2B)
                ),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (catVisionMode) LumiaGreen else Color.Transparent)
                                .border(1.dp, if (catVisionMode) LumiaGreen else MetroMuted, RoundedCornerShape(2.dp))
                                .clickable { onToggleCatVision() }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = if (catVisionMode) "CAT ON" else "CAT",
                                color = if (catVisionMode) MetroBlack else MetroWhite,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.5.sp
                            )
                        }
                        val gainColor = when {
                            brightnessGain >= 10f -> AstroRed
                            brightnessGain >= 2f -> LumiaAmber
                            else -> MetroMuted
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (brightnessGain > 1f) gainColor else Color.Transparent)
                                .border(1.dp, gainColor, RoundedCornerShape(2.dp))
                                .clickable { onCycleBrightnessGain() }
                                .padding(horizontal = 7.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "BOOST ${brightnessGain.toInt()}x",
                                color = if (brightnessGain >= 2f && brightnessGain < 10f) MetroBlack else MetroWhite,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (astroMode) AstroRed else Color.Transparent)
                            .border(1.dp, if (astroMode) AstroRed else MetroMuted, RoundedCornerShape(2.dp))
                            .clickable { onToggleAstro() }
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = if (astroMode) "ASTRO RED" else "ASTRO OFF",
                            color = MetroWhite,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (saveFits) LumiaCyan else Color.Transparent)
                                .border(1.dp, if (saveFits) LumiaCyan else MetroMuted, RoundedCornerShape(2.dp))
                                .clickable { onToggleFits() }
                                .padding(horizontal = 7.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = if (saveFits) "FITS" else "JPG",
                                color = MetroWhite,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        val rawEnabled = capabilities.supportsRawSensor
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (useRaw16Bit && rawEnabled) LumiaAmber else Color.Transparent)
                                .border(
                                    1.dp,
                                    when {
                                        !rawEnabled -> Color(0xFF444444)
                                        useRaw16Bit -> LumiaAmber
                                        else -> MetroMuted
                                    },
                                    RoundedCornerShape(2.dp)
                                )
                                .clickable(enabled = rawEnabled) { onToggleRaw16Bit() }
                                .padding(horizontal = 7.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = if (!rawEnabled) "NO RAW" else if (useRaw16Bit) "RAW16" else "YUV8",
                                color = if (useRaw16Bit && rawEnabled) MetroBlack else if (rawEnabled) MetroWhite else Color(0xFF666666),
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .border(3.dp, if (isCapturing) AstroRed else activeZoneColor, CircleShape)
                        .padding(6.dp)
                        .clip(CircleShape)
                        .background(if (isCapturing) AstroRed else MetroWhite)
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
                        .background(Color(0xFF1A1A1A))
                        .clickable(enabled = lastThumbnail != null) { onThumbnailClick() },
                    contentAlignment = Alignment.Center
                ) {
                    if (lastThumbnail != null) {
                        Image(
                            bitmap = lastThumbnail.asImageBitmap(),
                            contentDescription = "Open last photo",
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
private fun ModeChip(
    label: String,
    active: Boolean,
    activeColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(2.dp))
            .background(if (active) activeColor else Color.Transparent)
            .border(1.dp, if (active) activeColor else MetroMuted, RoundedCornerShape(2.dp))
            .clickable { onClick() }
            .padding(vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = MetroWhite,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.8.sp
        )
    }
}

@Composable
private fun CompactNudgeSlider(
    label: String,
    valueText: String,
    value: Float,
    highlighted: Boolean,
    accentColor: Color,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    onValueChange: (Float) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = if (highlighted) accentColor else MetroMuted,
            fontSize = 10.sp,
            fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Normal,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(52.dp)
        )
        Box(
            modifier = Modifier
                .size(26.dp)
                .border(1.dp, MetroMuted, RoundedCornerShape(2.dp))
                .clickable { onMinus() },
            contentAlignment = Alignment.Center
        ) {
            Text("-", color = MetroWhite, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = 0f..1f,
            colors = SliderDefaults.colors(
                thumbColor = if (highlighted) accentColor else LumiaAmber,
                activeTrackColor = if (highlighted) accentColor else LumiaAmber,
                inactiveTrackColor = Color(0xFF333333)
            ),
            modifier = Modifier
                .weight(1f)
                .height(26.dp)
                .padding(horizontal = 4.dp)
        )
        Box(
            modifier = Modifier
                .size(26.dp)
                .border(1.dp, MetroMuted, RoundedCornerShape(2.dp))
                .clickable { onPlus() },
            contentAlignment = Alignment.Center
        ) {
            Text("+", color = MetroWhite, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = valueText,
            color = if (highlighted) accentColor else MetroWhite,
            fontSize = 11.sp,
            fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Normal,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(52.dp)
        )
    }
}

@Composable
private fun HudMetric(label: String, value: String, highlight: Boolean = false) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(
            text = label,
            color = if (highlight) AstroRed else MetroMuted,
            fontSize = 9.sp,
            fontWeight = if (highlight) FontWeight.Bold else FontWeight.Normal,
            letterSpacing = 0.6.sp
        )
        Text(
            text = value,
            color = if (highlight) LumiaAmber else MetroWhite,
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

private fun dreamLabel(d: Float, isDaylight: Boolean, astro: Boolean, catVision: Boolean): String = if (catVision) {
    when {
        astro -> "Cat+Astro Light (${(d * 100).toInt()}%)"
        d < 0.45f -> "Cat Tapetum (${(d * 100).toInt()}%)"
        else -> "Pure Light Field (${(d * 100).toInt()}%)"
    }
} else if (astro) {
    when {
        d < 0.25f -> "True Sky (${(d * 100).toInt()}%)"
        d < 0.60f -> "Deep Nebula (${(d * 100).toInt()}%)"
        else -> "Hubble / JWST (${(d * 100).toInt()}%)"
    }
} else if (isDaylight) {
    when {
        d < 0.25f -> "Natural Day (${(d * 100).toInt()}%)"
        d < 0.65f -> "Crisp Film (${(d * 100).toInt()}%)"
        else -> "Golden Glow (${(d * 100).toInt()}%)"
    }
} else {
    when {
        d < 0.25f -> "True Night (${(d * 100).toInt()}%)"
        d < 0.55f -> "Twilight Lift (${(d * 100).toInt()}%)"
        d < 0.85f -> "Moonlit Day (${(d * 100).toInt()}%)"
        else -> "Sunny Dream (${(d * 100).toInt()}%)"
    }
}
