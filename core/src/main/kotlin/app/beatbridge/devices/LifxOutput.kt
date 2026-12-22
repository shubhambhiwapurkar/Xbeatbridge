package app.beatbridge.devices

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/**
 * LIFX over the LAN protocol (lan.developer.lifx.com). Bulbs get SetColor with the average of
 * their pixels; strips and beams (props["zones"] > 1) get SetExtendedColorZones, 82 zones per
 * message. LIFX asks for at most 20 messages a second per device, so the frame rate is
 * 20 / messages-per-frame. Each colour fades over one frame interval so the light looks smooth.
 *
 * Props: mac (12 hex digits, optional: without it the device is addressed by IP only), zones.
 */
class LifxOutput(private val host: String, props: Map<String, String>) : UdpOutput("lifx", 20) {
    private val zones = props["zones"]?.toIntOrNull()?.coerceIn(1, 1024) ?: 1
    private val mac = props["mac"]?.let { parseMac(it) }
    private val source = Random.nextInt(2, Int.MAX_VALUE)
    private var seq = 0
    private var lastSeen = 0L
    private var lastAsk = 0L
    private var opened = 0L
    private val buf = ByteArray(1024)

    init { maxFps = (20 / ((zones + 81) / 82)).coerceAtLeast(1) }

    override fun open() {
        openUdp(host)
        socket!!.soTimeout = 1
        udp(Protocols.lifx(Protocols.LIFX_SET_LIGHT_POWER, source, mac, seq++, Protocols.lifxSetPower(true)), Protocols.LIFX_PORT)
        opened = System.nanoTime()
    }

    override fun write(rgb: ByteArray, pixels: Int) {
        val fade = 1000 / maxFps
        if (zones <= 1 || pixels <= 1) {
            var r = 0; var g = 0; var b = 0
            for (i in 0 until pixels) { r += rgb[i * 3].toInt() and 0xFF; g += rgb[i * 3 + 1].toInt() and 0xFF; b += rgb[i * 3 + 2].toInt() and 0xFF }
            val n = pixels.coerceAtLeast(1)
            udp(Protocols.lifx(Protocols.LIFX_SET_COLOR, source, mac, seq++, Protocols.lifxSetColor(r / n, g / n, b / n, fade)), Protocols.LIFX_PORT)
        } else {
            var i = 0
            val count = minOf(pixels, zones)
            while (i < count) {
                val n = minOf(Protocols.LIFX_MAX_ZONES_PER_MESSAGE, count - i)
                udp(Protocols.lifx(Protocols.LIFX_SET_EXTENDED_ZONES, source, mac, seq++, Protocols.lifxExtendedZones(rgb, i, n, fade)), Protocols.LIFX_PORT)
                i += n
            }
        }
        seq = seq and 0xFF
    }

    override fun poll() {
        val s = socket ?: return
        while (true) {
            val p = DatagramPacket(buf, buf.size)
            try { s.receive(p) } catch (e: Exception) { break }
            if (Protocols.lifxHeader(buf, p.length) != null) lastSeen = System.nanoTime()
        }
        val now = System.nanoTime()
        if (now - lastAsk > 3_000_000_000L) {
            lastAsk = now
            udp(Protocols.lifx(Protocols.LIFX_GET_LABEL, source, mac, seq++ and 0xFF, resRequired = true), Protocols.LIFX_PORT)
        }
        if (now - opened > 4_000_000_000L) {
            val ok = now - lastSeen < 10_000_000_000L
            online = ok
            status = if (ok) "" else "Not answering. Check the light is on and on this Wi-Fi."
        }
    }

    companion object {
        fun parseMac(s: String): ByteArray? {
            val hex = s.filter { it.isLetterOrDigit() }
            if (hex.length != 12) return null
            return ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        fun macText(b: ByteArray) = b.take(6).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}

/** Finds LIFX lights: GetService broadcast, then each light's label and zone count. */
object LifxDiscovery {
    fun scan(timeoutMs: Int): List<FoundDevice> {
        val hosts = LinkedHashMap<String, ByteArray>()     // ip → mac
        val labels = HashMap<String, String>()
        val zones = HashMap<String, Int>()
        val source = Random.nextInt(2, Int.MAX_VALUE)
        runCatching {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 100
                val bcast = InetAddress.getByName("255.255.255.255")
                fun send(type: Int, to: InetAddress, mac: ByteArray?) {
                    val p = Protocols.lifx(type, source, mac, 0, resRequired = true)
                    s.send(DatagramPacket(p, p.size, to, Protocols.LIFX_PORT))
                }
                send(Protocols.LIFX_GET_SERVICE, bcast, null)
                val buf = ByteArray(1500)
                val end = System.currentTimeMillis() + timeoutMs
                var asked = false
                while (System.currentTimeMillis() < end) {
                    if (!asked && System.currentTimeMillis() > end - timeoutMs / 2) {
                        asked = true
                        for ((ip, mac) in hosts) {
                            val a = InetAddress.getByName(ip)
                            send(Protocols.LIFX_GET_LABEL, a, mac); send(Protocols.LIFX_GET_EXTENDED_ZONES, a, mac)
                        }
                    }
                    val pk = DatagramPacket(buf, buf.size)
                    try { s.receive(pk) } catch (e: java.net.SocketTimeoutException) { continue }
                    val (type, mac) = Protocols.lifxHeader(buf, pk.length) ?: continue
                    val ip = pk.address.hostAddress ?: continue
                    val b = ByteBuffer.wrap(buf, 0, pk.length).order(ByteOrder.LITTLE_ENDIAN)
                    when (type) {
                        Protocols.LIFX_STATE_SERVICE -> hosts.getOrPut(ip) { mac }
                        Protocols.LIFX_STATE_LABEL -> if (pk.length >= 68) labels[ip] = String(buf, 36, 32, Charsets.UTF_8).substringBefore('\u0000').trim()
                        Protocols.LIFX_STATE_EXTENDED_ZONES -> if (pk.length >= 38) zones[ip] = b.getShort(36).toInt() and 0xFFFF
                    }
                }
            }
        }
        return hosts.map { (ip, mac) ->
            val z = zones[ip] ?: 1
            FoundDevice(DeviceKind.LIFX, labels[ip]?.ifBlank { null } ?: "LIFX", ip, z,
                mapOf("mac" to LifxOutput.macText(mac), "zones" to z.toString()))
        }
    }
}
