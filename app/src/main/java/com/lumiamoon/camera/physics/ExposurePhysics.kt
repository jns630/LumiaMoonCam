package com.lumiamoon.camera.physics

import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Hardware limits queried directly from CameraCharacteristics.
 */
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

/**
 * Computed handheld low-light exposure plan.
 */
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
    val captureModeLabel: String
)

/**
 * Physics model converting low-light Camera2 AE telemetry into:
 * 1) A per-frame shutter speed:
 *    - Targets ~1/3 of device max shutter in normal low light.
 *    - Automatically drops to a FAST anti-blur shutter (1/15s–1/60s) and scales up to
 *      400 sharp handheld samples when light is too low and slow shutter would blur.
 * 2) Required handheld sample count N (4..400) from Poisson shot + Gaussian read noise SNR equations.
 * 3) Brightness lift & tone-mapping parameters interpolated along the Realism (0) <-> Dream (1) slider.
 */
object ExposurePhysics {

    private const val REALISTIC_RECOVERY_EV = 4.5
    private const val SUNNY_DREAM_TARGET_EV = 11.5

    private const val SNR_GOAL_REALISM = 22.0   // ~26.8 dB
    private const val SNR_GOAL_DREAM = 38.0     // ~31.6 dB

    const val MAX_HANDHELD_SAMPLES = 400
    const val MIN_HANDHELD_SAMPLES = 4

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
        handheldMaxSecOverride: Double = 0.50
    ): ExposurePlan {
        val d = dreamFactor.coerceIn(0f, 1f)
        val maxDevSec = caps.maxExposureNs / 1_000_000_000.0
        val minDevSec = caps.minExposureNs / 1_000_000_000.0

        // Measured scene EV100
        val measuredEv = estimateSceneEv100(
            apertureF = caps.apertureFNumber,
            exposureNs = measuredExposureNs,
            iso = measuredIso,
            medianLuma01 = medianLuma01
        )

        // Core 1/3 max shutter rule
        val oneThirdMaxSec = maxDevSec / 3.0

        // Handheld reciprocal limit adjusted by OIS (if available)
        val eq35mm = max(caps.focalLengthMm * 7.2, 24.0)
        val oisBoost = if (caps.hasOis) 4.0 else 1.5
        val handheldRuleSec = min(handheldMaxSecOverride, oisBoost / eq35mm)

        // Anti-blur trigger: when very dark (EV <= 1.5) or 1/3 max shutter risks hand blur,
        // drop to a crisp fast shutter (lucky-imaging style) and compensate with up to 400 frames.
        val useFastBurst = measuredEv <= 1.5 || oneThirdMaxSec > handheldRuleSec * 1.6
        val captureModeLabel = if (useFastBurst) "FAST BURST" else "1/3 MAX"

        val frameSec = if (useFastBurst) {
            val fastTarget = when {
                caps.hasOis && measuredEv > -0.5 -> 1.0 / 15.0   // 66 ms sharp with OIS
                caps.hasOis -> 1.0 / 25.0                        // 40 ms ultra-dark OIS
                measuredEv > -0.5 -> 1.0 / 30.0                  // 33 ms non-OIS
                else -> 1.0 / 50.0                               // 20 ms ultra-dark anti-blur
            }
            fastTarget.coerceIn(minDevSec.coerceAtLeast(0.001), maxDevSec.coerceAtLeast(0.002))
        } else {
            oneThirdMaxSec
                .coerceAtMost(max(handheldRuleSec, min(oneThirdMaxSec, 0.35)))
                .coerceIn(minDevSec.coerceAtLeast(0.001), maxDevSec.coerceAtLeast(0.002))
        }
        val frameNs = (frameSec * 1_000_000_000.0).toLong()

        // Interpolate target brightness between realistic night recovery and sunny-day dream lift
        val targetEv = lerp(REALISTIC_RECOVERY_EV, SUNNY_DREAM_TARGET_EV, d.toDouble())
        val rawEvLift = (targetEv - measuredEv).coerceIn(0.0, 11.5)

        // ISO slightly higher in fast burst mode to avoid starving shadows before stacking
        val isoRatio = if (useFastBurst) {
            lerp(0.70, 0.95, d.toDouble())
        } else {
            lerp(0.55, 0.85, d.toDouble())
        }
        val desiredIso = (caps.minIso + (caps.maxIso - caps.minIso) * isoRatio).roundToInt()
            .coerceIn(caps.minIso, caps.maxIso)

        val shutterGainStops = log2(max(frameSec, 1e-6) / max(measuredExposureNs / 1e9, 1e-6))
        val isoGainStops = log2(max(desiredIso, 1).toDouble() / max(measuredIso, 1).toDouble())
        val residualLiftStops = (rawEvLift - shutterGainStops - isoGainStops).coerceIn(0.0, 7.5)
        val linearGain = 2.0.pow(residualLiftStops)

        // Signal & Noise model (Poisson shot noise + Gaussian read noise)
        val signalE = max(medianLuma01 * 1000.0 * 2.0.pow(shutterGainStops * 0.6), 2.5)
        val readNoiseE = 3.2 * (desiredIso.toDouble() / max(caps.minIso, 50)).pow(0.42)
        val snr1 = signalE / sqrt(signalE + readNoiseE * readNoiseE)
        val snrGoal = lerp(SNR_GOAL_REALISM, SNR_GOAL_DREAM, d.toDouble())

        // Alignment residual penalty (~12%)
        val alignPenalty = 0.12
        val rawN = ceil((snrGoal / max(snr1, 0.15)).pow(2.0) * (1.0 + alignPenalty)).toInt()

        // Allow up to 400 sharp samples when compensating with fast shutter speed
        val maxCap = if (useFastBurst) MAX_HANDHELD_SAMPLES else 64
        val frameCount = rawN.coerceIn(MIN_HANDHELD_SAMPLES, maxCap)
        val totalSec = frameCount * frameSec

        val snrN = snr1 * sqrt(frameCount.toDouble())
        val snr1Db = 20.0 * log10(max(snr1, 1e-3))
        val snrNDb = 20.0 * log10(max(snrN, 1e-3))

        return ExposurePlan(
            frameExposureNs = frameNs,
            frameExposureSec = frameSec,
            maxDeviceExposureSec = maxDevSec,
            targetIso = desiredIso,
            frameCount = frameCount,
            totalExposureSec = totalSec,
            measuredEv100 = measuredEv,
            targetDayEv = targetEv,
            evLiftStops = residualLiftStops,
            linearGain = linearGain,
            singleFrameSnrDb = snr1Db,
            stackedSnrDb = snrNDb,
            snrGainDb = snrNDb - snr1Db,
            dreamFactor = d,
            captureModeLabel = captureModeLabel
        )
    }

    private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t
}
