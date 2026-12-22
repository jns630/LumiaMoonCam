package com.lumiamoon.camera.physics

import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class SensorCapabilities(
    val minExposureNs: Long,
    val maxExposureNs: Long,
    val minIso: Int,
    val maxIso: Int,
    val apertureFNumber: Float,
    val focalLengthMm: Float,
    val hasOis: Boolean,
    val hardwareLevelLabel: String,
    val supportsManualExposure: Boolean
)

data class ManualSettings(
    val enabled: Boolean = false,
    val shutterSec: Double = 1.0 / 125.0,
    val iso: Int = 100,
    val frameCount: Int = 1,
    val evLiftStops: Double = 0.0
)

data class ExposurePlan(
    val frameExposureNs: Long,
    val frameExposureSec: Double,
    val maxDeviceExposureSec: Double,
    val targetIso: Int,
    val frameCount: Int,
    val totalExposureSec: Double,
    val measuredEv100: Double,
    val targetDayEv: Double,
    val evLiftStops: Double,
    val linearGain: Double,
    val singleFrameSnrDb: Double,
    val stackedSnrDb: Double,
    val snrGainDb: Double,
    val dreamFactor: Float,
    val captureModeLabel: String,
    val isDaylightScene: Boolean
)

/**
 * Full-range physics engine covering:
 * - SUNLIGHT (EV >= 11.5): extreme fast shutter (1/1000s–1/4000s+), min ISO, zero blowout
 * - DAYLIGHT / INDOOR (EV 5.0–11.5): crisp handheld shutter, low ISO, gentle highlight-safe lift
 * - 1/3 MAX (low light, moderate): Lumia-style ~1/3 max shutter speed with multi-frame stacking
 * - FAST BURST (ultra-dark EV <= 1.5): fast anti-blur shutter with up to 400 streaming frames
 * - MANUAL: full user override for shutter, ISO, sample count (1..400), and EV lift (-2..+7.5)
 */
object ExposurePhysics {

    private const val REALISTIC_RECOVERY_EV = 4.5
    private const val SUNNY_DREAM_TARGET_EV = 11.5

    private const val SNR_GOAL_REALISM = 22.0
    private const val SNR_GOAL_DREAM = 38.0

    const val MAX_AUTO_SAMPLES = 400
    const val MAX_MANUAL_SAMPLES = 10_000
    const val MIN_HANDHELD_SAMPLES = 1

    fun estimateSceneEv100(
        apertureF: Float,
        exposureNs: Long,
        iso: Int,
        medianLuma01: Double
    ): Double {
        val tSec = max(exposureNs / 1_000_000_000.0, 1e-6)
        val nSq = (max(apertureF, 1.0f)).toDouble().pow(2.0)
        val evRaw = log2(nSq / tSec) - log2(max(iso, 25) / 100.0)
        val lumaCorrection = log2(max(medianLuma01, 0.002) / 0.18)
        return evRaw + lumaCorrection
    }

    fun computePlan(
        caps: SensorCapabilities,
        measuredExposureNs: Long,
        measuredIso: Int,
        medianLuma01: Double,
        dreamFactor: Float,
        manual: ManualSettings = ManualSettings(),
        handheldMaxSecOverride: Double = 0.50
    ): ExposurePlan {
        val d = dreamFactor.coerceIn(0f, 1f)
        val maxDevSec = caps.maxExposureNs / 1_000_000_000.0
        val minDevSec = caps.minExposureNs / 1_000_000_000.0
        val safeMinSec = minDevSec.coerceAtLeast(1.0 / 16000.0)

        val measuredEv = estimateSceneEv100(
            apertureF = caps.apertureFNumber,
            exposureNs = measuredExposureNs,
            iso = measuredIso,
            medianLuma01 = medianLuma01
        )
        val isDaylight = measuredEv >= 8.5

        // FULL MANUAL OVERRIDE
        if (manual.enabled) {
            val frameSec = manual.shutterSec.coerceIn(safeMinSec, maxDevSec.coerceAtLeast(safeMinSec))
            val frameNs = (frameSec * 1_000_000_000.0).toLong()
            val iso = manual.iso.coerceIn(caps.minIso, caps.maxIso)
            val n = manual.frameCount.coerceIn(MIN_HANDHELD_SAMPLES, MAX_MANUAL_SAMPLES)
            val evLift = manual.evLiftStops.coerceIn(-2.5, 7.5)

            val shutterGainStops = log2(max(frameSec, 1e-6) / max(measuredExposureNs / 1e9, 1e-6))
            val signalE = max(medianLuma01 * 1000.0 * 2.0.pow(shutterGainStops * 0.6), 2.5)
            val readNoiseE = 3.2 * (iso.toDouble() / max(caps.minIso, 50)).pow(0.42)
            val snr1 = signalE / sqrt(signalE + readNoiseE * readNoiseE)
            val snrN = snr1 * sqrt(n.toDouble())
            val snr1Db = 20.0 * log10(max(snr1, 1e-3))
            val snrNDb = 20.0 * log10(max(snrN, 1e-3))

            return ExposurePlan(
                frameExposureNs = frameNs,
                frameExposureSec = frameSec,
                maxDeviceExposureSec = maxDevSec,
                targetIso = iso,
                frameCount = n,
                totalExposureSec = n * frameSec,
                measuredEv100 = measuredEv,
                targetDayEv = measuredEv + evLift,
                evLiftStops = evLift,
                linearGain = 2.0.pow(evLift),
                singleFrameSnrDb = snr1Db,
                stackedSnrDb = snrNDb,
                snrGainDb = snrNDb - snr1Db,
                dreamFactor = d,
                captureModeLabel = "MANUAL",
                isDaylightScene = isDaylight
            )
        }

        // AUTO-PILOT MODE
        val meteredSec = (measuredExposureNs / 1_000_000_000.0).coerceIn(safeMinSec, maxDevSec)
        val oneThirdMaxSec = maxDevSec / 3.0
        val eq35mm = max(caps.focalLengthMm * 7.2, 24.0)
        val oisBoost = if (caps.hasOis) 4.0 else 1.5
        val handheldRuleSec = min(handheldMaxSecOverride, oisBoost / eq35mm)

        val captureModeLabel: String
        val frameSec: Double
        val desiredIso: Int
        val residualLiftStops: Double
        val frameCount: Int

        when {
            // 1. Bright Sunlight / Outdoor Daylight — extreme fast shutter & low ISO (prevents white blowout!)
            measuredEv >= 11.5 -> {
                captureModeLabel = "SUNLIGHT"
                // Sunny 16 / high-speed anti-blowout shutter scaled against metered exposure
                val fastDay = min(meteredSec * 0.75, 1.0 / 1000.0)
                frameSec = fastDay.coerceIn(safeMinSec, 1.0 / 250.0)
                desiredIso = caps.minIso
                // Zero or slightly negative lift to protect skies/clouds
                residualLiftStops = if (d > 0.75f) 0.15 else -0.25
                frameCount = if (d > 0.6f) 2 else 1
            }

            // 2. Normal Daylight / Bright Indoor — crisp shutter, min-to-low ISO, subtle HDR stack
            measuredEv >= 5.5 -> {
                captureModeLabel = "DAYLIGHT"
                frameSec = meteredSec.coerceIn(safeMinSec, 1.0 / 60.0)
                val isoTarget = lerp(caps.minIso.toDouble(), min(caps.maxIso.toDouble(), 200.0), d.toDouble())
                desiredIso = isoTarget.roundToInt().coerceIn(caps.minIso, caps.maxIso)
                residualLiftStops = lerp(-0.1, 0.65, d.toDouble())
                frameCount = if (measuredEv >= 8.5) 2 else 4
            }

            // 3. Ultra-Dark / Very Low Light — Fast anti-blur shutter + up to 400 streaming frames
            measuredEv <= 1.5 || oneThirdMaxSec > handheldRuleSec * 1.6 -> {
                captureModeLabel = "FAST BURST"
                val fastTarget = when {
                    caps.hasOis && measuredEv > -0.5 -> 1.0 / 15.0
                    caps.hasOis -> 1.0 / 25.0
                    measuredEv > -0.5 -> 1.0 / 30.0
                    else -> 1.0 / 50.0
                }
                frameSec = fastTarget.coerceIn(safeMinSec, maxDevSec.coerceAtLeast(safeMinSec))
                val isoRatio = lerp(0.70, 0.95, d.toDouble())
                desiredIso = (caps.minIso + (caps.maxIso - caps.minIso) * isoRatio).roundToInt()
                    .coerceIn(caps.minIso, caps.maxIso)

                val targetEv = lerp(REALISTIC_RECOVERY_EV, SUNNY_DREAM_TARGET_EV, d.toDouble())
                val rawEvLift = (targetEv - measuredEv).coerceIn(0.0, 11.5)
                val shutterGainStops = log2(max(frameSec, 1e-6) / max(meteredSec, 1e-6))
                val isoGainStops = log2(max(desiredIso, 1).toDouble() / max(measuredIso, 1).toDouble())
                residualLiftStops = (rawEvLift - shutterGainStops - isoGainStops).coerceIn(0.0, 7.5)

                val signalE = max(medianLuma01 * 1000.0 * 2.0.pow(shutterGainStops * 0.6), 2.5)
                val readNoiseE = 3.2 * (desiredIso.toDouble() / max(caps.minIso, 50)).pow(0.42)
                val snr1 = signalE / sqrt(signalE + readNoiseE * readNoiseE)
                val snrGoal = lerp(SNR_GOAL_REALISM, SNR_GOAL_DREAM, d.toDouble())
                val rawN = ceil((snrGoal / max(snr1, 0.15)).pow(2.0) * 1.12).toInt()
                frameCount = rawN.coerceIn(4, MAX_AUTO_SAMPLES)
            }

            // 4. Classic Lumia 1/3 Max Shutter Low-Light Mode
            else -> {
                captureModeLabel = "1/3 MAX"
                frameSec = oneThirdMaxSec
                    .coerceAtMost(max(handheldRuleSec, min(oneThirdMaxSec, 0.35)))
                    .coerceIn(safeMinSec, maxDevSec.coerceAtLeast(safeMinSec))
                val isoRatio = lerp(0.55, 0.85, d.toDouble())
                desiredIso = (caps.minIso + (caps.maxIso - caps.minIso) * isoRatio).roundToInt()
                    .coerceIn(caps.minIso, caps.maxIso)

                val targetEv = lerp(REALISTIC_RECOVERY_EV, SUNNY_DREAM_TARGET_EV, d.toDouble())
                val rawEvLift = (targetEv - measuredEv).coerceIn(0.0, 10.0)
                val shutterGainStops = log2(max(frameSec, 1e-6) / max(meteredSec, 1e-6))
                val isoGainStops = log2(max(desiredIso, 1).toDouble() / max(measuredIso, 1).toDouble())
                residualLiftStops = (rawEvLift - shutterGainStops - isoGainStops).coerceIn(0.0, 6.5)

                val signalE = max(medianLuma01 * 1000.0 * 2.0.pow(shutterGainStops * 0.6), 4.0)
                val readNoiseE = 3.2 * (desiredIso.toDouble() / max(caps.minIso, 50)).pow(0.42)
                val snr1 = signalE / sqrt(signalE + readNoiseE * readNoiseE)
                val snrGoal = lerp(SNR_GOAL_REALISM, SNR_GOAL_DREAM, d.toDouble())
                val rawN = ceil((snrGoal / max(snr1, 0.2)).pow(2.0) * 1.12).toInt()
                frameCount = rawN.coerceIn(4, 64)
            }
        }

        val frameNs = (frameSec * 1_000_000_000.0).toLong()
        val shutterGainStops = log2(max(frameSec, 1e-6) / max(meteredSec, 1e-6))
        val signalE = max(medianLuma01 * 1000.0 * 2.0.pow(shutterGainStops * 0.6), 2.5)
        val readNoiseE = 3.2 * (desiredIso.toDouble() / max(caps.minIso, 50)).pow(0.42)
        val snr1 = signalE / sqrt(signalE + readNoiseE * readNoiseE)
        val snrN = snr1 * sqrt(frameCount.toDouble())
        val snr1Db = 20.0 * log10(max(snr1, 1e-3))
        val snrNDb = 20.0 * log10(max(snrN, 1e-3))

        return ExposurePlan(
            frameExposureNs = frameNs,
            frameExposureSec = frameSec,
            maxDeviceExposureSec = maxDevSec,
            targetIso = desiredIso,
            frameCount = frameCount,
            totalExposureSec = frameCount * frameSec,
            measuredEv100 = measuredEv,
            targetDayEv = measuredEv + residualLiftStops,
            evLiftStops = residualLiftStops,
            linearGain = 2.0.pow(residualLiftStops),
            singleFrameSnrDb = snr1Db,
            stackedSnrDb = snrNDb,
            snrGainDb = snrNDb - snr1Db,
            dreamFactor = d,
            captureModeLabel = captureModeLabel,
            isDaylightScene = isDaylight
        )
    }

    private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t
}
