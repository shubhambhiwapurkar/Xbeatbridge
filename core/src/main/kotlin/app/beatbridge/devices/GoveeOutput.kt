package app.beatbridge.devices

import app.beatbridge.MiniJson
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Every Govee answers on UDP port 4002 of whoever asked, so all Govee outputs and the scanner
 * share one socket bound there. Listeners get (sender IP, JSON text).
 */
object GoveeReplies {
    private var socket: DatagramSocket? = null
    private val listeners = CopyOnWriteArrayList<(String, String) -> Unit>()
    /** Last time each IP answered (System.nanoTime). */
    val lastSeen = ConcurrentHashMap<String, Long>()

    @Synchronized fun listen(l: (String, String) -> Unit): Boolean {
        listeners += l
        if (socket == null) {
            val s = runCatching {
                DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(Protocols.GOVEE_REPLY_PORT)) }
            }.getOrNull() ?: return false
            socket = s
            Thread({
                val buf = ByteArray(2048)
                while (!s.isClosed) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (e: Exception) { if (s.isClosed) break else continue }
                    val ip = p.address.hostAddress ?: continue
                    lastSeen[ip] = System.nanoTime()
                    val text = String(buf, 0, p.length, Charsets.UTF_8)
                    for (x in listeners) runCatching { x(ip, text) }
                }
            }, "bb-govee-replies").apply { isDaemon = true; start() }
        }
        return true
    }

    @Synchronized fun unlisten(l: (String, String) -> Unit) {
        listeners -= l
        if (listeners.isEmpty()) { socket?.close(); socket = null }
    }
}

/**
 * Govee over the LAN API, in DreamView ("razer") streaming mode: one colour per segment, as LedFx
 * does it (github.com/LedFx/LedFx/blob/v2.0.105/ledfx/devices/govee.py). Start-up order and
 * the 100 ms pauses are LedFx's: other orders can make a sleeping device flicker.
 * Needs "LAN Control" switched on for the light in the Govee Home app.
 *
 * Props: segments (default = pixels sent), mode = "stream" (default) or "color" (one colour,
 * for models without DreamView).
 */
class GoveeOutput(private val host: String, props: Map<String, String>) : UdpOutput("govee", 30, keepAliveMs = 1000) {
    private val colorOnly = props["mode"] == "color"
    private var lastStatus = 0L
    private var lastStreamOn = 0L
    private var started = 0L
    private val onReply: (String, String) -> Unit = { _, _ -> }

    init { if (colorOnly) maxFps = 10 }

    override fun open() {
        openUdp(host)
        GoveeReplies.listen(onReply)
        udp(Protocols.goveeStatus(), Protocols.GOVEE_CONTROL_PORT)
        if (!colorOnly) {
            Thread.sleep(100)
            udp(Protocols.goveeBrightness(100), Protocols.GOVEE_CONTROL_PORT)
            Thread.sleep(100)
            udp(Protocols.goveeRazer(Protocols.GOVEE_STREAM_ON), Protocols.GOVEE_CONTROL_PORT)
        } else udp(Protocols.goveeTurn(true), Protocols.GOVEE_CONTROL_PORT)
        started = System.nanoTime(); lastStreamOn = started; lastStatus = started
    }

    override fun write(rgb: ByteArray, pixels: Int) {
        if (colorOnly) {
            var r = 0; var g = 0; var b = 0
            for (i in 0 until pixels) { r += rgb[i * 3].toInt() and 0xFF; g += rgb[i * 3 + 1].toInt() and 0xFF; b += rgb[i * 3 + 2].toInt() and 0xFF }
            val n = pixels.coerceAtLeast(1)
            udp(Protocols.goveeColor(r / n, g / n, b / n), Protocols.GOVEE_CONTROL_PORT)
        } else udp(Protocols.goveeFrame(rgb, pixels), Protocols.GOVEE_CONTROL_PORT)
    }

    override fun poll() {
        val now = System.nanoTime()
        // Ask for status every 3 s; a light that rebooted has left streaming mode, so re-enter it every 10 s.
        if (now - lastStatus > 3_000_000_000L) { lastStatus = now; udp(Protocols.goveeStatus(), Protocols.GOVEE_CONTROL_PORT) }
        if (!colorOnly && now - lastStreamOn > 10_000_000_000L) {
            lastStreamOn = now; udp(Protocols.goveeRazer(Protocols.GOVEE_STREAM_ON), Protocols.GOVEE_CONTROL_PORT)
        }
        val seen = GoveeReplies.lastSeen[address.hostAddress]
        val answering = seen != null && now - seen < 10_000_000_000L
        if (now - started > 4_000_000_000L) {
            online = answering
            status = if (answering) "" else "Not answering. Is \"LAN Control\" on for this light in the Govee Home app?"
        }
    }

    override fun shutdown() {
        runCatching { if (!colorOnly) udp(Protocols.goveeRazer(Protocols.GOVEE_STREAM_OFF), Protocols.GOVEE_CONTROL_PORT) }
        GoveeReplies.unlisten(onReply)
        super.shutdown()
    }
}

/** Govee lights with LAN Control on answer a multicast "scan" on 4001 with their IP and model. */
object GoveeDiscovery {
    /** Segments for common models (seen in the Govee app); anything else defaults to 10. */
    private val segmentsBySku = mapOf("H6199" to 15, "H619A" to 15, "H619B" to 15, "H619C" to 15, "H619D" to 15, "H619E" to 15,
        "H6172" to 15, "H6168" to 15, "H6167" to 15, "H6046" to 10, "H6047" to 10, "H6056" to 6, "H61A0" to 15, "H61A1" to 15,
        "H61A2" to 15, "H61A3" to 15, "H70C1" to 20, "H70C2" to 20, "H6062" to 10, "H6066" to 9, "H6067" to 12, "H6061" to 10)

    fun scan(timeoutMs: Int): List<FoundDevice> {
        val found = ConcurrentHashMap<String, FoundDevice>()
        val l: (String, String) -> Unit = { ip, text ->
            runCatching {
                val m = MiniJson.parse(text) as Map<*, *>
                val msg = m["msg"] as Map<*, *>
                if (msg["cmd"] == "scan") {
                    val d = msg["data"] as Map<*, *>
                    val host = d["ip"]?.toString() ?: ip
                    val sku = d["sku"]?.toString().orEmpty()
                    val seg = segmentsBySku[sku] ?: 10
                    found[host] = FoundDevice(DeviceKind.GOVEE, "Govee $sku".trim(), host, seg,
                        mapOf("sku" to sku, "segments" to seg.toString(), "deviceId" to d["device"]?.toString().orEmpty()))
                }
            }
        }
        if (!GoveeReplies.listen(l)) return emptyList()
        try {
            DatagramSocket().use { s ->
                val p = Protocols.goveeScan()
                val group = InetAddress.getByName(Protocols.GOVEE_MULTICAST)
                repeat(2) { s.send(DatagramPacket(p, p.size, group, Protocols.GOVEE_SCAN_PORT)); Thread.sleep(timeoutMs / 3L) }
            }
            Thread.sleep(timeoutMs / 3L)
        } catch (_: Exception) {
        } finally { GoveeReplies.unlisten(l) }
        return found.values.toList()
    }
}
