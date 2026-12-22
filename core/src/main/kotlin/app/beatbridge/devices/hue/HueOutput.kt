package app.beatbridge.devices.hue

import app.beatbridge.MiniJson
import app.beatbridge.devices.LightOutput
import org.bouncycastle.tls.DTLSTransport
import java.net.DatagramSocket
import java.util.concurrent.locks.LockSupport

/**
 * Streams the show to a Hue Entertainment area at [rateHz] (default 50 Hz; the bridge passes
 * about 25 updates a second on to the lights over Zigbee).
 *
 * Lifecycle, on its own thread: PUT {"action":"start"} on the area → DTLS handshake → stream the
 * newest frame every tick (repeating the last one when the show sends nothing, so the bridge's
 * 10-second idle timeout never fires). A watchdog checks the area every 5 s and restarts the
 * stream if the bridge stopped it (another app took over, bridge rebooted). [close] stops the
 * area so the lights go back to normal. [send] only copies the frame and never blocks.
 *
 * The canvas is spread over the area's channels left to right ([HueChannelMixer]); one channel
 * per light, or per segment of a gradient strip.
 */
class HueOutput internal constructor(
    private val host: String,
    private val props: Map<String, String>,
    private val http: HueHttp,
    private val streamPort: Int,
    private val rateHz: Int,
) : LightOutput {
    constructor(host: String, props: Map<String, String>) :
        this(host, props, HueHttps(host, props[HuePairing.P_CERT]), STREAM_PORT, 50)

    companion object {
        const val STREAM_PORT = 2100
    }

    @Volatile override var status: String = "Connecting to Hue…"
        private set
    @Volatile override var online: Boolean = false
        private set

    private val username = props[HuePairing.P_USERNAME].orEmpty()
    private val clientkey = props[HuePairing.P_CLIENTKEY].orEmpty()
    private val appId = props[HuePairing.P_APP_ID].orEmpty()
    private val area = props[HuePairing.P_AREA].orEmpty()
    private val channelIds: IntArray = props[HuePairing.P_CHANNEL_IDS]?.split(',')?.mapNotNull { it.trim().toIntOrNull() }?.toIntArray()
        ?.takeIf { it.isNotEmpty() }
        ?: IntArray((props[HuePairing.P_CHANNELS]?.toIntOrNull() ?: 0).coerceIn(0, HueStream.MAX_CHANNELS)) { it }

    private val lock = Object()
    private var frame = ByteArray(0)
    private var framePixels = 0
    private var haveFrame = false
    @Volatile private var closed = false
    @Volatile private var restart = false
    private val thread: Thread?

    init {
        val problem = when {
            username.isEmpty() || clientkey.isEmpty() || appId.isEmpty() -> "Pair this Hue bridge first (press its link button)"
            area.length != HueStream.ID_SIZE || channelIds.isEmpty() -> HuePairing.NO_AREA
            else -> null
        }
        thread = if (problem != null) { status = problem; null }
        else Thread(::run, "bb-hue-$host").apply { isDaemon = true; start() }
    }

    override fun send(rgb: ByteArray, pixels: Int) {
        if (thread == null || closed) return
        val n = (pixels * 3).coerceAtMost(rgb.size)
        synchronized(lock) {
            if (frame.size < n) frame = ByteArray(n)
            System.arraycopy(rgb, 0, frame, 0, n)
            framePixels = n / 3
            haveFrame = true
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        thread?.let { LockSupport.unpark(it) }
    }

    private fun auth() = mapOf("hue-application-key" to username)
    private val areaPath get() = "/clip/v2/resource/entertainment_configuration/$area"

    /** Starts streaming mode on the area; returns an error for the user, or null. */
    private fun startArea(): String? {
        val r = runCatching { http.request("PUT", areaPath, """{"action":"start"}""", auth()) }
            .getOrElse { return "Can't reach the Hue bridge at $host" }
        if (r.code == 403 || r.code == 401) return "The Hue bridge no longer knows BeatBridge. Pair it again."
        if (r.code == 404) return "The Entertainment area was deleted. Pair again to pick another."
        if (r.code >= 400) return "Hue bridge refused streaming: ${errorText(r.body) ?: "HTTP ${r.code}"}"
        return errorText(r.body)
    }

    private fun stopArea() { runCatching { http.request("PUT", areaPath, """{"action":"stop"}""", auth()) } }

    private fun errorText(body: String): String? {
        val m = runCatching { MiniJson.parse(body) }.getOrNull() as? Map<*, *> ?: return null
        val e = (m["errors"] as? List<*>)?.firstOrNull() as? Map<*, *> ?: return null
        return (e["description"] as? String)?.takeIf { it.isNotBlank() }
    }

    private fun run() {
        val mixer = HueChannelMixer()
        val n = channelIds.size
        val rgb16 = IntArray(n * 3)
        val packet = ByteArray(HueStream.size(n))
        var work = ByteArray(0)
        var workPixels = 0
        var seq = 0
        var backoffMs = 1000L
        val tick = 1_000_000_000L / rateHz.coerceIn(1, 60)
        val watchdog = Thread(::watch, "bb-hue-watch-$host").apply { isDaemon = true; start() }
        while (!closed) {
            status = "Connecting to Hue…"
            val err = startArea()
            if (err != null) { fail(err, backoffMs); backoffMs = (backoffMs * 2).coerceAtMost(15_000); continue }
            var link: Pair<DatagramSocket, DTLSTransport>? = null
            try {
                link = HueDtls.connect(host, streamPort, appId, clientkey)
                status = ""; online = true; backoffMs = 1000L; restart = false
                var next = System.nanoTime()
                while (!closed && !restart) {
                    synchronized(lock) {
                        if (haveFrame) {
                            if (work.size < framePixels * 3) work = ByteArray(framePixels * 3)
                            System.arraycopy(frame, 0, work, 0, framePixels * 3)
                            workPixels = framePixels
                            haveFrame = false
                        }
                    }
                    mixer.mix(work, workPixels, n, rgb16)
                    val len = HueStream.write(packet, seq, area, channelIds, rgb16)
                    seq = (seq + 1) and 0xFF
                    link.second.send(packet, 0, len)
                    next += tick
                    val wait = next - System.nanoTime()
                    if (wait > 0) LockSupport.parkNanos(wait) else next = System.nanoTime()
                }
            } catch (e: Exception) {
                if (!closed) fail("Hue stream lost (${e.message ?: e.javaClass.simpleName}). Reconnecting…", backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(15_000)
            } finally {
                online = false
                link?.let { runCatching { it.second.close() }; it.first.close() }
            }
        }
        watchdog.interrupt()
        stopArea()
        online = false
        status = "Stopped"
    }

    private fun fail(msg: String, waitMs: Long) {
        online = false
        status = msg
        val until = System.nanoTime() + waitMs * 1_000_000L
        while (!closed && System.nanoTime() < until) LockSupport.parkNanos(until - System.nanoTime())
    }

    /** Every 5 s while streaming: is the area still streaming? If not, start it again. */
    private fun watch() {
        while (!closed) {
            try { Thread.sleep(5000) } catch (e: InterruptedException) { return }
            if (closed || !online) continue
            val r = runCatching { http.request("GET", areaPath, null, auth()) }.getOrNull() ?: continue
            val d = ((runCatching { MiniJson.parse(r.body) }.getOrNull() as? Map<*, *>)?.get("data") as? List<*>)?.firstOrNull() as? Map<*, *>
                ?: continue
            if (d["status"] == "inactive") restart = true
        }
    }
}
