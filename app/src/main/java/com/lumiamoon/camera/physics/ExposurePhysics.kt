package com.lumiamoon.camera.physics

import kotlin.math.ceil
import kotlin.math.ln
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
    val dreamFactor: Float
)

/**
 * Physics model converting low-light Camera2 AE telemetry into:
 * 1) A per-frame shutter speed targeting ~1/3 of device max exposure (clamped for handheld steadiness).
 * 2) Required handheld sample count N from shot + read noise SNR stacking equations.
 * 3) Brightness lift & tone-mapping parameters interpolated along the Realism (0) <-> Dream (1) slider.
 */
object ExposurePhysics {

    /**
     * Daylight-equivalent luminance target in EV100:
     * - Full moon landscape is roughly EV -2 to +1.
     * - Bright overcast / open shade is roughly EV 10 to 12.
     * - Sunny daylight lift ceiling (dream = 1.0) pushes effective brightness toward EV 11.5 (looks like sunny day).
     */
    private const val REALISTIC_RECOVERY_EV = 4.5
    private const val SUNNY_DREAM_TARGET_EV = 11.5

    /** Target output SNR (linear) for clean stacked images. */
    private const val SNR_GOAL_REALISM = 22.0   // ~26.8 dB
    private const val SNR_GOAL_DREAM = 38.0     // ~31.6 dB

    /**
     * Estimate EV100 from live Camera2 AE exposure time, ISO, aperture, and frame median luma (0..1).
     *
     * Standard exposure value equation:
     *   EV100 = log2(N^2 / t) - log2(ISO / 100) + log2(Y_med / 0.18)
     */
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

    /**
     * Compute optimal handheld low-light plan using the ~1/3 max shutter rule.
     *
     * Shutter equation:
     *   t_frame = clamp(t_hw_max / 3, t_min, t_handheld)
     *
     * Noise & Stacking equation (Poisson shot noise + Gaussian read noise):
     *   SNR_1 = S / sqrt(S + sigma_r^2)
     *   SNR_N = sqrt(N) * SNR_1
     *   N = ceil( (SNR_goal / SNR_1)^2 * (1 + alignPenalty) )
     */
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

        // 1/3 of device max shutter speed (requested core rule)
        val oneThirdMaxSec = maxDevSec / 3.0

        // Handheld reciprocal limit adjusted by OIS (if available)
        val eq35mm = max(caps.focalLengthMm * 7.2, 24.0)
        val oisBoost = if (caps.hasOis) 4.0 else 1.5
        val handheldRuleSec = min(handheldMaxSecOverride, oisBoost / eq35mm)

        // Blend: always use ~1/3 max shutter speed in low light, safely capped for handheld blur
        val frameSec = oneThirdMaxSec
            .coerceAtMost(max(handheldRuleSec, min(oneThirdMaxSec, 0.35)))
            .coerceIn(minDevSec.coerceAtLeast(0.001), maxDevSec.coerceAtLeast(0.002))
        val frameNs = (frameSec * 1_000_000_000.0).toLong()

        // Measured scene EV100
        val measuredEv = estimateSceneEv100(
            apertureF = caps.apertureFNumber,
            exposureNs = measuredExposureNs,
            iso = measuredIso,
            medianLuma01 = medianLuma01
        )

        // Interpolate target brightness between realistic night recovery and sunny-day dream lift
        val targetEv = lerp(REALISTIC_RECOVERY_EV, SUNNY_DREAM_TARGET_EV, d.toDouble())
        val rawEvLift = (targetEv - measuredEv).coerceIn(0.0, 10.5)

        // Choose ISO high enough to gather signal but below severe color-banding ceiling
        val isoRatio = lerp(0.55, 0.85, d.toDouble())
        val desiredIso = (caps.minIso + (caps.maxIso - caps.minIso) * isoRatio).roundToInt()
            .coerceIn(caps.minIso, caps.maxIso)

        // Linear brightness gain from remaining EV deficit after shutter & ISO selection
        val shutterGainStops = log2(max(frameSec, 1e-6) / max(measuredExposureNs / 1e9, 1e-6))
        val isoGainStops = log2(max(desiredIso, 1).toDouble() / max(measuredIso, 1).toDouble())
        val residualLiftStops = (rawEvLift - shutterGainStops - isoGainStops).coerceIn(0.0, 6.5)
        val linearGain = 2.0.pow(residualLiftStops)

        // Signal & Noise model in normalized electron-equivalent units (0..1000 scale)
        val signalE = max(medianLuma01 * 1000.0 * 2.0.pow(shutterGainStops * 0.6), 4.0)
        // Read noise grows with ISO gain (normalized approximation for mobile CMOS sensors)
        val readNoiseE = 3.2 * (desiredIso.toDouble() / max(caps.minIso, 50)).pow(0.42)
        val snr1 = signalE / sqrt(signalE + readNoiseE * readNoiseE)
        val snrGoal = lerp(SNR_GOAL_REALISM, SNR_GOAL_DREAM, d.toDouble())

        // Alignment residual penalty for handheld stacking (~12%)
        val alignPenalty = 0.12
        val rawN = ceil((snrGoal / max(snr1, 0.2)).pow(2.0) * (1.0 + alignPenalty)).toInt()

        // Cap handheld burst cleanly (4..48 samples) so user isn't holding the phone for minutes
        val frameCount = rawN.coerceIn(4, 48)
        val totalSec = frameCount * frameSec

        val snrN = snr1 * sqrt(frameCount.toDouble())
        val snr1Db = 20.0 * kotlin.math.log10(max(snr1, 1e-3))
        val snrNDb = 20.0 * kotlin.math.log10(max(snrN, 1e-3))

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
            dreamFactor = d
        )
    }

    private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t
}
