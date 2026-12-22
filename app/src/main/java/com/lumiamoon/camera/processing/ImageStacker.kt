package com.lumiamoon.camera.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

data class StackResult(
    val finalBitmap: Bitmap,
    val linearRgb: FloatArray,
    val width: Int,
    val height: Int,
    val stackedFrameCount: Int
)

class StreamingStacker(
    private val maxStackDim: Int = 1600
) {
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
    private var scratchPixels: IntArray? = null

    fun addFrame(jpegBytes: ByteArray) {
        if (sumRgb == null) {
            val refBitmap = decodeScaled(jpegBytes, maxStackDim)
            width = refBitmap.width
            height = refBitmap.height
            count = width * height

            val refPixels = IntArray(count)
            refBitmap.getPixels(refPixels, 0, width, 0, 0, width, height)
            refBitmap.recycle()

            val rgb = FloatArray(count * 3)
            val wgt = FloatArray(count)
            val luma = FloatArray(count)

            for (i in 0 until count) {
                val c = refPixels[i]
                val r = srgbToLinear(((c shr 16) and 0xFF) / 255f)
                val g = srgbToLinear(((c shr 8) and 0xFF) / 255f)
                val b = srgbToLinear((c and 0xFF) / 255f)
                rgb[i * 3] = r
                rgb[i * 3 + 1] = g
                rgb[i * 3 + 2] = b
                wgt[i] = 1f
                luma[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
            }

            sumRgb = rgb
            weightSum = wgt
            refLuma = luma
            scratchPixels = IntArray(count)
            framesAccumulated = 1
            return
        }

        val rgb = sumRgb ?: return
        val wgtArr = weightSum ?: return
        val lumaRef = refLuma ?: return
        val curPixels = scratchPixels ?: IntArray(count).also { scratchPixels = it }

        val bmp = decodeScaledExact(jpegBytes, width, height)
        bmp.getPixels(curPixels, 0, width, 0, 0, width, height)
        bmp.recycle()

        val (dx, dy) = estimateShift(lumaRef, curPixels, width, height, maxShift = 16)
        for (y in 0 until height) {
            val sy = y + dy
            if (sy < 0 || sy >= height) continue
            val dstRow = y * width
            val srcRow = sy * width
            for (x in 0 until width) {
                val sx = x + dx
                if (sx < 0 || sx >= width) continue
                val di = dstRow + x
                val c = curPixels[srcRow + sx]
                val r = srgbToLinear(((c shr 16) and 0xFF) / 255f)
                val g = srgbToLinear(((c shr 8) and 0xFF) / 255f)
                val b = srgbToLinear((c and 0xFF) / 255f)
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b

                val diff = abs(luma - lumaRef[di])
                val w = when {
                    diff < 0.08f -> 1.0f
                    diff < 0.20f -> 0.35f
                    else -> 0.05f
                }
                rgb[di * 3] += r * w
                rgb[di * 3 + 1] += g * w
                rgb[di * 3 + 2] += b * w
                wgtArr[di] += w
            }
        }
        framesAccumulated++
    }

    fun finalize(
        evLiftStops: Double,
        dreamFactor: Float,
        isDaylightScene: Boolean = false
    ): StackResult {
        val rgb = checkNotNull(sumRgb) { "No frames accumulated" }
        val wgtArr = checkNotNull(weightSum)
        val linearMaster = FloatArray(count * 3)
        for (i in 0 until count) {
            val inv = 1f / max(wgtArr[i], 1e-4f)
            linearMaster[i * 3] = rgb[i * 3] * inv
            linearMaster[i * 3 + 1] = rgb[i * 3 + 1] * inv
            linearMaster[i * 3 + 2] = rgb[i * 3 + 2] * inv
        }
        val outBitmap = ImageStacker.developMaster(
            linear = linearMaster,
            w = width,
            h = height,
            evLiftStops = evLiftStops,
            dream = dreamFactor.coerceIn(0f, 1f),
            isDaylight = isDaylightScene
        )
        return StackResult(
            finalBitmap = outBitmap,
            linearRgb = linearMaster,
            width = width,
            height = height,
            stackedFrameCount = framesAccumulated
        )
    }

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
        val step = 16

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
}

object ImageStacker {

    internal fun developMaster(
        linear: FloatArray,
        w: Int,
        h: Int,
        evLiftStops: Double,
        dream: Float,
        isDaylight: Boolean
    ): Bitmap {
        val count = w * h

        // In bright daylight avoid aggressive positive multiplier so skies never turn pure white
        val effectiveLift = if (isDaylight && evLiftStops > 0.0) {
            evLiftStops * (0.25 + 0.35 * dream)
        } else if (evLiftStops <= 0.0) {
            evLiftStops
        } else {
            evLiftStops * (0.55 + 0.45 * dream)
        }
        val gain = 2.0.pow(effectiveLift).toFloat()

        // Warm golden daylight shift on Dream mode
        val rWb = 1.0f + (if (isDaylight) 0.08f else 0.14f) * dream
        val gWb = 1.0f + 0.02f * dream
        val bWb = 1.0f - (if (isDaylight) 0.06f else 0.10f) * dream

        val stretchK = 1.5f + 5.5f * dream
        val normAsinh = asinh(stretchK)

        val developed = FloatArray(count * 3)
        for (i in 0 until count) {
            var r = linear[i * 3] * gain * rWb
            var g = linear[i * 3 + 1] * gain * gWb
            var b = linear[i * 3 + 2] * gain * bWb

            if (isDaylight) {
                // Filmic highlight-preserving curve for actual daylight (prevents blown-out white)
                val rrDay = (r * 1.15f) / (1f + r * 1.15f)
                val ggDay = (g * 1.15f) / (1f + g * 1.15f)
                val bbDay = (b * 1.15f) / (1f + b * 1.15f)
                r = r.coerceIn(0f, 1f) * (1f - dream * 0.5f) + rrDay * (dream * 0.5f)
                g = g.coerceIn(0f, 1f) * (1f - dream * 0.5f) + ggDay * (dream * 0.5f)
                b = b.coerceIn(0f, 1f) * (1f - dream * 0.5f) + bbDay * (dream * 0.5f)
            } else {
                // Night mode: blend Reinhard (realism) and asinh stretch (bright sunny dream)
                val rrReinhard = r / (1f + r)
                val ggReinhard = g / (1f + g)
                val bbReinhard = b / (1f + b)

                val rrAsinh = asinh(r * stretchK) / normAsinh
                val ggAsinh = asinh(g * stretchK) / normAsinh
                val bbAsinh = asinh(b * stretchK) / normAsinh

                r = rrReinhard * (1f - dream) + rrAsinh * dream
                g = ggReinhard * (1f - dream) + ggAsinh * dream
                b = bbReinhard * (1f - dream) + bbAsinh * dream
            }

            val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val sat = 1.0f + (if (isDaylight) 0.16f else 0.25f) * dream
            r = (luma + (r - luma) * sat).coerceIn(0f, 1f)
            g = (luma + (g - luma) * sat).coerceIn(0f, 1f)
            b = (luma + (b - luma) * sat).coerceIn(0f, 1f)

            developed[i * 3] = r
            developed[i * 3 + 1] = g
            developed[i * 3 + 2] = b
        }

        if (dream > 0.35f) {
            val glowMix = ((dream - 0.35f) / 0.65f) * (if (isDaylight) 0.18f else 0.28f)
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

    private fun linearToSrgb(c: Float): Float = c.coerceIn(0f, 1f).pow(1f / 2.2f)
}
