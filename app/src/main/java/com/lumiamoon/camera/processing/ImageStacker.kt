package com.lumiamoon.camera.processing

import android.graphics.Bitmap
import android.graphics.Matrix
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

data class StackResult(
    val finalBitmap: Bitmap,
    val linearRgb: FloatArray,
    val width: Int,
    val height: Int,
    val stackedFrameCount: Int
)

/**
 * High-speed LUT-accelerated constant-memory YUV_420_888 streaming stacker
 * with calibration-free ASTRO (Hubble / JWST-style) post-processing:
 * - No bias / dark / flat frames required
 * - 2D grid background extraction (replaces flat/gradient calibration)
 * - Auto background neutralization (removes orange/green light pollution)
 * - Hot-pixel suppression (replaces dark-frame subtraction)
 * - Adaptive asinh + MTF deep-sky stretch
 * - Optional Hubble/JWST palette grading, micro-contrast clarity & subtle star spikes in Dream mode
 */
class StreamingStacker {
    var width: Int = 0
        private set
    var height: Int = 0
        private set
    var framesAccumulated: Int = 0
        private set

    private var count: Int = 0
    private var sumRgb: FloatArray? = null
    private var weightSum: FloatArray? = null
    private var refLuma: FloatArray? = null

    fun addYuvFrame(
        yPlane: ByteArray,
        uPlane: ByteArray,
        vPlane: ByteArray,
        w: Int,
        h: Int,
        yRowStride: Int,
        uRowStride: Int,
        vRowStride: Int,
        uPixelStride: Int,
        vPixelStride: Int
    ) {
        val yMax = yPlane.size - 1
        val uMax = uPlane.size - 1
        val vMax = vPlane.size - 1
        if (yMax < 0 || uMax < 0 || vMax < 0) return

        val lut = ImageStacker.SRGB_TO_LINEAR

        if (sumRgb == null) {
            width = w
            height = h
            count = w * h

            val rgb = FloatArray(count * 3)
            val wgt = FloatArray(count)
            val luma = FloatArray(count)

            for (y in 0 until h) {
                val yOff = y * yRowStride
                val uvY = y shr 1
                val uOff = uvY * uRowStride
                val vOff = uvY * vRowStride
                val dstRow = y * w
                for (x in 0 until w) {
                    val yIdx = (yOff + x).coerceIn(0, yMax)
                    val uvX = x shr 1
                    val uIdx = (uOff + uvX * uPixelStride).coerceIn(0, uMax)
                    val vIdx = (vOff + uvX * vPixelStride).coerceIn(0, vMax)

                    val yi = yPlane[yIdx].toInt() and 0xFF
                    val ui = (uPlane[uIdx].toInt() and 0xFF) - 128
                    val vi = (vPlane[vIdx].toInt() and 0xFF) - 128

                    val r8 = (yi + ((1436 * vi) shr 10)).coerceIn(0, 255)
                    val g8 = (yi - ((352 * ui + 731 * vi) shr 10)).coerceIn(0, 255)
                    val b8 = (yi + ((1815 * ui) shr 10)).coerceIn(0, 255)

                    val di = dstRow + x
                    val di3 = di * 3
                    rgb[di3] = lut[r8]
                    rgb[di3 + 1] = lut[g8]
                    rgb[di3 + 2] = lut[b8]
                    wgt[di] = 1f
                    luma[di] = yi / 255f
                }
            }

            sumRgb = rgb
            weightSum = wgt
            refLuma = luma
            framesAccumulated = 1
            return
        }

        if (w != width || h != height) return
        val rgb = sumRgb ?: return
        val wgtArr = weightSum ?: return
        val lumaRef = refLuma ?: return

        val (dx, dy) = estimateShiftY(lumaRef, yPlane, width, height, yRowStride, yMax, maxShift = 12)
        for (y in 0 until height) {
            val sy = y + dy
            if (sy < 0 || sy >= height) continue
            val yOff = sy * yRowStride
            val uvY = sy shr 1
            val uOff = uvY * uRowStride
            val vOff = uvY * vRowStride
            val dstRow = y * width
            for (x in 0 until width) {
                val sx = x + dx
                if (sx < 0 || sx >= width) continue
                val yIdx = (yOff + sx).coerceIn(0, yMax)
                val yi = yPlane[yIdx].toInt() and 0xFF
                val lumaNorm = yi / 255f
                val di = dstRow + x

                val diff = abs(lumaNorm - lumaRef[di])
                val wgt = when {
                    diff < 0.08f -> 1.0f
                    diff < 0.20f -> 0.35f
                    else -> 0.04f
                }

                val uvX = sx shr 1
                val uIdx = (uOff + uvX * uPixelStride).coerceIn(0, uMax)
                val vIdx = (vOff + uvX * vPixelStride).coerceIn(0, vMax)

                val ui = (uPlane[uIdx].toInt() and 0xFF) - 128
                val vi = (vPlane[vIdx].toInt() and 0xFF) - 128

                val r8 = (yi + ((1436 * vi) shr 10)).coerceIn(0, 255)
                val g8 = (yi - ((352 * ui + 731 * vi) shr 10)).coerceIn(0, 255)
                val b8 = (yi + ((1815 * ui) shr 10)).coerceIn(0, 255)

                val di3 = di * 3
                rgb[di3] += lut[r8] * wgt
                rgb[di3 + 1] += lut[g8] * wgt
                rgb[di3 + 2] += lut[b8] * wgt
                wgtArr[di] += wgt
            }
        }
        framesAccumulated++
    }

    fun finalize(
        evLiftStops: Double,
        dreamFactor: Float,
        isDaylightScene: Boolean = false,
        astroMode: Boolean = false,
        catVisionMode: Boolean = false,
        rotationDegrees: Int = 0,
        brightnessGain: Float = 1f
    ): StackResult {
        val rgb = checkNotNull(sumRgb) { "No frames accumulated" }
        val wgtArr = checkNotNull(weightSum)
        val linearMaster = FloatArray(count * 3)
        for (i in 0 until count) {
            val inv = 1f / max(wgtArr[i], 1e-4f)
            val i3 = i * 3
            linearMaster[i3] = rgb[i3] * inv
            linearMaster[i3 + 1] = rgb[i3 + 1] * inv
            linearMaster[i3 + 2] = rgb[i3 + 2] * inv
        }

        val d = dreamFactor.coerceIn(0f, 1f)
        val developInput = ImageStacker.applyLinearBrightnessBoost(linearMaster, brightnessGain)
        val rawBitmap = when {
            catVisionMode -> ImageStacker.developCatVisionMaster(
                linear = developInput,
                w = width,
                h = height,
                dream = d,
                astroPreClean = astroMode
            )
            astroMode -> ImageStacker.developAstroMaster(
                linear = developInput,
                w = width,
                h = height,
                dream = d,
                boostGain = brightnessGain
            )
            else -> ImageStacker.developMaster(
                linear = developInput,
                w = width,
                h = height,
                evLiftStops = evLiftStops,
                dream = d,
                isDaylight = isDaylightScene,
                boostGain = brightnessGain
            )
        }

        val uprightBitmap = if (rotationDegrees % 360 != 0) {
            val m = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            val rotated = Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, m, true)
            if (rotated !== rawBitmap) rawBitmap.recycle()
            rotated
        } else {
            rawBitmap
        }
        return StackResult(
            finalBitmap = uprightBitmap,
            linearRgb = linearMaster,
            width = width,
            height = height,
            stackedFrameCount = framesAccumulated
        )
    }

    private fun estimateShiftY(
        refLuma: FloatArray,
        yPlane: ByteArray,
        w: Int,
        h: Int,
        yRowStride: Int,
        yMax: Int,
        maxShift: Int
    ): Pair<Int, Int> {
        var bestDx = 0
        var bestDy = 0
        var bestError = Double.MAX_VALUE
        val step = 18

        for (dy in -maxShift..maxShift step 3) {
            for (dx in -maxShift..maxShift step 3) {
                var err = 0.0
                var samples = 0
                for (y in maxShift until h - maxShift step step) {
                    val refRow = y * w
                    val yOff = (y + dy) * yRowStride
                    for (x in maxShift until w - maxShift step step) {
                        val idx = (yOff + x + dx).coerceIn(0, yMax)
                        val cl = (yPlane[idx].toInt() and 0xFF) / 255f
                        err += abs(cl - refLuma[refRow + x])
                        samples++
                    }
                }
                if (samples > 0 && err < bestError) {
                    bestError = err
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }
}

object ImageStacker {

    internal val SRGB_TO_LINEAR = FloatArray(256) { i ->
        (i / 255f).pow(2.2f)
    }

    /**
     * AstroCam-style linear brightness multiplier (1x, 2x, 4x, 10x, 20x).
     * Scales luminance ratios directly so faint shadows get true Nx lift while
     * preserving color ratios and softly rolling off bright stars/lights.
     */
    internal fun applyLinearBrightnessBoost(src: FloatArray, gain: Float): FloatArray {
        val g = gain.coerceIn(1f, 32f)
        if (g <= 1.01f) return src
        val out = FloatArray(src.size)
        var i = 0
        while (i + 2 < src.size) {
            val r = src[i]
            val gr = src[i + 1]
            val b = src[i + 2]
            val lum = 0.2126f * r + 0.7152f * gr + 0.0722f * b
            if (lum > 1e-6f) {
                val boostedLum = (lum * g) / (1f + (lum * g) * 0.22f)
                val ratio = (boostedLum / lum).coerceAtMost(g)
                out[i] = (r * ratio).coerceIn(0f, 1f)
                out[i + 1] = (gr * ratio).coerceIn(0f, 1f)
                out[i + 2] = (b * ratio).coerceIn(0f, 1f)
            }
            i += 3
        }
        return out
    }

    private const val LIN_LUT_SIZE = 4096
    private val LINEAR_TO_SRGB = IntArray(LIN_LUT_SIZE) { i ->
        ((i.toFloat() / (LIN_LUT_SIZE - 1)).pow(1f / 2.2f) * 255f).roundToInt().coerceIn(0, 255)
    }

    /**
     * Calibration-free Astrophotography Pipeline (no bias / dark / flat needed):
     * 1) Hot-pixel suppression (replaces dark frames)
     * 2) 8x8 tile bilinear sky-background extraction (replaces flat frames & removes light pollution)
     * 3) Per-channel background neutralization (velvet dark neutral sky)
     * 4) Adaptive Midtones Transfer Function (MTF) + asinh deep-sky stretch
     * 5) Hubble/JWST-inspired color separation & micro-contrast + subtle diffraction spikes on bright stars
     */
    internal fun developAstroMaster(
        linear: FloatArray,
        w: Int,
        h: Int,
        dream: Float,
        boostGain: Float = 1f
    ): Bitmap {
        val count = w * h

        // Measure actual stacked linear median luminance to detect night sky vs bright daylight/indoors
        val lumaSamples = ArrayList<Float>(512)
        val lumaStep = max(1, count / 512)
        var li = 0
        while (li < count) {
            val i3 = li * 3
            lumaSamples.add(0.2126f * linear[i3] + 0.7152f * linear[i3 + 1] + 0.0722f * linear[i3 + 2])
            li += lumaStep
        }
        lumaSamples.sort()
        val medianLinear = if (lumaSamples.isNotEmpty()) lumaSamples[lumaSamples.size / 2] else 0.01f

        // If the stacked master is already bright (indoor/daylight), run highlight-safe HDR instead of
        // aggressive 8x8 tile subtraction + 85x deep-sky MTF stretch (which causes rainbow fringes & blowouts).
        if (medianLinear >= 0.035f) {
            return developMaster(
                linear = linear,
                w = w,
                h = h,
                evLiftStops = 0.0,
                dream = dream * 0.65f,
                isDaylight = true
            )
        }

        val work = linear.copyOf()

        // Step 1: Hot-pixel killer (replaces dark frames)
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i3 = (y * w + x) * 3
                val cL = 0.2126f * work[i3] + 0.7152f * work[i3 + 1] + 0.0722f * work[i3 + 2]
                val n1 = ((y - 1) * w + x) * 3
                val n2 = ((y + 1) * w + x) * 3
                val n3 = (y * w + (x - 1)) * 3
                val n4 = (y * w + (x + 1)) * 3
                val avgR = (work[n1] + work[n2] + work[n3] + work[n4]) * 0.25f
                val avgG = (work[n1 + 1] + work[n2 + 1] + work[n3 + 1] + work[n4 + 1]) * 0.25f
                val avgB = (work[n1 + 2] + work[n2 + 2] + work[n3 + 2] + work[n4 + 2]) * 0.25f
                val avgL = 0.2126f * avgR + 0.7152f * avgG + 0.0722f * avgB
                if (cL > avgL + 0.28f && avgL < 0.15f) {
                    work[i3] = avgR
                    work[i3 + 1] = avgG
                    work[i3 + 2] = avgB
                }
            }
        }

        // Step 2: Calibration-free Automatic Background Extraction (8x8 low-percentile grid)
        val gridX = 8
        val gridY = 8
        val bgR = Array(gridY) { FloatArray(gridX) }
        val bgG = Array(gridY) { FloatArray(gridX) }
        val bgB = Array(gridY) { FloatArray(gridX) }

        val tileW = max(1, w / gridX)
        val tileH = max(1, h / gridY)
        val sampleR = ArrayList<Float>(128)
        val sampleG = ArrayList<Float>(128)
        val sampleB = ArrayList<Float>(128)

        for (gy in 0 until gridY) {
            val y0 = gy * tileH
            val y1 = min(h, y0 + tileH)
            for (gx in 0 until gridX) {
                val x0 = gx * tileW
                val x1 = min(w, x0 + tileW)
                sampleR.clear(); sampleG.clear(); sampleB.clear()
                val step = max(1, min(tileW, tileH) / 10)
                var yy = y0
                while (yy < y1) {
                    var xx = x0
                    while (xx < x1) {
                        val idx = (yy * w + xx) * 3
                        sampleR.add(work[idx])
                        sampleG.add(work[idx + 1])
                        sampleB.add(work[idx + 2])
                        xx += step
                    }
                    yy += step
                }
                if (sampleR.isNotEmpty()) {
                    sampleR.sort(); sampleG.sort(); sampleB.sort()
                    // 25th percentile safely avoids stars & bright nebulosity
                    val pIdx = (sampleR.size * 0.25f).toInt().coerceIn(0, sampleR.size - 1)
                    bgR[gy][gx] = sampleR[pIdx]
                    bgG[gy][gx] = sampleG[pIdx]
                    bgB[gy][gx] = sampleB[pIdx]
                }
            }
        }

        // Compute global neutral sky bias so light-pollution tint is removed evenly (zero rainbow bands!)
        val allR = ArrayList<Float>(gridX * gridY)
        val allG = ArrayList<Float>(gridX * gridY)
        val allB = ArrayList<Float>(gridX * gridY)
        for (gy in 0 until gridY) {
            for (gx in 0 until gridX) {
                allR.add(bgR[gy][gx]); allG.add(bgG[gy][gx]); allB.add(bgB[gy][gx])
            }
        }
        allR.sort(); allG.sort(); allB.sort()
        val gIdx = (allR.size * 0.35f).toInt().coerceIn(0, allR.size - 1)
        val globalR = allR[gIdx]
        val globalG = allG[gIdx]
        val globalB = allB[gIdx]
        val globalLum = max(1e-5f, 0.2126f * globalR + 0.7152f * globalG + 0.0722f * globalB)

        // Subtract smooth luminance-locked gradient + neutral global offset (clean sky, natural star color)
        val skyFloor = 0.012f
        for (y in 0 until h) {
            val fy = (y.toFloat() / max(1, h - 1)) * (gridY - 1)
            val y0 = fy.toInt().coerceIn(0, gridY - 2)
            val ty = fy - y0
            for (x in 0 until w) {
                val fx = (x.toFloat() / max(1, w - 1)) * (gridX - 1)
                val x0 = fx.toInt().coerceIn(0, gridX - 2)
                val tx = fx - x0

                val estR = bilerp(bgR[y0][x0], bgR[y0][x0 + 1], bgR[y0 + 1][x0], bgR[y0 + 1][x0 + 1], tx, ty)
                val estG = bilerp(bgG[y0][x0], bgG[y0][x0 + 1], bgG[y0 + 1][x0], bgG[y0 + 1][x0 + 1], tx, ty)
                val estB = bilerp(bgB[y0][x0], bgB[y0][x0 + 1], bgB[y0 + 1][x0], bgB[y0 + 1][x0 + 1], tx, ty)
                val estLum = 0.2126f * estR + 0.7152f * estG + 0.0722f * estB

                // Cap local gradient removal to prevent dark rings/halos around bright horizon objects
                val gradSub = min(estLum * 0.85f, globalLum * 1.15f)
                val i3 = (y * w + x) * 3
                work[i3] = max(0f, work[i3] - (globalR * 0.82f + (gradSub - globalLum * 0.82f).coerceAtLeast(0f)) + skyFloor)
                work[i3 + 1] = max(0f, work[i3 + 1] - (globalG * 0.82f + (gradSub - globalLum * 0.82f).coerceAtLeast(0f)) + skyFloor)
                work[i3 + 2] = max(0f, work[i3 + 2] - (globalB * 0.82f + (gradSub - globalLum * 0.82f).coerceAtLeast(0f)) + skyFloor)
            }
        }

        // Step 3: VeraLux-aligned Deep-Sky Target Bg (0.12 crisp space -> 0.15 lifted nebula)
        val targetAstroBg = 0.12f + 0.03f * dream
        val stretchFactor = (14f + 36f * dream) * (targetAstroBg / 0.135f)
        val asinhNorm = asinh(stretchFactor)
        val mtfMidtone = 0.24f - 0.08f * dream

        val stretched = FloatArray(count * 3)
        for (i in 0 until count) {
            val i3 = i * 3
            val r0 = max(0f, work[i3] - skyFloor * 0.85f)
            val g0 = max(0f, work[i3 + 1] - skyFloor * 0.85f)
            val b0 = max(0f, work[i3 + 2] - skyFloor * 0.85f)

            val lum = 0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0
            if (lum > 1e-6f) {
                val sAsinh = asinh(lum * stretchFactor) / asinhNorm
                val sMtf = mtf(mtfMidtone, sAsinh)
                val ratio = (sMtf / lum).coerceAtMost(85f)

                var r = (r0 * ratio).coerceIn(0f, 1f)
                var g = (g0 * ratio).coerceIn(0f, 1f)
                var b = (b0 * ratio).coerceIn(0f, 1f)

                // Step 4: Hubble / JWST-style harmonic color separation scaled by Dream slider
                if (dream > 0.05f) {
                    val shoMix = dream * 0.55f
                    // Gentle gold/amber (Hα/SII) + deep cyan/cobalt (OIII) contrast
                    val shoR = (r * 0.88f + g * 0.28f).coerceIn(0f, 1f)
                    val shoG = (g * 0.86f + r * 0.10f + b * 0.12f).coerceIn(0f, 1f)
                    val shoB = (b * 1.18f + g * 0.10f).coerceIn(0f, 1f)
                    r = r * (1f - shoMix) + shoR * shoMix
                    g = g * (1f - shoMix) + shoG * shoMix
                    b = b * (1f - shoMix) + shoB * shoMix
                }

                // Rich astrophotography saturation boost
                val lNew = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val sat = 1.15f + 0.48f * dream
                stretched[i3] = (lNew + (r - lNew) * sat).coerceIn(0f, 1f)
                stretched[i3 + 1] = (lNew + (g - lNew) * sat).coerceIn(0f, 1f)
                stretched[i3 + 2] = (lNew + (b - lNew) * sat).coerceIn(0f, 1f)
            }
        }

        // Step 5: Micro-contrast clarity (unsharp mask on faint structures) + chroma smoothing
        val out = stretched.copyOf()
        val clarity = 0.35f + 0.45f * dream
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val idx = (y * w + x) * 3
                var sr = 0f; var sg = 0f; var sb = 0f
                for (ky in -1..1) {
                    for (kx in -1..1) {
                        val ni = ((y + ky) * w + (x + kx)) * 3
                        sr += stretched[ni]
                        sg += stretched[ni + 1]
                        sb += stretched[ni + 2]
                    }
                }
                sr /= 9f; sg /= 9f; sb /= 9f
                val origL = 0.2126f * stretched[idx] + 0.7152f * stretched[idx + 1] + 0.0722f * stretched[idx + 2]
                val blurL = 0.2126f * sr + 0.7152f * sg + 0.0722f * sb
                val sharpL = (origL + (origL - blurL) * clarity).coerceIn(0f, 1f)

                // Smooth noisy color speckle while sharpening structure
                out[idx] = (sharpL + (sr - blurL) * 0.75f + (stretched[idx] - origL) * 0.25f).coerceIn(0f, 1f)
                out[idx + 1] = (sharpL + (sg - blurL) * 0.75f + (stretched[idx + 1] - origL) * 0.25f).coerceIn(0f, 1f)
                out[idx + 2] = (sharpL + (sb - blurL) * 0.75f + (stretched[idx + 2] - origL) * 0.25f).coerceIn(0f, 1f)
            }
        }

        // Step 6: Subtle JWST-inspired micro diffraction spikes on only the brightest stars (when dream > 0.35)
        if (dream > 0.35f) {
            val spikeStrength = ((dream - 0.35f) / 0.65f) * 0.42f
            val spikeLen = max(8, min(w, h) / 48)
            var starCount = 0
            for (y in 2 until h - 2 step 2) {
                for (x in 2 until w - 2 step 2) {
                    if (starCount > 45) break
                    val i3 = (y * w + x) * 3
                    val lum = 0.2126f * out[i3] + 0.7152f * out[i3 + 1] + 0.0722f * out[i3 + 2]
                    if (lum > 0.94f) {
                        starCount++
                        addStarSpikes(out, w, h, x, y, spikeLen, spikeStrength)
                    }
                }
            }
        }

        // Shadow-gated chroma denoise keeps BOOST 10x/20x skies velvet-clean without softening stars
        val denoiseAmt = (0.48f + 0.14f * (boostGain.coerceAtLeast(1f) / 10f).coerceAtMost(1.5f)).coerceIn(0.45f, 0.88f)
        applyShadowChromaDenoise(out, w, h, radius = max(2, min(w, h) / 220), strength = denoiseAmt)
        return encodeLinearArrayToBitmap(out, w, h)
    }

    /**
     * Cat Vision / Light-Convergence Telescope Mode (usable in both Night & Astro Red Zone):
     * Models feline tapetum lucidum (~2x effective rod reflection at 500 nm) + human mesopic vision,
     * converging shadows smoothly toward pure radiant light with soft highlight preservation.
     */
    internal fun developCatVisionMaster(
        linear: FloatArray,
        w: Int,
        h: Int,
        dream: Float,
        astroPreClean: Boolean
    ): Bitmap {
        val count = w * h
        val work = linear.copyOf()

        // Measure real median luminance so bright daylight stays clean & luminous without blowing out
        val lumaSamples = ArrayList<Float>(512)
        val lumaStep = max(1, count / 512)
        var li = 0
        while (li < count) {
            val i3 = li * 3
            lumaSamples.add(0.2126f * work[i3] + 0.7152f * work[i3 + 1] + 0.0722f * work[i3 + 2])
            li += lumaStep
        }
        lumaSamples.sort()
        val med = if (lumaSamples.isNotEmpty()) lumaSamples[lumaSamples.size / 2] else 0.01f
        val isDark = med < 0.05f

        // Hot-pixel suppression when paired with Astro or in dark night scenes
        if (astroPreClean || isDark) {
            for (y in 1 until h - 1) {
                for (x in 1 until w - 1) {
                    val i3 = (y * w + x) * 3
                    val cL = 0.2126f * work[i3] + 0.7152f * work[i3 + 1] + 0.0722f * work[i3 + 2]
                    val n1 = ((y - 1) * w + x) * 3
                    val n2 = ((y + 1) * w + x) * 3
                    val n3 = (y * w + (x - 1)) * 3
                    val n4 = (y * w + (x + 1)) * 3
                    val avgR = (work[n1] + work[n2] + work[n3] + work[n4]) * 0.25f
                    val avgG = (work[n1 + 1] + work[n2 + 1] + work[n3 + 1] + work[n4 + 1]) * 0.25f
                    val avgB = (work[n1 + 2] + work[n2 + 2] + work[n3 + 2] + work[n4 + 2]) * 0.25f
                    val avgL = 0.2126f * avgR + 0.7152f * avgG + 0.0722f * avgB
                    if (cL > avgL + 0.25f && avgL < 0.16f) {
                        work[i3] = avgR; work[i3 + 1] = avgG; work[i3 + 2] = avgB
                    }
                }
            }
        }

        // Photon-convergence curve: lifts every dark tone smoothly toward radiant light
        val gain = if (isDark) (10f + 28f * dream) else (1.15f + 1.35f * dream)
        val norm = asinh(gain)
        val out = FloatArray(count * 3)

        for (i in 0 until count) {
            val i3 = i * 3
            val r = work[i3]
            val g = work[i3 + 1]
            val b = work[i3 + 2]

            // Feline tapetum lucidum + human mesopic sensitivity (peaks around ~500 nm cyan-emerald)
            val rodSignal = 0.18f * r + 0.62f * g + 0.20f * b
            val lum = if (isDark) {
                (asinh(rodSignal * gain) / norm).coerceIn(0f, 1f)
            } else {
                // Daylight light-convergence: gentle luminous lift with soft shoulder
                val lIn = 0.2126f * r + 0.7152f * g + 0.0722f * b
                (asinh(lIn * gain) / norm).coerceIn(0f, 1f)
            }

            // Everything converges softly toward luminous light (zero dead-black crush)
            val lightFloor = if (isDark) 0.04f + 0.14f * dream else 0.02f + 0.06f * dream
            val convLum = (lightFloor + lum * (1f - lightFloor)).coerceIn(0f, 1f)

            // Blend natural human hue with luminous tapetum gold/cyan radiance
            val origLum = max(1e-5f, 0.2126f * r + 0.7152f * g + 0.0722f * b)
            val hr = (r / origLum * convLum).coerceIn(0f, 1f)
            val hg = (g / origLum * convLum).coerceIn(0f, 1f)
            val hb = (b / origLum * convLum).coerceIn(0f, 1f)

            // Keep natural hue intact while adding subtle luminous tapetum radiance
            val radMix = (if (astroPreClean) 0.22f else 0.14f) + 0.18f * dream
            val radR = (convLum * (if (astroPreClean) 1.08f else 0.94f)).coerceIn(0f, 1f)
            val radG = (convLum * 1.04f).coerceIn(0f, 1f)
            val radB = (convLum * (if (astroPreClean) 0.92f else 1.08f)).coerceIn(0f, 1f)

            val mr = (hr * (1f - radMix) + radR * radMix).coerceIn(0f, 1f)
            val mg = (hg * (1f - radMix) + radG * radMix).coerceIn(0f, 1f)
            val mb = (hb * (1f - radMix) + radB * radMix).coerceIn(0f, 1f)
            val ml = 0.2126f * mr + 0.7152f * mg + 0.0722f * mb
            val catSat = 1.16f + 0.18f * dream
            out[i3] = (ml + (mr - ml) * catSat).coerceIn(0f, 1f)
            out[i3 + 1] = (ml + (mg - ml) * catSat).coerceIn(0f, 1f)
            out[i3 + 2] = (ml + (mb - ml) * catSat).coerceIn(0f, 1f)
        }

        // Ethereal light-halo convergence pass (everything radiates & merges softly into light)
        val haloMix = 0.22f + 0.32f * dream
        val copy = out.copyOf()
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val idx = (y * w + x) * 3
                var sr = 0f; var sg = 0f; var sb = 0f
                for (ky in -1..1) {
                    for (kx in -1..1) {
                        val ni = ((y + ky) * w + (x + kx)) * 3
                        sr += copy[ni]; sg += copy[ni + 1]; sb += copy[ni + 2]
                    }
                }
                sr /= 9f; sg /= 9f; sb /= 9f
                // Blend upward toward soft radiant bloom (never darkens highlights)
                out[idx] = max(copy[idx], copy[idx] * (1f - haloMix) + sr * haloMix).coerceIn(0f, 1f)
                out[idx + 1] = max(copy[idx + 1], copy[idx + 1] * (1f - haloMix) + sg * haloMix).coerceIn(0f, 1f)
                out[idx + 2] = max(copy[idx + 2], copy[idx + 2] * (1f - haloMix) + sb * haloMix).coerceIn(0f, 1f)
            }
        }

        return encodeLinearArrayToBitmap(out, w, h)
    }

    internal fun developMaster(
        linear: FloatArray,
        w: Int,
        h: Int,
        evLiftStops: Double,
        dream: Float,
        isDaylight: Boolean,
        boostGain: Float = 1f
    ): Bitmap {
        val count = w * h

        // Measure linear background anchor (25th percentile) & median luminance for Auto-Calc Log D
        val lumaSamples = ArrayList<Float>(512)
        val step = max(1, count / 512)
        var si = 0
        while (si < count) {
            val s3 = si * 3
            lumaSamples.add(0.2126f * linear[s3] + 0.7152f * linear[s3 + 1] + 0.0722f * linear[s3 + 2])
            si += step
        }
        lumaSamples.sort()
        val anchorBg = if (lumaSamples.isNotEmpty()) {
            max(0.002f, lumaSamples[(lumaSamples.size * 0.25f).toInt().coerceIn(0, lumaSamples.size - 1)])
        } else 0.02f

        // VeraLux-inspired Target Bg:
        // - Night mode low dream -> 0.18 (clean bright night)
        // - Night-to-Daylight high dream -> 0.40 (middle-bright daytime feel!)
        // - Actual daylight -> preserve native luminance with gentle highlight-safe shoulder
        val targetBg = when {
            isDaylight -> (0.34f + 0.06f * dream)
            else -> (0.16f + 0.28f * dream) // 0.16 (Blue Zone night) -> 0.44 (Red Zone daylight!)
        }

        // Cool white balance FIRST when lifting night -> daylight to strip orange sodium/terrace cast
        // (matching VeraLux + Snapseed daylight formula: Temperature -35, Tint -5)
        val rWb = if (isDaylight) 1.0f + 0.04f * dream else 1.0f - 0.10f * dream
        val gWb = if (isDaylight) 1.0f + 0.01f * dream else 1.0f - 0.01f * dream
        val bWb = if (isDaylight) 1.0f - 0.03f * dream else 1.0f + 0.14f * dream

        // Auto-Calc hyperbolic Log D strength with Protect b = 6.0 highlight/lamp recovery
        val protectB = 6.0f
        val dStrength = if (isDaylight) {
            (0.6f + 1.4f * dream)
        } else {
            // Solve roughly for asinh(D * anchorBg) / asinh(D) ~= targetBg
            ((targetBg / anchorBg) * (1.2f + 1.6f * dream)).coerceIn(1.2f, 22.0f)
        }
        val normAsinh = asinh(dStrength)
        val colorGrip = if (isDaylight) 0.94f else (0.98f - 0.06f * dream)

        val developed = FloatArray(count * 3)
        for (i in 0 until count) {
            val i3 = i * 3
            val r0 = linear[i3] * rWb
            val g0 = linear[i3 + 1] * gWb
            val b0 = linear[i3 + 2] * bWb

            val lum = max(1e-6f, 0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0)

            val stretchedLum = if (isDaylight) {
                val gain = 2.0.pow((evLiftStops * (0.20 + 0.30 * dream)).coerceIn(-1.5, 1.5)).toFloat()
                val lG = lum * gain
                // Gentle filmic shoulder protects bright clouds/sunlight (keeps whites ~1-2%)
                (lG * (1f + lG / (protectB * protectB))) / (1f + lG * 0.45f)
            } else {
                // Pure-vector hyperbolic stretch on luminance with Protect b highlight roll-off
                val s = asinh(lum * dStrength) / normAsinh
                (s * (1f + s / protectB)) / (1f + s * (1f / protectB))
            }.coerceIn(0f, 1f)

            // Preserve original chromaticity vector (scaled by Color Grip)
            val ratio = (stretchedLum / lum).coerceAtMost(24f)
            var r = (r0 * ratio) * colorGrip + stretchedLum * (1f - colorGrip)
            var g = (g0 * ratio) * colorGrip + stretchedLum * (1f - colorGrip)
            var b = (b0 * ratio) * colorGrip + stretchedLum * (1f - colorGrip)

            // Contrast + saturation punch after cooling WB (prevents foggy washed-out look)
            val contrast = if (isDaylight) 1.04f else (1.06f + 0.14f * dream)
            r = ((r - 0.5f) * contrast + 0.5f).coerceIn(0f, 1f)
            g = ((g - 0.5f) * contrast + 0.5f).coerceIn(0f, 1f)
            b = ((b - 0.5f) * contrast + 0.5f).coerceIn(0f, 1f)

            val lFinal = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val sat = if (isDaylight) (1.16f + 0.16f * dream) else (1.20f + 0.24f * dream)
            developed[i3] = (lFinal + (r - lFinal) * sat).coerceIn(0f, 1f)
            developed[i3 + 1] = (lFinal + (g - lFinal) * sat).coerceIn(0f, 1f)
            developed[i3 + 2] = (lFinal + (b - lFinal) * sat).coerceIn(0f, 1f)
        }

        val glowMix = if (dream > 0.35f) ((dream - 0.35f) / 0.65f) * (if (isDaylight) 0.14f else 0.18f) else 0f
        if (!isDaylight) {
            // Night Sight multi-scale local tone mapping: lifts dark shadows far more than bright lights
            // while restoring crisp local micro-contrast instead of flat haze
            applyLocalToneMapping(
                rgb = developed,
                w = w,
                h = h,
                strength = (0.48f + 0.32f * dream + 0.10f * (boostGain.coerceAtLeast(1f) / 10f).coerceAtMost(1.5f)).coerceIn(0.42f, 0.95f),
                detailBoost = (1.18f + 0.28f * dream).coerceIn(1.1f, 1.55f)
            )
            // Shadow-gated chroma denoising: strong in noisy dark shadows, zero on bright crisp edges/highlights
            val denoiseStrength = (0.58f + 0.18f * (boostGain.coerceAtLeast(1f) / 10f).coerceAtMost(1.6f)).coerceIn(0.55f, 0.92f)
            applyShadowChromaDenoise(
                rgb = developed,
                w = w,
                h = h,
                radius = max(2, min(w, h) / 200),
                strength = denoiseStrength
            )
        }

        if (glowMix > 0f) {
            val copy = developed.copyOf()
            for (y in 1 until h - 1) {
                for (x in 1 until w - 1) {
                    val idx = (y * w + x) * 3
                    var sr = 0f; var sg = 0f; var sb = 0f
                    for (ky in -1..1) {
                        for (kx in -1..1) {
                            val ni = ((y + ky) * w + (x + kx)) * 3
                            sr += copy[ni]
                            sg += copy[ni + 1]
                            sb += copy[ni + 2]
                        }
                    }
                    sr /= 9f; sg /= 9f; sb /= 9f
                    developed[idx] = (copy[idx] * (1f - glowMix) + sr * glowMix).coerceIn(0f, 1f)
                    developed[idx + 1] = (copy[idx + 1] * (1f - glowMix) + sg * glowMix).coerceIn(0f, 1f)
                    developed[idx + 2] = (copy[idx + 2] * (1f - glowMix) + sb * glowMix).coerceIn(0f, 1f)
                }
            }
        }

        return encodeLinearArrayToBitmap(developed, w, h)
    }

    /**
     * Fast two-scale Night Sight local tone mapping (separable O(N) box-blur pyramid).
     * Separates slow illumination base from fine detail so shadows brighten cleanly
     * without crushing highlight contrast or looking foggy at BOOST 10x/20x.
     */
    private fun applyLocalToneMapping(
        rgb: FloatArray,
        w: Int,
        h: Int,
        strength: Float,
        detailBoost: Float
    ) {
        val count = w * h
        if (count <= 0 || w < 4 || h < 4) return

        val lum = FloatArray(count)
        for (i in 0 until count) {
            val i3 = i * 3
            lum[i] = 0.2126f * rgb[i3] + 0.7152f * rgb[i3 + 1] + 0.0722f * rgb[i3 + 2]
        }

        val rMid = max(2, min(w, h) / 96)
        val rCoarse = max(8, min(w, h) / 24)
        val midBase = boxBlur2D(lum, w, h, rMid)
        val coarseBase = boxBlur2D(midBase, w, h, rCoarse)

        val logGain = 1.0f + 2.4f * strength
        val norm = asinh(logGain)

        for (i in 0 until count) {
            val l = lum[i]
            if (l < 1e-5f) continue

            val b = coarseBase[i].coerceIn(0.0005f, 1f)
            val m = midBase[i].coerceIn(0.0005f, 1f)

            // Compress slow illumination base strongly in shadows, gently in bright regions
            val compBase = (asinh(b * logGain) / norm).coerceIn(0f, 1f)
            // Keep medium-scale shading natural & restore fine high-frequency detail
            val midRatio = (m / b).coerceIn(0.55f, 1.85f)
            val fineDetail = l - m

            // Local gain blend preserves bright stars/lamps while lifting dark regions crisply
            val targetL = (compBase * (0.65f + 0.35f * midRatio) + fineDetail * detailBoost).coerceIn(0f, 1f)
            val finalL = l * (1f - strength) + targetL * strength

            // Clamp ratio to prevent extreme shadow noise spikes
            val ratio = (finalL / l).coerceIn(0.45f, 3.2f)
            val i3 = i * 3
            rgb[i3] = (rgb[i3] * ratio).coerceIn(0f, 1f)
            rgb[i3 + 1] = (rgb[i3 + 1] * ratio).coerceIn(0f, 1f)
            rgb[i3 + 2] = (rgb[i3 + 2] * ratio).coerceIn(0f, 1f)
        }
    }

    /**
     * Shadow-gated chroma denoiser: blurs only (R-L, G-L, B-L) color differences
     * with a luminance mask so dark shadow color speckle disappears while edges
     * and bright colors stay razor-sharp.
     */
    private fun applyShadowChromaDenoise(
        rgb: FloatArray,
        w: Int,
        h: Int,
        radius: Int,
        strength: Float
    ) {
        val count = w * h
        if (count <= 0 || radius < 1 || w < 4 || h < 4) return

        val lum = FloatArray(count)
        val cR = FloatArray(count)
        val cG = FloatArray(count)
        val cB = FloatArray(count)

        for (i in 0 until count) {
            val i3 = i * 3
            val r = rgb[i3]
            val g = rgb[i3 + 1]
            val b = rgb[i3 + 2]
            val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
            lum[i] = l
            cR[i] = r - l
            cG[i] = g - l
            cB[i] = b - l
        }

        val sR = boxBlur2D(cR, w, h, radius)
        val sG = boxBlur2D(cG, w, h, radius)
        val sB = boxBlur2D(cB, w, h, radius)

        for (i in 0 until count) {
            val l = lum[i]
            // Full chroma denoise below l=0.06, tapers smoothly to ~0 above l=0.45
            val shadowMask = ((0.45f - l) / 0.39f).coerceIn(0f, 1f)
            val wMix = shadowMask * shadowMask * strength
            if (wMix <= 0.01f) continue

            val i3 = i * 3
            val newCR = cR[i] * (1f - wMix) + sR[i] * wMix
            val newCG = cG[i] * (1f - wMix) + sG[i] * wMix
            val newCB = cB[i] * (1f - wMix) + sB[i] * wMix

            rgb[i3] = (l + newCR).coerceIn(0f, 1f)
            rgb[i3 + 1] = (l + newCG).coerceIn(0f, 1f)
            rgb[i3 + 2] = (l + newCB).coerceIn(0f, 1f)
        }
    }

    /**
     * O(N) separable horizontal + vertical box blur (pseudo-Gaussian smooth base).
     */
    private fun boxBlur2D(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val r = radius.coerceIn(1, max(1, min(w, h) / 4))
        val tmp = FloatArray(src.size)
        val dst = FloatArray(src.size)

        // Horizontal pass using running sum
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            var cnt = 0
            for (x in 0..min(w - 1, r)) {
                sum += src[row + x]
                cnt++
            }
            for (x in 0 until w) {
                tmp[row + x] = sum / cnt
                val addX = x + r + 1
                if (addX < w) {
                    sum += src[row + addX]
                    cnt++
                }
                val remX = x - r
                if (remX >= 0) {
                    sum -= src[row + remX]
                    cnt--
                }
            }
        }

        // Vertical pass using running sum
        for (x in 0 until w) {
            var sum = 0f
            var cnt = 0
            for (y in 0..min(h - 1, r)) {
                sum += tmp[y * w + x]
                cnt++
            }
            for (y in 0 until h) {
                dst[y * w + x] = sum / cnt
                val addY = y + r + 1
                if (addY < h) {
                    sum += tmp[addY * w + x]
                    cnt++
                }
                val remY = y - r
                if (remY >= 0) {
                    sum -= tmp[remY * w + x]
                    cnt--
                }
            }
        }
        return dst
    }

    private fun encodeLinearArrayToBitmap(arr: FloatArray, w: Int, h: Int): Bitmap {
        val count = w * h
        val pixels = IntArray(count)
        val scale = (LIN_LUT_SIZE - 1).toFloat()
        for (i in 0 until count) {
            val i3 = i * 3
            val r = LINEAR_TO_SRGB[(arr[i3] * scale).toInt().coerceIn(0, LIN_LUT_SIZE - 1)]
            val g = LINEAR_TO_SRGB[(arr[i3 + 1] * scale).toInt().coerceIn(0, LIN_LUT_SIZE - 1)]
            val b = LINEAR_TO_SRGB[(arr[i3 + 2] * scale).toInt().coerceIn(0, LIN_LUT_SIZE - 1)]
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun bilerp(v00: Float, v10: Float, v01: Float, v11: Float, tx: Float, ty: Float): Float {
        val a = v00 + (v10 - v00) * tx
        val b = v01 + (v11 - v01) * tx
        return a + (b - a) * ty
    }

    /**
     * Standard PixInsight / Siril Midtones Transfer Function (MTF).
     */
    private fun mtf(m: Float, x: Float): Float {
        if (x <= 0f) return 0f
        if (x >= 1f) return 1f
        val num = (m - 1f) * x
        val den = (2f * m - 1f) * x - m
        return if (abs(den) < 1e-6f) x else (num / den).coerceIn(0f, 1f)
    }

    private fun addStarSpikes(
        buf: FloatArray,
        w: Int,
        h: Int,
        cx: Int,
        cy: Int,
        len: Int,
        strength: Float
    ) {
        // 4 cardinal + 2 diagonal subtle JWST-style rays
        val dirs = arrayOf(
            Pair(1f, 0f), Pair(-1f, 0f), Pair(0f, 1f), Pair(0f, -1f),
            Pair(0.866f, 0.5f), Pair(-0.866f, -0.5f)
        )
        for ((dx, dy) in dirs) {
            for (step in 1..len) {
                val px = (cx + dx * step).roundToInt()
                val py = (cy + dy * step).roundToInt()
                if (px < 0 || px >= w || py < 0 || py >= h) break
                val falloff = (1f - step.toFloat() / len).pow(2.0f) * strength
                val idx = (py * w + px) * 3
                buf[idx] = (buf[idx] + falloff * 0.92f).coerceIn(0f, 1f)
                buf[idx + 1] = (buf[idx + 1] + falloff * 0.96f).coerceIn(0f, 1f)
                buf[idx + 2] = (buf[idx + 2] + falloff * 1.05f).coerceIn(0f, 1f)
            }
        }
    }
}
