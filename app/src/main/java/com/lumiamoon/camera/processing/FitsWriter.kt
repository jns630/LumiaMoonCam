package com.lumiamoon.camera.processing

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Standards-compliant FITS (Flexible Image Transport System) writer.
 * Outputs a 3-plane linear RGB 16-bit unsigned integer cube (NAXIS=3, BITPIX=16, BZERO=32768)
 * readable by Siril, DeepSkyStacker, ASTAP, PixInsight, and Python astropy.io.fits.
 */
object FitsWriter {

    private const val BLOCK_SIZE = 2880
    private const val CARD_SIZE = 80

    fun writeLinearRgbFits(
        out: OutputStream,
        width: Int,
        height: Int,
        linearRgb: FloatArray, // length = width * height * 3, values >= 0.0
        exposureSecPerFrame: Double,
        frameCount: Int,
        iso: Int,
        dreamFactor: Float
    ) {
        val totalExp = exposureSecPerFrame * frameCount
        val cards = listOf(
            cardBool("SIMPLE", true, "Standard FITS format"),
            cardInt("BITPIX", 16, "16-bit signed integer with BZERO"),
            cardInt("NAXIS", 3, "3D RGB image cube"),
            cardInt("NAXIS1", width, "Width in pixels"),
            cardInt("NAXIS2", height, "Height in pixels"),
            cardInt("NAXIS3", 3, "Color planes (R, G, B)"),
            cardFloat("BSCALE", 1.0, "Linear scaling factor"),
            cardFloat("BZERO", 32768.0, "Offset for unsigned 16-bit data"),
            cardFloat("EXPTIME", totalExp, "Total stacked exposure (s)"),
            cardFloat("EXPFRME", exposureSecPerFrame, "Single frame exposure (s)"),
            cardInt("NCOMBINE", frameCount, "Number of stacked handheld frames"),
            cardInt("ISOSPEED", iso, "Sensor ISO sensitivity"),
            cardFloat("DREAMIDX", dreamFactor.toDouble(), "Realism (0) to Dream (1)"),
            cardStr("CREATOR", "LumiaMoonCam", "Android Camera2 Stacker"),
            "END".padEnd(CARD_SIZE, ' ')
        )

        val headerBuilder = StringBuilder(BLOCK_SIZE)
        for (c in cards) headerBuilder.append(c)
        val remainder = headerBuilder.length % BLOCK_SIZE
        if (remainder != 0) {
            repeat(BLOCK_SIZE - remainder) { headerBuilder.append(' ') }
        }
        out.write(headerBuilder.toString().toByteArray(Charsets.US_ASCII))

        // Planar order: all R, then all G, then all B (FITS standard, big-endian, row 0 = bottom)
        val planeSize = width * height
        val buf = ByteBuffer.allocate(planeSize * 2).order(ByteOrder.BIG_ENDIAN)

        for (channel in 0 until 3) {
            buf.clear()
            for (y in height - 1 downTo 0) {
                val rowOffset = y * width
                for (x in 0 until width) {
                    val v = linearRgb[(rowOffset + x) * 3 + channel].coerceIn(0f, 1f)
                    val unsigned16 = (v * 65535.0).roundToInt().coerceIn(0, 65535)
                    val signed16 = (unsigned16 - 32768).toShort()
                    buf.putShort(signed16)
                }
            }
            out.write(buf.array())
        }

        // Pad data unit to a multiple of 2880 bytes
        val dataBytes = planeSize * 3 * 2
        val dataRem = dataBytes % BLOCK_SIZE
        if (dataRem != 0) {
            out.write(ByteArray(BLOCK_SIZE - dataRem))
        }
        out.flush()
    }

    private fun cardBool(key: String, value: Boolean, comment: String): String {
        val v = if (value) "T" else "F"
        return "${key.padEnd(8)}= ${v.padStart(20)} / $comment".take(CARD_SIZE).padEnd(CARD_SIZE, ' ')
    }

    private fun cardInt(key: String, value: Int, comment: String): String {
        return "${key.padEnd(8)}= ${value.toString().padStart(20)} / $comment".take(CARD_SIZE).padEnd(CARD_SIZE, ' ')
    }

    private fun cardFloat(key: String, value: Double, comment: String): String {
        val formatted = "%.6f".format(value)
        return "${key.padEnd(8)}= ${formatted.padStart(20)} / $comment".take(CARD_SIZE).padEnd(CARD_SIZE, ' ')
    }

    private fun cardStr(key: String, value: String, comment: String): String {
        val quoted = "'$value'".padEnd(20)
        return "${key.padEnd(8)}= $quoted / $comment".take(CARD_SIZE).padEnd(CARD_SIZE, ' ')
    }
}
