package com.lumiamoon.camera.processing

import android.graphics.Bitmap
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

/**
 * Constant-memory video-rate YUV_420_888 streaming frame stacker.
 * Reads Y plane directly for ultra-fast alignment and skips JPEG decode/encode overhead
 * so bursts can run at 24–30+ fps like a video stream.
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
        uvRowStride: Int,
        uvPixelStride: Int
    ) {
        if (sumRgb == null) {
            width = w
            height = h
            count = w * h

            val rgb = FloatArray(count * 3)
            val wgt = FloatArray(count)
            val luma = FloatArray(count)

            for (y in 0 until h) {
                val yOff = y * yRowStride
                val uvOff = (y shr 1) * uvRowStride
                val dstRow = y * w
                for (x in 0 until w) {
                    val yi = (yPlane[yOff + x].toInt() and 0xFF).toFloat()
                    val uIdx = uvOff + (x shr 1) * uvPixelStride
                    val ui = (uPlane[uIdx].toInt() and 0xFF) - 128f
                    val vi = (vPlane[uIdx].toInt() and 0xFF) - 128f

                    val r = srgbToLinear(((yi + 1.402f * vi) / 255f).coerceIn(0f, 1f))
                    val g = srgbToLinear(((yi - 0.344136f * ui - 0.714136f * vi) / 255f).coerceIn(0f, 1f))
                    val b = srgbToLinear(((yi + 1.772f * ui) / 255f).coerceIn(0f, 1f))

                    val di = dstRow + x
                    rgb[di * 3] = r
                    rgb[di * 3 + 1] = g
                    rgb[di * 3 + 2] = b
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

        val rgb = sumRgb ?: return
        val wgtArr = weightSum ?: return
        val lumaRef = refLuma ?: return

        val (dx, dy) = estimateShiftY(lumaRef, yPlane, width, height, yRowStride, maxShift = 12)
        for (y in 0 until height) {
            val sy = y + dy
            if (sy < 0 || sy >= height) continue
            val yOff = sy * yRowStride
            val uvOff = (sy shr 1) * uvRowStride
            val dstRow = y * width
            for (x in 0 until width) {
                val sx = x + dx
                if (sx < 0 || sx >= width) continue
                val yi = (yPlane[yOff + sx].toInt() and 0xFF).toFloat()
                val lumaNorm = yi / 255f
                val di = dstRow + x

                val diff = abs(lumaNorm - lumaRef[di])
                val wgt = when {
                    diff < 0.09f -> 1.0f
                    diff < 0.22f -> 0.35f
                    else -> 0.05f
                }

                val uIdx = uvOff + (sx shr 1) * uvPixelStride
                val ui = (uPlane[uIdx].toInt() and 0xFF) - 128f
                val vi = (vPlane[uIdx].toInt() and 0xFF) - 128f

                val r = srgbToLinear(((yi + 1.402f * vi) / 255f).coerceIn(0f, 1f))
                val g = srgbToLinear(((yi - 0.344136f * ui - 0.714136f * vi) / 255f).coerceIn(0f, 1f))
                val b = srgbToLinear(((yi + 1.772f * ui) / 255f).coerceIn(0f, 1f))

                rgb[di * 3] += r * wgt
                rgb[di * 3 + 1] += g * wgt
                rgb[di * 3 + 2] += b * wgt
                wgtArr[di] += wgt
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

    private fun estimateShiftY(
        refLuma: FloatArray,
        yPlane: ByteArray,
        w: Int,
        h: Int,
        yRowStride: Int,
        maxShift: Int
    ): Pair<Int, Int> {
        var bestDx = 0
        var bestDy = 0
        var bestError = Double.MAX_VALUE
        val step = 16

        for (dy in -maxShift..maxShift step 3) {
            for (dx in -maxShift..maxShift step 3) {
                var err = 0.0
                var samples = 0
                for (y in maxShift until h - maxShift step step) {
                    val refRow = y * w
                    val yOff = (y + dy) * yRowStride
                    for (x in maxShift until w - maxShift step step) {
                        val cl = (yPlane[yOff + x + dx].toInt() and 0xFF) / 255f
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

        val effectiveLift = if (isDaylight && evLiftStops > 0.0) {
            evLiftStops * (0.25 + 0.35 * dream)
        } else if (evLiftStops <= 0.0) {
            evLiftStops
        } else {
            evLiftStops * (0.55 + 0.45 * dream)
        }
        val gain = 2.0.pow(effectiveLift).toFloat()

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
                val rrDay = (r * 1.15f) / (1f + r * 1.15f)
                val ggDay = (g * 1.15f) / (1f + g * 1.15f)
                val bbDay = (b * 1.15f) / (1f + b * 1.15f)
                r = r.coerceIn(0f, 1f) * (1f - dream * 0.5f) + rrDay * (dream * 0.5f)
                g = g.coerceIn(0f, 1f) * (1f - dream * 0.5f) + ggDay * (dream * 0.5f)
                b = b.coerceIn(0f, 1f) * (1f - dream * 0.5f) + bbDay * (dream * 0.5f)
            } else {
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
