package app.beatbridge.devices

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.max
import kotlin.math.min

/**
 * Byte layouts for Art-Net, sACN, Govee and LIFX (WLED's are in [app.beatbridge.WledProtocol]).
 * Pure functions so they can be unit-tested against known bytes.
 */
object Protocols {

    // ---- Art-Net 4 (Artistic Licence, "Art-Net 4 Specification": ArtDmx, ArtPoll) ----------

    const val ARTNET_PORT = 6454
    private val ARTNET_ID = "Art-Net\u0000".toByteArray(Charsets.US_ASCII)

    /** ArtDmx: 18-byte header + up to 512 channels. [universe] is the 15-bit port-address. */
    fun artDmx(universe: Int, sequence: Int, data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
        val count = min(512, length)
        val n = if (count % 2 == 1) count + 1 else count.coerceAtLeast(2)   // the spec wants an even length ≥ 2
        val p = ByteArray(18 + n)
        System.arraycopy(ARTNET_ID, 0, p, 0, 8)
        p[8] = 0x00; p[9] = 0x50                 // OpDmx 0x5000, little-endian
        p[10] = 0; p[11] = 14                    // protocol version 14, big-endian
        p[12] = sequence.toByte()
        p[13] = 0                                // physical port
        p[14] = (universe and 0xFF).toByte()     // SubUni
        p[15] = ((universe shr 8) and 0x7F).toByte()   // Net
        p[16] = (n shr 8).toByte(); p[17] = n.toByte()
        System.arraycopy(data, offset, p, 18, count)
        return p
    }

    /** ArtPoll (opcode 0x2000): every Art-Net node answers with an ArtPollReply. */
    fun artPoll(): ByteArray = ByteArray(14).also {
        System.arraycopy(ARTNET_ID, 0, it, 0, 8)
        it[8] = 0x00; it[9] = 0x20; it[10] = 0; it[11] = 14
    }

    /** Name and IP from an ArtPollReply (opcode 0x2100), or null if [p] isn't one. */
    fun parseArtPollReply(p: ByteArray, len: Int = p.size): Pair<String, String>? {
        if (len < 108) return null
        for (i in 0 until 8) if (p[i] != ARTNET_ID[i]) return null
        if (p[8] != 0x00.toByte() || p[9] != 0x21.toByte()) return null
        val ip = (10..13).joinToString(".") { (p[it].toInt() and 0xFF).toString() }
        fun str(off: Int, n: Int) = String(p, off, n, Charsets.US_ASCII).substringBefore('\u0000').trim()
        val name = str(44, 64).ifBlank { str(26, 18) }.ifBlank { "Art-Net node" }
        return name to ip
    }

    // ---- sACN / ANSI E1.31-2018 ---------------------------------------------------------------

    const val SACN_PORT = 5568

    /** E1.31 multicast group for a universe: 239.255.hi.lo (E1.31 §9.3.1). */
    fun sacnMulticast(universe: Int) = "239.255.${(universe shr 8) and 0xFF}.${universe and 0xFF}"

    /** A complete E1.31 data packet: root, framing and DMP layers + up to 512 channels. */
    fun e131(
        universe: Int, sequence: Int, cid: ByteArray, source: String, data: ByteArray,
        offset: Int = 0, length: Int = data.size - offset, priority: Int = 100,
    ): ByteArray {
        val n = min(512, length)
        val total = 126 + n
        val p = ByteArray(total)
        val b = ByteBuffer.wrap(p).order(ByteOrder.BIG_ENDIAN)
        b.putShort(0, 0x0010)                                     // preamble size
        b.putShort(2, 0x0000)                                     // postamble size
        "ASC-E1.17".toByteArray(Charsets.US_ASCII).copyInto(p, 4) // ACN packet identifier (12 bytes, zero-padded)
        b.putShort(16, (0x7000 or (total - 16)).toShort())        // root flags + length
        b.putInt(18, 0x00000004)                                  // VECTOR_ROOT_E131_DATA
        cid.copyInto(p, 22, 0, 16)
        b.putShort(38, (0x7000 or (total - 38)).toShort())        // framing flags + length
        b.putInt(40, 0x00000002)                                  // VECTOR_E131_DATA_PACKET
        val name = source.toByteArray(Charsets.UTF_8)
        name.copyInto(p, 44, 0, min(63, name.size))               // source name: 64 bytes, NUL-terminated
        p[108] = priority.coerceIn(0, 200).toByte()
        b.putShort(109, 0)                                        // synchronization address
        p[111] = sequence.toByte()
        p[112] = 0                                                // options
        b.putShort(113, universe.toShort())
        b.putShort(115, (0x7000 or (total - 115)).toShort())      // DMP flags + length
        p[117] = 0x02                                             // VECTOR_DMP_SET_PROPERTY
        p[118] = 0xA1.toByte()                                    // address & data type
        b.putShort(119, 0)                                        // first property address
        b.putShort(121, 1)                                        // address increment
        b.putShort(123, (n + 1).toShort())                        // property value count: START code + data
        p[125] = 0                                                // DMX START code
        System.arraycopy(data, offset, p, 126, n)
        return p
    }

    // ---- Govee LAN API ------------------------------------------------------------------------
    // Ports and JSON commands: Govee's "WLAN guide" (app-h5.govee.com/user-manual/wlan-guide).
    // The "razer" (DreamView) frame was reverse engineered by LedFx:
    // github.com/LedFx/LedFx/blob/v2.0.105/ledfx/devices/govee.py (create_dream_view_packet).

    const val GOVEE_SCAN_PORT = 4001
    const val GOVEE_REPLY_PORT = 4002
    const val GOVEE_CONTROL_PORT = 4003
    const val GOVEE_MULTICAST = "239.255.255.250"
    const val GOVEE_STREAM_ON = "uwABsQEK"    // BB 00 01 B1 01 0A
    const val GOVEE_STREAM_OFF = "uwABsQAL"   // BB 00 01 B1 00 0B

    fun goveeScan(): ByteArray = """{"msg":{"cmd":"scan","data":{"account_topic":"reserve"}}}""".toByteArray()
    fun goveeRazer(pt: String): ByteArray = """{"msg":{"cmd":"razer","data":{"pt":"$pt"}}}""".toByteArray()
    fun goveeBrightness(percent: Int): ByteArray =
        """{"msg":{"cmd":"brightness","data":{"value":${percent.coerceIn(1, 100)}}}}""".toByteArray()
    fun goveeTurn(on: Boolean): ByteArray = """{"msg":{"cmd":"turn","data":{"value":${if (on) 1 else 0}}}}""".toByteArray()
    fun goveeStatus(): ByteArray = """{"msg":{"cmd":"devStatus","data":{}}}""".toByteArray()
    fun goveeColor(r: Int, g: Int, b: Int): ByteArray =
        """{"msg":{"cmd":"colorwc","data":{"color":{"r":$r,"g":$g,"b":$b},"colorTemInKelvin":0}}}""".toByteArray()

    /** DreamView frame: BB 00 FA B0 00 n, then n × RGB, then the XOR of every byte before it. */
    fun goveeDreamView(rgb: ByteArray, segments: Int): ByteArray {
        val n = segments.coerceIn(1, 255)
        val p = ByteArray(6 + n * 3 + 1)
        p[0] = 0xBB.toByte(); p[1] = 0x00; p[2] = 0xFA.toByte(); p[3] = 0xB0.toByte(); p[4] = 0x00; p[5] = n.toByte()
        System.arraycopy(rgb, 0, p, 6, min(rgb.size, n * 3))
        var x = 0
        for (i in 0 until p.size - 1) x = x xor (p[i].toInt() and 0xFF)
        p[p.size - 1] = x.toByte()
        return p
    }

    fun goveeFrame(rgb: ByteArray, segments: Int): ByteArray =
        goveeRazer(Base64.getEncoder().encodeToString(goveeDreamView(rgb, segments)))

    // ---- LIFX LAN protocol (lan.developer.lifx.com/docs/header-description, /docs/changing-a-device) --

    const val LIFX_PORT = 56700
    const val LIFX_GET_SERVICE = 2
    const val LIFX_STATE_SERVICE = 3
    const val LIFX_GET_LABEL = 23
    const val LIFX_STATE_LABEL = 25
    const val LIFX_SET_COLOR = 102
    const val LIFX_SET_LIGHT_POWER = 117
    const val LIFX_SET_EXTENDED_ZONES = 510
    const val LIFX_GET_EXTENDED_ZONES = 511
    const val LIFX_STATE_EXTENDED_ZONES = 512
    const val LIFX_MAX_ZONES_PER_MESSAGE = 82

    /** 36-byte header + [payload]. [target] = 6-byte MAC, or null for every device (tagged). */
    fun lifx(type: Int, source: Int, target: ByteArray?, sequence: Int, payload: ByteArray = ByteArray(0), resRequired: Boolean = false): ByteArray {
        val p = ByteArray(36 + payload.size)
        val b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(0, p.size.toShort())
        val tagged = target == null
        b.putShort(2, (1024 or (1 shl 12) or (if (tagged) 1 shl 13 else 0)).toShort())   // protocol 1024, addressable, tagged
        b.putInt(4, source)
        target?.copyInto(p, 8, 0, min(6, target.size))
        p[22] = if (resRequired) 1 else 0
        p[23] = sequence.toByte()
        b.putShort(32, type.toShort())
        payload.copyInto(p, 36)
        return p
    }

    /** Message type and target MAC of a LIFX packet, or null. */
    fun lifxHeader(p: ByteArray, len: Int): Pair<Int, ByteArray>? {
        if (len < 36) return null
        val b = ByteBuffer.wrap(p, 0, len).order(ByteOrder.LITTLE_ENDIAN)
        if ((b.getShort(2).toInt() and 0x0FFF) != 1024) return null
        return (b.getShort(32).toInt() and 0xFFFF) to p.copyOfRange(8, 14)
    }

    /** 8-bit RGB → LIFX HSBK: hue, saturation, brightness 0..65535 and kelvin. */
    fun hsbk(r: Int, g: Int, b: Int, kelvin: Int = 3500): IntArray {
        val rf = r / 255f; val gf = g / 255f; val bf = b / 255f
        val mx = max(rf, max(gf, bf)); val mn = min(rf, min(gf, bf)); val d = mx - mn
        var h = when {
            d == 0f -> 0f
            mx == rf -> ((gf - bf) / d) % 6f
            mx == gf -> (bf - rf) / d + 2f
            else -> (rf - gf) / d + 4f
        } / 6f
        if (h < 0f) h += 1f
        val s = if (mx == 0f) 0f else d / mx
        return intArrayOf((h * 65535f).toInt(), (s * 65535f).toInt(), (mx * 65535f).toInt(), kelvin)
    }

    fun lifxSetColor(r: Int, g: Int, b: Int, durationMs: Int): ByteArray {
        val p = ByteArray(13)
        val bb = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        val c = hsbk(r, g, b)
        for (i in 0 until 4) bb.putShort(1 + i * 2, c[i].toShort())
        bb.putInt(9, durationMs)
        return p
    }

    fun lifxSetPower(on: Boolean): ByteArray = ByteArray(6).also {
        ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(0, if (on) -1 else 0).putInt(2, 0)
    }

    /** SetExtendedColorZones: [count] (≤ 82) zones from [rgb] starting at zone [index], applied at once. */
    fun lifxExtendedZones(rgb: ByteArray, index: Int, count: Int, durationMs: Int): ByteArray {
        val n = min(LIFX_MAX_ZONES_PER_MESSAGE, count)
        val p = ByteArray(8 + LIFX_MAX_ZONES_PER_MESSAGE * 8)
        val b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0, durationMs)
        p[4] = 1                                   // APPLY
        b.putShort(5, index.toShort())
        p[7] = n.toByte()
        for (z in 0 until n) {
            val i = (index + z) * 3
            val c = hsbk(rgb[i].toInt() and 0xFF, rgb[i + 1].toInt() and 0xFF, rgb[i + 2].toInt() and 0xFF)
            for (k in 0 until 4) b.putShort(8 + z * 8 + k * 2, c[k].toShort())
        }
        return p
    }
}
