package app.beatbridge.devices.yeelight

import app.beatbridge.devices.DeviceKind
import app.beatbridge.devices.FoundDevice
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * Finds Yeelight bulbs and strips (needs "LAN Control" on in the Yeelight app for each light).
 * Props of a found device: id, model, port, support (space-separated), name.
 */
object YeelightDiscovery {
    const val LAN_CONTROL_HINT = "Turn on \"LAN Control\" for each light in the Yeelight app (light → settings → LAN Control)."

    fun scan(timeoutMs: Int): List<FoundDevice> {
        val found = LinkedHashMap<String, FoundDevice>()
        runCatching {
            DatagramSocket(InetSocketAddress(0)).use { s ->
                s.soTimeout = 200
                val group = InetAddress.getByName(YeelightProtocol.SSDP_HOST)
                repeat(2) { runCatching { s.send(DatagramPacket(YeelightProtocol.SEARCH, YeelightProtocol.SEARCH.size, group, YeelightProtocol.SSDP_PORT)) } }
                val buf = ByteArray(2048)
                val end = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < end) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (e: SocketTimeoutException) { continue }
                    val b = YeelightProtocol.parseSearchReply(String(p.data, 0, p.length), p.address.hostAddress) ?: continue
                    found.putIfAbsent(b.id.ifBlank { b.host }, toFound(b))
                }
            }
        }
        return found.values.toList()
    }

    fun toFound(b: YeelightProtocol.Bulb): FoundDevice {
        val pretty = when (b.model) {
            "color", "color1", "color2", "color4", "color6" -> "Yeelight bulb"
            "stripe", "strip1", "strip4" -> "Yeelight lightstrip"
            "bslamp", "bslamp1", "bslamp2", "bslamp3" -> "Yeelight bedside lamp"
            "ceiling", "ceiling4", "ceiling10", "ceiling20" -> "Yeelight ceiling light"
            "mono", "mono1" -> "Yeelight white bulb"
            else -> "Yeelight ${b.model}".trim()
        }
        val props = mapOf("id" to b.id, "model" to b.model, "port" to b.port.toString(), "support" to b.support.joinToString(" "), "name" to b.name)
        return FoundDevice(DeviceKind.YEELIGHT, b.name.ifBlank { pretty }, b.host, 1, props)
    }
}
