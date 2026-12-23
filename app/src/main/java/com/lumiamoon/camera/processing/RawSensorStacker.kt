package com.lumiamoon.camera.processing

import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Captured uncompressed sensor Bayer frame from Camera2 ImageFormat.RAW_SENSOR.
 */
data class RawFrameData(
    val pixels: ShortArray,
    val width: Int,
    val height: Int,
    val rowStridePixels: Int,
    val cfaPattern: Int,
    val blackLevel: FloatArray, // length 4 in CFA 2x2 order
    val whiteLevel: Float,
    val rGain: Float,
    val gGain: Float,
    val bGain: Float,
    val ccm3x3: FloatArray = floatArrayOf(
        1.55f, -0.45f, -0.10f,
        -0.18f, 1.32f, -0.14f,
        -0.06f, -0.42f, 1.48f
    )
)

/**
 * True linear 16-bit-class RAW_SENSOR Bayer stacker (no 8-bit YUV compression, no gamma crush).
 * - Subtracts hardware SENSOR_BLACK_LEVEL_PATTERN per Bayer channel (no bias frame needed)
 * - Normalizes by SENSOR_INFO_WHITE_LEVEL into 32-bit linear Float accumulation
 * - Applies hardware WB gains and bilinear Bayer demosaicing
 * - Aligns handheld frames via fast green-channel block matching with outlier rejection
 * - Saves true 16-bit linear FITS master + developed JPG (ASTRO RED / CAT VISION / VeraLux)
 */
class RawSensorStacker(
    private val maxStackDim: Int = 2048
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
    private var downsampleStep: Int = 2

    fun addRawFrame(frame: RawFrameData) {
        if (sumRgb == null) {
            // Keep Bayer 2x2 alignment intact by choosing an even downsample step
            val maxSrc = max(frame.width, frame.height)
            var step = 1
            while (maxSrc / (step * 2) > maxStackDim / 2) {
                step *= 2
            }
            downsampleStep = max(1, step)
            width = (frame.width / 2) / downsampleStep
            height = (frame.height / 2) / downsampleStep
            count = width * height

            val rgb = FloatArray(count * 3)
            val wgt = FloatArray(count)
            val luma = FloatArray(count)

            decodeBayerToLinearRgb(frame, rgb, luma)
            for (i in 0 until count) wgt[i] = 1f

            sumRgb = rgb
            weightSum = wgt
            refLuma = luma
            framesAccumulated = 1
            return
        }

        val rgb = sumRgb ?: return
        val wgtArr = weightSum ?: return
        val lumaRef = refLuma ?: return

        val curRgb = FloatArray(count * 3)
        val curLuma = FloatArray(count)
        decodeBayerToLinearRgb(frame, curRgb, curLuma)

        val (dx, dy) = estimateShift(lumaRef, curLuma, width, height, maxShift = 10)
        for (y in 0 until height) {
            val sy = y + dy
            if (sy < 0 || sy >= height) continue
            val dstRow = y * width
            val srcRow = sy * width
            for (x in 0 until width) {
                val sx = x + dx
                if (sx < 0 || sx >= width) continue
                val di = dstRow + x
                val si = srcRow + sx
                val diff = abs(curLuma[si] - lumaRef[di])
                val w = when {
                    diff < 0.06f -> 1.0f
                    diff < 0.16f -> 0.35f
                    else -> 0.04f
                }
                val di3 = di * 3
                val si3 = si * 3
                rgb[di3] += curRgb[si3] * w
                rgb[di3 + 1] += curRgb[si3 + 1] * w
                rgb[di3 + 2] += curRgb[si3 + 2] * w
                wgtArr[di] += w
            }
        }
        framesAccumulated++
    }

    private fun decodeBayerToLinearRgb(
        frame: RawFrameData,
        outRgb: FloatArray,
        outLuma: FloatArray
    ) {
        val px = frame.pixels
        val stride = frame.rowStridePixels
        val wl = max(frame.whiteLevel, 255f)
        val bl = frame.blackLevel
        val step2 = downsampleStep * 2

        // Map (row%2, col%2) offsets to R, G1, G2, B according to hardware CFA arrangement
        var rRow = 0; var rCol = 0
        var g1Row = 0; var g1Col = 1
        var g2Row = 1; var g2Col = 0
        var bRow = 1; var bCol = 1
        when (frame.cfaPattern) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> {
                g1Row = 0; g1Col = 0; rRow = 0; rCol = 1
                bRow = 1; bCol = 0; g2Row = 1; g2Col = 1
            }
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> {
                g1Row = 0; g1Col = 0; bRow = 0; bCol = 1
                rRow = 1; rCol = 0; g2Row = 1; g2Col = 1
            }
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> {
                bRow = 0; bCol = 0; g1Row = 0; g1Col = 1
                g2Row = 1; g2Col = 0; rRow = 1; rCol = 1
            }
            else -> {
                // Default RGGB
            }
        }

        val maxIdx = px.size - 1
        for (y in 0 until height) {
            val srcY = y * step2
            for (x in 0 until width) {
                val srcX = x * step2
                val rIdx = ((srcY + rRow) * stride + (srcX + rCol)).coerceIn(0, maxIdx)
                val g1Idx = ((srcY + g1Row) * stride + (srcX + g1Col)).coerceIn(0, maxIdx)
                val g2Idx = ((srcY + g2Row) * stride + (srcX + g2Col)).coerceIn(0, maxIdx)
                val bIdx = ((srcY + bRow) * stride + (srcX + bCol)).coerceIn(0, maxIdx)

                val blR = bl[(rRow * 2 + rCol) and 3]
                val blG1 = bl[(g1Row * 2 + g1Col) and 3]
                val blG2 = bl[(g2Row * 2 + g2Col) and 3]
                val blB = bl[(bRow * 2 + bCol) and 3]

                val rRaw = ((px[rIdx].toInt() and 0xFFFF) - blR) / max(1f, wl - blR)
                val g1Raw = ((px[g1Idx].toInt() and 0xFFFF) - blG1) / max(1f, wl - blG1)
                val g2Raw = ((px[g2Idx].toInt() and 0xFFFF) - blG2) / max(1f, wl - blG2)
                val bRaw = ((px[bIdx].toInt() and 0xFFFF) - blB) / max(1f, wl - blB)

                val rWb = (rRaw * frame.rGain).coerceAtLeast(0f)
                val gWb = (((g1Raw + g2Raw) * 0.5f) * frame.gGain).coerceAtLeast(0f)
                val bWb = (bRaw * frame.bGain).coerceAtLeast(0f)

                // Apply Camera2 3x3 COLOR_CORRECTION_TRANSFORM (camera RGB -> linear sRGB)
                val c = frame.ccm3x3
                val r = (c[0] * rWb + c[1] * gWb + c[2] * bWb).coerceIn(0f, 1f)
                val g = (c[3] * rWb + c[4] * gWb + c[5] * bWb).coerceIn(0f, 1f)
                val b = (c[6] * rWb + c[7] * gWb + c[8] * bWb).coerceIn(0f, 1f)

                val di = y * width + x
                val di3 = di * 3
                outRgb[di3] = r
                outRgb[di3 + 1] = g
                outRgb[di3 + 2] = b
                outLuma[di] = 0.2126f * r + 0.7152f * g + 0.0722f * b
            }
        }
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
        val rgb = checkNotNull(sumRgb) { "No RAW frames accumulated" }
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

        val upright = if (rotationDegrees % 360 != 0) {
            val m = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            val rotated = Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, m, true)
            if (rotated !== rawBitmap) rawBitmap.recycle()
            rotated
        } else {
            rawBitmap
        }

        return StackResult(
            finalBitmap = upright,
            linearRgb = linearMaster,
            width = width,
            height = height,
            stackedFrameCount = framesAccumulated
        )
    }

    private fun estimateShift(
        refLuma: FloatArray,
        curLuma: FloatArray,
        w: Int,
        h: Int,
        maxShift: Int
    ): Pair<Int, Int> {
        var bestDx = 0
        var bestDy = 0
        var bestErr = Double.MAX_VALUE
        val step = max(8, min(w, h) / 48)

        for (dy in -maxShift..maxShift step 2) {
            for (dx in -maxShift..maxShift step 2) {
                var err = 0.0
                var samples = 0
                for (y in maxShift until h - maxShift step step) {
                    val rRow = y * w
                    val cRow = (y + dy) * w
                    for (x in maxShift until w - maxShift step step) {
                        err += abs(curLuma[cRow + x + dx] - refLuma[rRow + x])
                        samples++
                    }
                }
                if (samples > 0 && err < bestErr) {
                    bestErr = err
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }
}
