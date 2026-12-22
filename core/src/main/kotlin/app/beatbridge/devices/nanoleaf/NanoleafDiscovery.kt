package app.beatbridge.devices.nanoleaf

import app.beatbridge.devices.DeviceKind
import app.beatbridge.devices.FoundDevice
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * Finding Nanoleafs: mDNS service [MDNS_TYPE] (the platform's mDNS browser calls [fromMdns]),
 * or SSDP with [scan]. Nanoleaf answers M-SEARCH for "nanoleaf_aurora:light" (Light Panels) and
 * "nanoleaf:nlXX" (Canvas nl29, Shapes nl42, Elements nl52, Lines nl59…) with
 * Location: http://ip:16021, per the Nanoleaf OpenAPI docs (section 3.1, "Discovery").
 * A found device has no token yet: pair it with [NanoleafPairing].
 */
object NanoleafDiscovery {
    const val MDNS_TYPE = "_nanoleafapi._tcp"
    private val SEARCH_TARGETS = listOf("nanoleaf_aurora:light", "nanoleaf:nl29", "nanoleaf:nl42", "nanoleaf:nl52", "nanoleaf:nl59", "ssdp:all")

    /** mDNS TXT has "id" (device id), "md" (model), "srcvers" (firmware). */
    fun fromMdns(name: String, host: String, port: Int, txt: Map<String, String>): FoundDevice {
        val props = buildMap {
            put("port", (if (port > 0) port else NanoleafProtocol.API_PORT).toString())
            txt["id"]?.let { put("id", it) }
            txt["md"]?.let { put("model", it); put("proto", NanoleafProtocol.protoForModel(it)) }
        }
        return FoundDevice(DeviceKind.NANOLEAF, cleanName(name), host, 1, props)
    }

    fun scan(timeoutMs: Int): List<FoundDevice> {
        val found = LinkedHashMap<String, FoundDevice>()
        runCatching {
            DatagramSocket(InetSocketAddress(0)).use { s ->
                s.soTimeout = 200
                val group = InetAddress.getByName("239.255.255.250")
                for (st in SEARCH_TARGETS) {
                    val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n".toByteArray()
                    runCatching { s.send(DatagramPacket(msg, msg.size, group, 1900)) }
                }
                val buf = ByteArray(2048)
                val end = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < end) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (e: SocketTimeoutException) { continue }
                    val d = parseSsdp(String(p.data, 0, p.length), p.address.hostAddress) ?: continue
                    found.putIfAbsent(d.props["id"] ?: d.host, d)
                }
            }
        }
        return found.values.toList()
    }

    /** One SSDP answer → device, or null if it isn't a Nanoleaf. */
    fun parseSsdp(text: String, from: String): FoundDevice? {
        val h = HashMap<String, String>()
        for (line in text.split("\r\n", "\n")) {
            val i = line.indexOf(':')
            if (i > 0) h[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val st = (h["st"] ?: h["nt"] ?: "")
        if (!st.contains("nanoleaf", ignoreCase = true) && !(h["server"] ?: "").contains("nanoleaf", ignoreCase = true)) return null
        val loc = h["location"] ?: ""
        val m = Regex("""https?://\[?([^\]/]+?)]?:(\d+)""").find(loc)
        val host = m?.groupValues?.get(1) ?: from
        val port = m?.groupValues?.get(2)?.toIntOrNull() ?: NanoleafProtocol.API_PORT
        val model = Regex("""nl\d+""", RegexOption.IGNORE_CASE).find(st)?.value?.uppercase()
            ?: if (st.contains("aurora", true)) NanoleafProtocol.LIGHT_PANELS_MODEL else null
        val props = buildMap {
            put("port", port.toString())
            (h["nl-deviceid"] ?: h["usn"])?.let { put("id", it) }
            if (model != null) { put("model", model); put("proto", NanoleafProtocol.protoForModel(model)) }
        }
        val name = h["nl-devicename"] ?: when (model) {
            "NL22" -> "Nanoleaf Light Panels"; "NL29" -> "Nanoleaf Canvas"; "NL42" -> "Nanoleaf Shapes"
            "NL52" -> "Nanoleaf Elements"; "NL59" -> "Nanoleaf Lines"; else -> "Nanoleaf"
        }
        return FoundDevice(DeviceKind.NANOLEAF, name, host, 1, props)
    }

    private fun cleanName(n: String) = n.removeSuffix(".").removeSuffix(".local").ifBlank { "Nanoleaf" }
}
