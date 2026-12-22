package app.beatbridge.devices.openrgb

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The OpenRGB SDK protocol: OpenRGB's binary "RGBController over TCP" on port 6742, through
 * which BeatBridge drives PC RGB (keyboards, mice, RAM, fans, motherboards, GPUs) that the
 * OpenRGB app has detected.
 *
 * Source: OpenRGB Documentation/OpenRGBSDK.md and NetworkProtocol.h
 * (gitlab.com/CalcProgrammer1/OpenRGB). Every packet is a 16-byte header — "ORGB", then
 * pkt_dev_id, pkt_id and pkt_size as little-endian unsigned 32-bit — followed by pkt_size
 * bytes of data. Colours are RGBColor: R, G, B and a padding byte.
 *
 * We speak protocol versions 0–5. Version 6 (OpenRGB 1.0) switches controllers from list
 * indexes to unique ids and adds ACKs; a v6 server talks to a v5 client in v5, so capping at 5
 * keeps the simple indexed scheme and still works with every server.
 */
object OpenRgbProtocol {
    const val PORT = 6742
    const val MAX_VERSION = 5
    const val HEADER_SIZE = 16

    const val REQUEST_CONTROLLER_COUNT = 0
    const val REQUEST_CONTROLLER_DATA = 1
    const val REQUEST_PROTOCOL_VERSION = 40
    const val SET_CLIENT_NAME = 50
    const val DEVICE_LIST_UPDATED = 100
    const val UPDATE_LEDS = 1050
    const val UPDATE_ZONE_LEDS = 1051
    const val SET_CUSTOM_MODE = 1100

    private val MAGIC = byteArrayOf('O'.code.toByte(), 'R'.code.toByte(), 'G'.code.toByte(), 'B'.code.toByte())

    fun header(devId: Int, pktId: Int, size: Int): ByteArray =
        ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .put(MAGIC).putInt(devId).putInt(pktId).putInt(size).array()

    fun packet(devId: Int, pktId: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        header(devId, pktId, payload.size) + payload

    fun u32(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    /** SET_CLIENT_NAME: the name as a NUL-terminated string. */
    fun clientName(name: String): ByteArray = packet(0, SET_CLIENT_NAME, name.toByteArray(Charsets.US_ASCII) + 0)

    fun protocolVersionRequest(version: Int = MAX_VERSION): ByteArray = packet(0, REQUEST_PROTOCOL_VERSION, u32(version))

    /** REQUEST_CONTROLLER_DATA: protocol 0 sends no data, 1+ the negotiated version. */
    fun controllerDataRequest(index: Int, version: Int): ByteArray =
        packet(index, REQUEST_CONTROLLER_DATA, if (version >= 1) u32(version) else ByteArray(0))

    /** Bytes of an UPDATE_LEDS packet for [count] colours, header included. */
    fun updateLedsSize(count: Int) = HEADER_SIZE + 4 + 2 + 4 * count

    /**
     * Writes an UPDATE_LEDS packet into [out] (at least [updateLedsSize] bytes) for controller
     * [devId]: data_size (which counts itself), num_colors, then [count] RGBColors taken from
     * [rgb] (3 bytes per colour). Returns the packet length. Allocation-free.
     */
    fun writeUpdateLeds(out: ByteArray, devId: Int, rgb: ByteArray, count: Int): Int {
        val dataSize = 4 + 2 + 4 * count
        var p = 0
        for (b in MAGIC) out[p++] = b
        p = putU32(out, p, devId); p = putU32(out, p, UPDATE_LEDS); p = putU32(out, p, dataSize)
        p = putU32(out, p, dataSize)
        out[p++] = (count and 0xFF).toByte(); out[p++] = ((count shr 8) and 0xFF).toByte()
        for (i in 0 until count) {
            out[p++] = rgb[i * 3]; out[p++] = rgb[i * 3 + 1]; out[p++] = rgb[i * 3 + 2]; out[p++] = 0
        }
        return p
    }

    fun updateLeds(devId: Int, rgb: ByteArray, count: Int): ByteArray {
        val out = ByteArray(updateLedsSize(count))
        writeUpdateLeds(out, devId, rgb, count)
        return out
    }

    private fun putU32(out: ByteArray, p: Int, v: Int): Int {
        out[p] = v.toByte(); out[p + 1] = (v shr 8).toByte(); out[p + 2] = (v shr 16).toByte(); out[p + 3] = (v shr 24).toByte()
        return p + 4
    }

    class Zone(val name: String, val type: Int, val leds: Int)

    /** What the server tells us about one RGBController. */
    class Controller(
        val type: Int,
        val name: String,
        val vendor: String,
        val description: String,
        val serial: String,
        val location: String,
        val modes: List<String>,
        val activeMode: Int,
        val zones: List<Zone>,
        val leds: Int,
    ) {
        val typeName: String get() = typeName(type)
        val hasDirect: Boolean get() = modes.any { it.equals("Direct", ignoreCase = true) }
    }

    /** RGBController device_type values (RGBController.h). */
    fun typeName(type: Int): String = when (type) {
        0 -> "Motherboard"; 1 -> "RAM"; 2 -> "Graphics card"; 3 -> "Cooler"; 4 -> "LED strip"
        5 -> "Keyboard"; 6 -> "Mouse"; 7 -> "Mouse mat"; 8 -> "Headset"; 9 -> "Headset stand"
        10 -> "Gamepad"; 11 -> "Light"; 12 -> "Speaker"; 13 -> "Virtual"; 14 -> "Storage"
        15 -> "Case"; 16 -> "Microphone"; 17 -> "Accessory"; 18 -> "Keypad"
        else -> "RGB device"
    }

    /** Little-endian reader that reports running off the end instead of throwing. */
    private class Reader(val b: ByteArray, var p: Int = 0) {
        var bad = false
        fun need(n: Int): Boolean { if (n < 0 || p + n > b.size) bad = true; return !bad }
        fun u16(): Int { if (!need(2)) return 0; val v = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8); p += 2; return v }
        fun i32(): Int {
            if (!need(4)) return 0
            val v = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8) or
                ((b[p + 2].toInt() and 0xFF) shl 16) or ((b[p + 3].toInt() and 0xFF) shl 24)
            p += 4; return v
        }
        fun skip(n: Int) { if (need(n)) p += n }
        /** u16 length (NUL included), then the bytes. */
        fun str(): String {
            val n = u16()
            if (!need(n)) return ""
            var end = p + n
            while (end > p && b[end - 1] == 0.toByte()) end--
            val s = String(b, p, end - p, Charsets.UTF_8)
            p += n
            return s
        }
    }

    /**
     * Parses a REQUEST_CONTROLLER_DATA response (its data, starting with data_size) sent at
     * protocol [version]. Returns null when the block is truncated or malformed.
     */
    fun parseController(data: ByteArray, version: Int): Controller? {
        val r = Reader(data)
        r.i32()                                  // data_size
        val type = r.i32()
        val name = r.str()
        val vendor = if (version >= 1) r.str() else ""
        val description = r.str()
        r.str()                                  // version string
        val serial = r.str()
        val location = r.str()
        val numModes = r.u16()
        val activeMode = r.i32()
        val modes = ArrayList<String>(numModes)
        for (m in 0 until numModes) {
            if (r.bad) return null
            modes += r.str()
            if (version < 6) r.skip(4)           // mode_value
            r.skip(4 * 3)                        // flags, speed_min, speed_max
            if (version >= 3) r.skip(4 * 2)      // brightness_min, brightness_max
            r.skip(4 * 3)                        // colors_min, colors_max, speed
            if (version >= 3) r.skip(4)          // brightness
            r.skip(4 * 2)                        // direction, color_mode
            r.skip(4 * r.u16())                  // mode colours
        }
        val numZones = r.u16()
        val zones = ArrayList<Zone>(numZones)
        for (z in 0 until numZones) {
            if (r.bad) return null
            val zn = r.str()
            val zt = r.i32()
            r.skip(4 * 2)                        // leds_min, leds_max
            val count = r.i32()
            // Matrix map: its byte length (0 = none), then height, width and height × width ids.
            // Skip by height and width, which stays right even if the length field overflowed.
            if (r.u16() > 0) {
                val h = r.i32(); val w = r.i32()
                if (h !in 0..4096 || w !in 0..4096) return null
                r.skip(4 * h * w)
            }
            if (version >= 4) {
                val segs = r.u16()
                for (s in 0 until segs) { if (r.bad) return null; r.str(); r.skip(4 * 3) }
            }
            if (version >= 5) r.skip(4)          // zone flags
            zones += Zone(zn, zt, count.coerceAtLeast(0))
        }
        val numLeds = r.u16()
        for (l in 0 until numLeds) {
            if (r.bad) return null
            r.str()
            if (version < 6) r.skip(4)           // led_value
        }
        r.skip(4 * r.u16())                      // current colours
        if (r.bad) return null
        return Controller(type, name, vendor, description, serial, location, modes, activeMode, zones, numLeds)
    }
}

/**
 * Resamples [srcPixels] RGB pixels into [dstPixels]: a box average when shrinking (a keyboard
 * or a single bulb sees the whole stretch of canvas it covers), linear when growing.
 */
fun resampleRgb(src: ByteArray, srcPixels: Int, dst: ByteArray, dstPixels: Int) {
    if (dstPixels <= 0) return
    if (srcPixels <= 0) { java.util.Arrays.fill(dst, 0, dstPixels * 3, 0); return }
    if (srcPixels == dstPixels) { System.arraycopy(src, 0, dst, 0, dstPixels * 3); return }
    if (srcPixels > dstPixels) {
        for (i in 0 until dstPixels) {
            val a = (i.toLong() * srcPixels / dstPixels).toInt()
            val b = maxOf(a + 1, ((i + 1).toLong() * srcPixels / dstPixels).toInt())
            var r = 0; var g = 0; var bl = 0
            for (j in a until b) { r += src[j * 3].toInt() and 0xFF; g += src[j * 3 + 1].toInt() and 0xFF; bl += src[j * 3 + 2].toInt() and 0xFF }
            val n = b - a
            dst[i * 3] = (r / n).toByte(); dst[i * 3 + 1] = (g / n).toByte(); dst[i * 3 + 2] = (bl / n).toByte()
        }
    } else {
        val scale = if (dstPixels > 1) (srcPixels - 1).toFloat() / (dstPixels - 1) else 0f
        for (i in 0 until dstPixels) {
            val x = i * scale
            val j = x.toInt().coerceAtMost(srcPixels - 1)
            val k = (j + 1).coerceAtMost(srcPixels - 1)
            val t = x - j
            for (c in 0..2) {
                val v0 = src[j * 3 + c].toInt() and 0xFF
                val v1 = src[k * 3 + c].toInt() and 0xFF
                dst[i * 3 + c] = (v0 + (v1 - v0) * t + 0.5f).toInt().toByte()
            }
        }
    }
}
