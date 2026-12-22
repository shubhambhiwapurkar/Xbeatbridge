package app.beatbridge.devices.nanoleaf

import app.beatbridge.MiniJson
import app.beatbridge.devices.LightOutput
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Streams the show to a Nanoleaf over UDP external control. Props: token (from pairing), port
 * (HTTP API, default 16021), panels (panel ids in show order, comma-separated), proto (v1/v2),
 * transition (×100 ms, default 0 = instant).
 *
 * [send] only copies the newest frame (each panel = the average of its share of the canvas).
 * A stream thread sends it at ~30 Hz (re-sent once a second when nothing changes, so a panel
 * that rebooted catches up) and a watch thread checks every 5 s that the device still shows
 * "*ExtControl*", putting it back if another app or the remote switched effects. A Nanoleaf
 * the user switched off is left off until it is turned on again.
 */
class NanoleafOutput(private val host: String, props: Map<String, String>) : LightOutput {
    private val token = props["token"].orEmpty()
    private val apiPort = props["port"]?.toIntOrNull() ?: NanoleafProtocol.API_PORT
    private val ids = props["panels"].orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.toIntArray()
    private val proto = props["proto"] ?: NanoleafProtocol.protoForModel(props["model"])
    private val transition = props["transition"]?.toIntOrNull() ?: 0
    private val base = NanoleafProtocol.apiUrl(host, apiPort, token)

    @Volatile override var status: String = if (token.isEmpty()) "Not paired: ${NanoleafPairing.INSTRUCTIONS}" else "Connecting…"
        private set
    @Volatile override var online = false
        private set

    private val lock = Object()
    private val latest = ByteArray(ids.size * 3)
    @Volatile private var fresh = false
    @Volatile private var closed = false
    @Volatile private var needEnter = true
    @Volatile private var streamHost: InetAddress? = null
    @Volatile private var streamPort = NanoleafProtocol.STREAM_PORT_V2
    private var stream: Thread? = null
    private var watch: Thread? = null

    init {
        if (token.isNotEmpty() && ids.isNotEmpty()) {
            stream = Thread(::streamLoop, "bb-nanoleaf").apply { isDaemon = true; start() }
            watch = Thread(::watchLoop, "bb-nanoleaf-watch").apply { isDaemon = true; start() }
        } else if (token.isNotEmpty()) status = "No panels: pair again to read the layout"
    }

    override fun send(rgb: ByteArray, pixels: Int) {
        if (closed || ids.isEmpty()) return
        synchronized(lock) { NanoleafProtocol.slices(rgb, pixels, ids.size, latest) }
        fresh = true
        stream?.let { java.util.concurrent.locks.LockSupport.unpark(it) }
    }

    override fun close() {
        closed = true
        stream?.interrupt(); watch?.interrupt()
    }

    /** Switches the device to external control. Returns true when it accepted. */
    private fun enter(): Boolean {
        val r = NanoleafProtocol.http("PUT", "$base/effects", NanoleafProtocol.extControlBody(proto))
        when {
            r.code == -1 -> { status = "Can't reach the Nanoleaf"; online = false; return false }
            r.code == 401 || r.code == 403 -> { status = "The Nanoleaf forgot this pairing: pair again"; online = false; return false }
            r.code / 100 != 2 -> { status = "Nanoleaf refused streaming (HTTP ${r.code})"; online = false; return false }
        }
        var target = runCatching { InetAddress.getByName(host) }.getOrNull() ?: run { status = "Can't find $host"; return false }
        var port = NanoleafProtocol.STREAM_PORT_V2
        if (proto == "v1") {
            val m = runCatching { MiniJson.parse(r.body) }.getOrNull() as? Map<*, *>
            (m?.get("streamControlPort") as? Number)?.toInt()?.let { port = it }
            (m?.get("streamControlIpAddr") as? String)?.let { ip -> runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { target = it } }
        }
        streamHost = target; streamPort = port
        status = ""; online = true
        return true
    }

    private fun streamLoop() {
        val rgb = ByteArray(ids.size * 3)
        val packet = ByteArray(2 + 8 * ids.size)
        var backoff = 1000L
        var lastSent = 0L
        DatagramSocket().use { sock ->
            while (!closed) {
                if (needEnter) {
                    if (enter()) { needEnter = false; backoff = 1000L; fresh = true }
                    else { sleep(backoff); backoff = minOf(backoff * 2, 10_000L); continue }
                }
                val now = System.nanoTime()
                if (fresh || now - lastSent > 1_000_000_000L) {
                    fresh = false
                    synchronized(lock) { System.arraycopy(latest, 0, rgb, 0, rgb.size) }
                    val len = if (proto == "v1") NanoleafProtocol.packetV1(ids, rgb, transition, packet)
                    else NanoleafProtocol.packetV2(ids, rgb, transition, packet)
                    val addr = streamHost
                    if (addr != null) {
                        try { sock.send(DatagramPacket(packet, len, addr, streamPort)); lastSent = now }
                        catch (e: Exception) { status = "Send failed: ${e.message}"; online = false; needEnter = true }
                    }
                }
                // ~30 Hz: Nanoleaf drops frames that arrive faster (LedFx uses 30 for the same reason).
                val wait = 33_000_000L - (System.nanoTime() - now)
                if (wait > 0) java.util.concurrent.locks.LockSupport.parkNanos(wait)
                if (Thread.interrupted() && closed) break
            }
        }
    }

    private fun watchLoop() {
        while (!closed) {
            sleep(5000)
            if (closed || needEnter) continue
            val sel = NanoleafProtocol.http("GET", "$base/effects/select", timeoutMs = 2000)
            if (sel.code == -1) { online = false; status = "Nanoleaf not answering"; continue }
            val effect = runCatching { MiniJson.parse(sel.body) as? String }.getOrNull()
            if (effect == NanoleafProtocol.EXT_CONTROL_EFFECT) { if (!online) { online = true; status = "" }; continue }
            val on = NanoleafProtocol.http("GET", "$base/state/on", timeoutMs = 2000)
            val isOn = ((runCatching { MiniJson.parse(on.body) }.getOrNull() as? Map<*, *>)?.get("value") as? Boolean) ?: true
            if (!isOn) { status = "Switched off"; online = false; continue }
            needEnter = true
        }
    }

    private fun sleep(ms: Long) { try { Thread.sleep(ms) } catch (e: InterruptedException) { } }
}
