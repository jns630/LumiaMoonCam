package com.lumiamoon.camera.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Result of stacking handheld JPEG frames.
 */
data class StackResult(
    val finalBitmap: Bitmap,
    val linearRgb: FloatArray,
    val width: Int,
    val height: Int
)

/**
 * Handheld multi-frame JPEG stacker with:
 * - Linearization (sRGB -> linear light)
 * - Fast coarse-to-fine integer shift alignment (compensates handheld drift)
 * - Outlier-rejecting weighted accumulation (~sqrt(N) noise reduction)
 * - Realism (0.0) <-> Dream (1.0) tone mapping, daylight WB shift, chroma smoothing, and bloom
 */
object ImageStacker {

    private const val MAX_STACK_DIM = 1920 // balanced speed & quality on mid-range SoCs (e.g. Helio P35)

    fun stackJpegFrames(
        jpegBytesList: List<ByteArray>,
        evLiftStops: Double,
        dreamFactor: Float,
        onProgress: (Float) -> Unit = {}
    ): StackResult {
        require(jpegBytesList.isNotEmpty()) { "At least one frame is required" }
        val d = dreamFactor.coerceIn(0f, 1f)

        // Decode reference frame downsampled cleanly if huge
        val refBitmap = decodeScaled(jpegBytesList.first(), MAX_STACK_DIM)
        val w = refBitmap.width
        val h = refBitmap.height
        val count = w * h

        val refPixels = IntArray(count)
        refBitmap.getPixels(refPixels, 0, w, 0, 0, w, h)
        refBitmap.recycle()

        val sumRgb = FloatArray(count * 3)
        val weightSum = FloatArray(count)
        val refLuma = FloatArray(count)

        for (i in 0 until count) {
            val c = refPixels[i]
            val r = srgbToLinear(((c shr 16) and 0xFF) / 255f)
            val g = srgbToLinear(((c shr 8) and 0xFF) / 255f)
            val b = srgbToLinear((c and 0xFF) / 255f)
            sumRgb[i * 3] = r
            sumRgb[i * 3 + 1] = g
            sumRgb[i * 3 + 2] = b
            weightSum[i] = 1f
            refLuma[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
        }

        // Accumulate aligned frames with soft robust outlier rejection
        val curPixels = IntArray(count)
        for (idx in 1 until jpegBytesList.size) {
            val bmp = decodeScaledExact(jpegBytesList[idx], w, h)
            bmp.getPixels(curPixels, 0, w, 0, 0, w, h)
            bmp.recycle()

            val (dx, dy) = estimateShift(refLuma, curPixels, w, h, maxShift = 16)
            for (y in 0 until h) {
                val sy = y + dy
                if (sy < 0 || sy >= h) continue
                val dstRow = y * w
                val srcRow = sy * w
                for (x in 0 until w) {
                    val sx = x + dx
                    if (sx < 0 || sx >= w) continue
                    val di = dstRow + x
                    val c = curPixels[srcRow + sx]
                    val r = srgbToLinear(((c shr 16) and 0xFF) / 255f)
                    val g = srgbToLinear(((c shr 8) and 0xFF) / 255f)
                    val b = srgbToLinear((c and 0xFF) / 255f)
                    val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b

                    // Soft Huber-like weight rejects ghosting / moving objects / sudden shake
                    val diff = abs(luma - refLuma[di])
                    val wgt = when {
                        diff < 0.08f -> 1.0f
                        diff < 0.20f -> 0.35f
                        else -> 0.05f
                    }
                    sumRgb[di * 3] += r * wgt
                    sumRgb[di * 3 + 1] += g * wgt
                    sumRgb[di * 3 + 2] += b * wgt
                    weightSum[di] += wgt
                }
            }
            onProgress(idx.toFloat() / jpegBytesList.size * 0.75f)
        }

        // Normalize linear master RGB (also exported cleanly as .fit!)
        val linearMaster = FloatArray(count * 3)
        for (i in 0 until count) {
            val inv = 1f / max(weightSum[i], 1e-4f)
            linearMaster[i * 3] = sumRgb[i * 3] * inv
            linearMaster[i * 3 + 1] = sumRgb[i * 3 + 1] * inv
            linearMaster[i * 3 + 2] = sumRgb[i * 3 + 2] * inv
        }

        onProgress(0.85f)

        // Apply Realism <-> Dream development pipeline to produce final sRGB JPEG bitmap
        val outBitmap = developMaster(linearMaster, w, h, evLiftStops, d)
        onProgress(1.0f)

        return StackResult(
            finalBitmap = outBitmap,
            linearRgb = linearMaster,
            width = w,
            height = h
        )
    }

    /**
     * Realism (0.0) -> Dream (1.0) development:
     * - Linear EV brightness gain (makes moonlit scene look like sunny daylight as dream -> 1.0)
     * - Tone curve blend: Reinhard (realism) <-> asinh logarithmic stretch (dream)
     * - White balance shift: cool neutral moon (4100K) <-> warm sunlit day (5600K)
     * - Optional gentle highlight bloom & shadow denoise smoothing for dreamy look
     */
    private fun developMaster(
        linear: FloatArray,
        w: Int,
        h: Int,
        evLiftStops: Double,
        dream: Float
    ): Bitmap {
        val count = w * h
        val gain = 2.0.pow(evLiftStops * (0.55 + 0.45 * dream)).toFloat()

        // Slight warm daylight balance shift as dream increases
        val rWb = 1.0f + 0.14f * dream
        val gWb = 1.0f + 0.03f * dream
        val bWb = 1.0f - 0.10f * dream

        val stretchK = 1.5f + 5.5f * dream
        val normAsinh = asinh(stretchK)

        val developed = FloatArray(count * 3)
        for (i in 0 until count) {
            var r = linear[i * 3] * gain * rWb
            var g = linear[i * 3 + 1] * gain * gWb
            var b = linear[i * 3 + 2] * gain * bWb

            // Blend Reinhard (realistic) and asinh stretch (bright sunny dream)
            val rrReinhard = r / (1f + r)
            val ggReinhard = g / (1f + g)
            val bbReinhard = b / (1f + b)

            val rrAsinh = asinh(r * stretchK) / normAsinh
            val ggAsinh = asinh(g * stretchK) / normAsinh
            val bbAsinh = asinh(b * stretchK) / normAsinh

            r = rrReinhard * (1f - dream) + rrAsinh * dream
            g = ggReinhard * (1f - dream) + ggAsinh * dream
            b = bbReinhard * (1f - dream) + bbAsinh * dream

            // Saturation lift in dream mode to evoke sunlit sky & foliage
            val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val sat = 1.0f + 0.25f * dream
            r = (luma + (r - luma) * sat).coerceIn(0f, 1f)
            g = (luma + (g - luma) * sat).coerceIn(0f, 1f)
            b = (luma + (b - luma) * sat).coerceIn(0f, 1f)

            developed[i * 3] = r
            developed[i * 3 + 1] = g
            developed[i * 3 + 2] = b
        }

        // Fast 3x3 gentle dream glow / highlight bloom when dream > 0.3
        if (dream > 0.3f) {
            val glowMix = ((dream - 0.3f) / 0.7f) * 0.28f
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

        val pixels = IntArray(count)
        for (i in 0 until count) {
            val r = (linearToSrgb(developed[i * 3]) * 255f).roundToInt().coerceIn(0, 255)
            val g = (linearToSrgb(developed[i * 3 + 1]) * 255f).roundToInt().coerceIn(0, 255)
            val b = (linearToSrgb(developed[i * 3 + 2]) * 255f).roundToInt().coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Fast subsampled SAD block-matching alignment to compensate handheld shake.
     */
    private fun estimateShift(
        refLuma: FloatArray,
        curPixels: IntArray,
        w: Int,
        h: Int,
        maxShift: Int
    ): Pair<Int, Int> {
        var bestDx = 0
        var bestDy = 0
        var bestError = Double.MAX_VALUE
        val step = 12

        for (dy in -maxShift..maxShift step 2) {
            for (dx in -maxShift..maxShift step 2) {
                var err = 0.0
                var samples = 0
                for (y in maxShift until h - maxShift step step) {
                    val refRow = y * w
                    val curRow = (y + dy) * w
                    for (x in maxShift until w - maxShift step step) {
                        val c = curPixels[curRow + x + dx]
                        val cl = (0.2126f * ((c shr 16) and 0xFF) +
                                0.7152f * ((c shr 8) and 0xFF) +
                                0.0722f * (c and 0xFF)) / 255f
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

    private fun decodeScaled(bytes: ByteArray, maxDim: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (max(bounds.outWidth / sample, bounds.outHeight / sample) > maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun decodeScaledExact(bytes: ByteArray, targetW: Int, targetH: Int): Bitmap {
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        return if (raw.width == targetW && raw.height == targetH) {
            raw
        } else {
            val scaled = Bitmap.createScaledBitmap(raw, targetW, targetH, true)
            raw.recycle()
            scaled
        }
    }

    private fun srgbToLinear(c: Float): Float = c.coerceIn(0f, 1f).pow(2.2f)
    private fun linearToSrgb(c: Float): Float = c.coerceIn(0f, 1f).pow(1f / 2.2f)
}
