package app.beatbridge.devices.openrgb

import app.beatbridge.devices.LightOutput
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.LockSupport

/**
 * Streams the show to one OpenRGB controller (a keyboard, a RAM stick, a fan hub…).
 *
 * [host] is "host" or "host:port"; [props] are the ones [OpenRgbDiscovery] returns (index,
 * leds, name, location). All outputs on one host share a single TCP connection and its
 * thread ([OpenRgbConnection]); [send] only copies the frame and wakes that thread. Each
 * controller is put in its Direct (custom) mode, then gets UPDATE_LEDS at up to [MAX_FPS],
 * newest frame only. If OpenRGB's device list changes, controllers are found again by name and
 * location; if the server goes away the connection retries with back-off.
 */
class OpenRgbOutput(host: String, props: Map<String, String>) : LightOutput {
    companion object { const val MAX_FPS = 45 }

    internal val wantIndex = props["index"]?.toIntOrNull() ?: 0
    internal val wantName = props["name"].orEmpty()
    internal val wantLocation = props["location"].orEmpty()
    /** LED count the controller reports (props until the server tells us). */
    @Volatile internal var leds = (props["leds"]?.toIntOrNull() ?: 1).coerceAtLeast(1)
    /** Controller index on the server right now, -1 while unknown. */
    @Volatile internal var index = -1
    @Volatile internal var needsSetup = true
    @Volatile internal var lastSent = 0L

    // The newest canvas from the show (guarded by this).
    private var canvas = ByteArray(0)
    private var canvasPixels = 0
    private var dirty = false
    internal var colors = ByteArray(0)
    internal var packet = ByteArray(0)

    @Volatile private var closed = false
    private val conn = OpenRgbConnection.acquire(host.trim(), this)

    override val status: String get() = when {
        closed -> "Closed"
        index >= 0 && conn.connected -> ""
        conn.connected -> "OpenRGB doesn't list \"${wantName.ifBlank { "this device" }}\" any more. Is it plugged in?"
        else -> conn.problem
    }
    override val online: Boolean get() = !closed && conn.connected && index >= 0

    override fun send(rgb: ByteArray, pixels: Int) {
        if (closed || pixels <= 0) return
        synchronized(this) {
            if (canvas.size < pixels * 3) canvas = ByteArray(pixels * 3)
            System.arraycopy(rgb, 0, canvas, 0, minOf(pixels * 3, rgb.size))
            canvasPixels = pixels
            dirty = true
        }
        conn.wake()
    }

    /** Called on the connection thread: resamples the newest canvas into [packet]. Returns its length, or 0 if nothing new. */
    internal fun takeFrame(): Int {
        val n = leds
        val idx = index
        if (idx < 0) return 0
        synchronized(this) {
            if (!dirty) return 0
            dirty = false
            if (colors.size < n * 3) colors = ByteArray(n * 3)
            resampleRgb(canvas, canvasPixels, colors, n)
        }
        if (packet.size < OpenRgbProtocol.updateLedsSize(n)) packet = ByteArray(OpenRgbProtocol.updateLedsSize(n))
        return OpenRgbProtocol.writeUpdateLeds(packet, idx, colors, n)
    }

    internal fun hasFrame(): Boolean = synchronized(this) { dirty }

    override fun close() {
        if (closed) return
        closed = true
        OpenRgbConnection.release(conn, this)
    }
}

/** One TCP connection to an OpenRGB server, shared by every [OpenRgbOutput] on that host. */
internal class OpenRgbConnection private constructor(private val hostPort: String) {
    companion object {
        private val pool = HashMap<String, OpenRgbConnection>()
        /** Back-off between reconnects, ms (shortened in tests). */
        @Volatile internal var retryBaseMs = 1000L

        fun acquire(hostPort: String, o: OpenRgbOutput): OpenRgbConnection = synchronized(pool) {
            val c = pool.getOrPut(hostPort) { OpenRgbConnection(hostPort) }
            c.outputs += o
            c.needMatch = true
            c.start()
            c.wake()
            c
        }

        fun release(c: OpenRgbConnection, o: OpenRgbOutput) = synchronized(pool) {
            c.outputs -= o
            if (c.outputs.isEmpty()) { pool.remove(c.hostPort); c.shutdown() }
        }
    }

    val outputs = CopyOnWriteArrayList<OpenRgbOutput>()
    @Volatile var connected = false
        private set
    @Volatile var problem = "Connecting to OpenRGB…"
        private set
    /** An output joined: find its controller on the next round. */
    @Volatile var needMatch = false
    @Volatile private var stop = false
    private var thread: Thread? = null
    private var session: OpenRgbSession? = null

    private fun start() {
        if (thread != null) return
        thread = Thread(::loop, "bb-openrgb").apply { isDaemon = true; start() }
    }

    fun wake() { thread?.let { LockSupport.unpark(it) } }

    private fun shutdown() {
        stop = true
        session?.close()
        wake()
    }

    private fun loop() {
        val (host, port) = splitHostPort(hostPort)
        var failures = 0
        val frameNanos = 1_000_000_000L / OpenRgbOutput.MAX_FPS
        while (!stop) {
            var s = session
            if (s == null) {
                try {
                    s = OpenRgbSession(host, port, 2000)
                    s.handshake(OpenRgbDiscovery.CLIENT_NAME, 1000)
                    session = s
                    needMatch = false
                    relist(s)
                    connected = true
                    problem = ""
                    failures = 0
                } catch (e: IOException) {
                    s?.close(); session = null
                    connected = false
                    problem = "Can't reach OpenRGB on $host. Open OpenRGB and start its SDK server (SDK Server tab → Start Server)."
                    failures++
                    val wait = (retryBaseMs * minOf(failures, 5)).coerceAtMost(5000L)
                    LockSupport.parkNanos(wait * 1_000_000L)
                    continue
                }
            }
            try {
                if (s.drain().contains(OpenRgbProtocol.DEVICE_LIST_UPDATED) || needMatch) { needMatch = false; relist(s) }
                var next = Long.MAX_VALUE
                val now = System.nanoTime()
                var wrote = false
                for (o in outputs) {
                    if (o.index < 0) continue
                    if (o.needsSetup) {
                        s.write(OpenRgbProtocol.packet(o.index, OpenRgbProtocol.SET_CUSTOM_MODE))
                        o.needsSetup = false
                        wrote = true
                    }
                    if (!o.hasFrame()) continue
                    val due = o.lastSent + frameNanos
                    if (now < due) { next = minOf(next, due); continue }
                    val len = o.takeFrame()
                    if (len > 0) { s.write(o.packet, len); o.lastSent = now; wrote = true }
                }
                if (wrote) s.flush()
                // Sleep until the next frame is due or a new one arrives (send() unparks us);
                // wake at least every 100 ms to read what the server sends.
                val wait = if (next == Long.MAX_VALUE) 100_000_000L else (next - System.nanoTime()).coerceIn(0L, 100_000_000L)
                if (wait > 0) LockSupport.parkNanos(wait)
            } catch (e: IOException) {
                s.close(); session = null
                connected = false
                problem = "Lost the connection to OpenRGB. Reconnecting…"
                outputs.forEach { it.index = -1; it.needsSetup = true }
            }
        }
        session?.close(); session = null
        connected = false
    }

    /** Asks for the controller list and finds each output's controller (by name and location, else by index). */
    private fun relist(s: OpenRgbSession) {
        val list = s.controllers(3000)
        for (o in outputs) {
            val i = match(list, o)
            if (i != o.index) o.needsSetup = true
            o.index = i
            if (i >= 0) list[i]?.let { if (it.leds > 0) o.leds = it.leds }
        }
    }

    private fun match(list: List<OpenRgbProtocol.Controller?>, o: OpenRgbOutput): Int {
        if (o.wantName.isNotEmpty()) {
            val exact = list.indices.filter { list[it]?.name == o.wantName && list[it]?.location == o.wantLocation }
            if (exact.isNotEmpty()) return exact.minByOrNull { kotlin.math.abs(it - o.wantIndex) }!!
            val byName = list.indices.filter { list[it]?.name == o.wantName }
            if (byName.size == 1) return byName[0]
            if (byName.isNotEmpty()) return byName.minByOrNull { kotlin.math.abs(it - o.wantIndex) }!!
            return -1
        }
        return if (o.wantIndex in list.indices && list[o.wantIndex] != null) o.wantIndex else -1
    }
}
