package app.beatbridge.devices.yeelight

import app.beatbridge.MiniJson

/**
 * Yeelight Inter-Operation spec (Yeelight WiFi Light Inter-Operation Specification, 2016, and
 * the open-source yeelight / python-yeelight clients):
 * - Discovery: SSDP-like M-SEARCH to 239.255.255.250:1982 with ST: wifi_bulb; answers carry
 *   Location: yeelight://ip:55443, id, model, fw_ver, support (space-separated methods), power,
 *   bright, rgb, name. Only bulbs with "LAN Control" switched on in the Yeelight app answer.
 * - Control: TCP 55443, one JSON object per line ("\r\n"): {"id":1,"method":"set_rgb","params":[…]}.
 *   A bulb takes about 60 commands a minute in normal mode.
 * - Music mode: set_music [1, host, port] makes the bulb connect to our TCP server; commands sent
 *   there have no rate limit and get no replies. set_music [0] ends it.
 */
object YeelightProtocol {
    const val PORT = 55443
    const val SSDP_HOST = "239.255.255.250"
    const val SSDP_PORT = 1982
    val SEARCH: ByteArray = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1982\r\nMAN: \"ssdp:discover\"\r\nST: wifi_bulb\r\n".toByteArray()

    class Bulb(val host: String, val port: Int, val id: String, val model: String, val support: Set<String>, val name: String, val power: Boolean)

    fun parseSearchReply(text: String, from: String? = null): Bulb? {
        val h = HashMap<String, String>()
        for (line in text.split("\r\n", "\n")) {
            val i = line.indexOf(':')
            if (i > 0) h[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val loc = h["location"] ?: return null
        val m = Regex("""yeelight://([^:/]+):(\d+)""").find(loc) ?: return null
        return Bulb(
            host = m.groupValues[1].ifBlank { from ?: return null },
            port = m.groupValues[2].toIntOrNull() ?: PORT,
            id = h["id"].orEmpty(),
            model = h["model"].orEmpty(),
            support = h["support"].orEmpty().split(' ').filter { it.isNotBlank() }.toSet(),
            name = h["name"].orEmpty(),
            power = h["power"] == "on",
        )
    }

    fun command(id: Int, method: String, vararg params: Any): String =
        MiniJson.stringify(mapOf("id" to id, "method" to method, "params" to params.toList())) + "\r\n"

    /** 0xRRGGBB; Yeelight refuses 0, so black is sent as 1 (and the brightness goes to its minimum). */
    fun rgbInt(r: Int, g: Int, b: Int): Int = ((r shl 16) or (g shl 8) or b).coerceAtLeast(1)

    /**
     * Splits a colour into what a bulb takes: full-value hue/saturation for set_rgb and a 1..100
     * brightness. Returns rgb in the high bits, brightness in the low byte.
     */
    fun split(r: Int, g: Int, b: Int): Pair<Int, Int> {
        val mx = maxOf(r, g, b)
        if (mx <= 0) return 1 to 1
        val s = 255f / mx
        val rgb = rgbInt((r * s + 0.5f).toInt().coerceIn(0, 255), (g * s + 0.5f).toInt().coerceIn(0, 255), (b * s + 0.5f).toInt().coerceIn(0, 255))
        // Bulbs are roughly linear in brightness percent; the canvas is gamma-encoded.
        val lin = Math.pow(mx / 255.0, 2.2)
        val bright = (lin * 100 + 0.5).toInt().coerceIn(1, 100)
        return rgb to bright
    }
}
