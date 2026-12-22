package app.beatbridge.devices.hue

import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * HueStream v2 messages, the Entertainment API's UDP (DTLS) format.
 *
 * Layout, checked against Hyperion's LedDevicePhilipsHue.cpp (HEADER_V2 and
 * writeStreamData) and Philips' Entertainment API guide:
 *
 *     "HueStream"            9 bytes ASCII
 *     0x02 0x00              version 2.0
 *     seq                    1 byte (the bridge ignores it)
 *     0x00 0x00              reserved
 *     0x00                   colour space: 0x00 = RGB, 0x01 = XY + brightness
 *     0x00                   reserved
 *     entertainment id       36 ASCII chars (the entertainment_configuration UUID)
 *     per channel (max 20):  channel id (1 byte), R, G, B as big-endian uint16
 */
object HueStream {
    const val HEADER_SIZE = 16
    const val ID_SIZE = 36
    const val CHANNEL_SIZE = 7
    const val MAX_CHANNELS = 20
    private val PROTOCOL = "HueStream".toByteArray(Charsets.US_ASCII)

    fun size(channels: Int) = HEADER_SIZE + ID_SIZE + CHANNEL_SIZE * minOf(channels, MAX_CHANNELS)

    /**
     * Writes one message into [out] and returns its length. [rgb16] holds R, G, B (0..65535)
     * for each entry of [channelIds]. Allocation-free.
     */
    fun write(out: ByteArray, seq: Int, areaId: String, channelIds: IntArray, rgb16: IntArray): Int {
        require(areaId.length == ID_SIZE) { "Entertainment id must be $ID_SIZE characters" }
        val n = minOf(channelIds.size, MAX_CHANNELS)
        var p = 0
        for (b in PROTOCOL) out[p++] = b
        out[p++] = 0x02; out[p++] = 0x00
        out[p++] = seq.toByte()
        out[p++] = 0; out[p++] = 0
        out[p++] = 0x00            // RGB
        out[p++] = 0
        for (i in 0 until ID_SIZE) out[p++] = areaId[i].code.toByte()
        for (c in 0 until n) {
            out[p++] = channelIds[c].toByte()
            for (k in 0 until 3) {
                val v = rgb16[c * 3 + k].coerceIn(0, 65535)
                out[p++] = (v ushr 8).toByte()
                out[p++] = v.toByte()
            }
        }
        return p
    }

    fun build(seq: Int, areaId: String, channelIds: IntArray, rgb16: IntArray): ByteArray {
        val out = ByteArray(size(channelIds.size))
        write(out, seq, areaId, channelIds, rgb16)
        return out
    }
}

/**
 * Turns a strip-shaped canvas into one colour per Hue channel: channel i gets the average of
 * its share of the pixels (left to right), averaged in linear light so a few bright pixels
 * aren't washed out by dark ones the way a plain sRGB mean would. 16-bit output.
 */
class HueChannelMixer {
    private val toLinear = FloatArray(256) { srgbToLinear(it / 255f) }

    /** Fills [rgb16] (3 per channel) from [rgb] holding [pixels] pixels. */
    fun mix(rgb: ByteArray, pixels: Int, channels: Int, rgb16: IntArray) {
        if (channels <= 0) return
        if (pixels <= 0) { java.util.Arrays.fill(rgb16, 0, channels * 3, 0); return }
        for (c in 0 until channels) {
            val start = (c.toLong() * pixels / channels).toInt()
            val end = max(start + 1, ((c + 1).toLong() * pixels / channels).toInt()).coerceAtMost(pixels)
            val s = if (start >= pixels) pixels - 1 else start
            val e = if (start >= pixels) pixels else end
            var r = 0f; var g = 0f; var b = 0f
            for (i in s until e) {
                r += toLinear[rgb[i * 3].toInt() and 0xFF]
                g += toLinear[rgb[i * 3 + 1].toInt() and 0xFF]
                b += toLinear[rgb[i * 3 + 2].toInt() and 0xFF]
            }
            val n = (e - s).toFloat()
            rgb16[c * 3] = to16(r / n)
            rgb16[c * 3 + 1] = to16(g / n)
            rgb16[c * 3 + 2] = to16(b / n)
        }
    }

    private fun to16(linear: Float): Int = (linearToSrgb(linear) * 65535f).roundToInt().coerceIn(0, 65535)

    companion object {
        fun srgbToLinear(c: Float): Float = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
        fun linearToSrgb(l: Float): Float = if (l <= 0.0031308f) l * 12.92f else 1.055f * l.coerceAtLeast(0f).pow(1f / 2.4f) - 0.055f
    }
}
