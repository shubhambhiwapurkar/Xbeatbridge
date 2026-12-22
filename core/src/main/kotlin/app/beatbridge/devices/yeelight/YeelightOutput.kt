package app.beatbridge.devices.yeelight

import app.beatbridge.devices.LightOutput
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/**
 * One Yeelight bulb or strip, shown as a single colour: the average of the canvas in linear
 * light, lightly smoothed. Props: port (default 55443), support (methods from discovery),
 * model.
 *
 * Connects to the control port, switches the light on and asks for music mode (the bulb dials
 * back to a server we open), then streams set_rgb/set_bright at ~25 Hz there. Without music
 * mode it falls back to the control connection at one command a second (the bulb's ~60/min
 * limit) and tries music mode again every 30 s. All network I/O is on its own thread.
 */
class YeelightOutput(private val host: String, props: Map<String, String>) : LightOutput {
    private val port = props["port"]?.toIntOrNull() ?: YeelightProtocol.PORT
    private val support = props["support"].orEmpty().split(' ').filter { it.isNotBlank() }.toSet()
    private val colour = support.isEmpty() || "set_rgb" in support
    private val hasScene = "set_scene" in support

    @Volatile override var status: String = "Connecting…"
        private set
    @Volatile override var online = false
        private set
    /** True while the bulb streams in music mode (no rate limit). */
    @Volatile var musicMode = false
        private set

    private val target = AtomicInteger(0)      // 0xRRGGBB, newest frame's average
    @Volatile private var closed = false
    @Volatile private var control: Socket? = null
    @Volatile private var music: Socket? = null
    private var cmdId = 1
    private val thread = Thread(::run, "bb-yeelight").apply { isDaemon = true }

    init { thread.start() }

    override fun send(rgb: ByteArray, pixels: Int) {
        if (closed) return
        val px = minOf(pixels, rgb.size / 3)
        if (px <= 0) return
        var r = 0f; var g = 0f; var b = 0f
        for (i in 0 until px) {
            r += LIN[rgb[i * 3].toInt() and 0xFF]; g += LIN[rgb[i * 3 + 1].toInt() and 0xFF]; b += LIN[rgb[i * 3 + 2].toInt() and 0xFF]
        }
        target.set((enc(r / px) shl 16) or (enc(g / px) shl 8) or enc(b / px))
    }

    override fun close() {
        closed = true
        runCatching { music?.getOutputStream()?.let { write(it, YeelightProtocol.command(next(), "set_music", 0)) } }
        runCatching { music?.close() }; runCatching { control?.close() }
        thread.interrupt()
    }

    private fun next() = cmdId++.also { if (cmdId > 100_000) cmdId = 1 }

    private fun run() {
        var backoff = 1000L
        while (!closed) {
            try {
                session()
                backoff = 1000L
            } catch (e: IOException) {
                online = false; musicMode = false
                status = if (e is java.net.ConnectException || e is java.net.SocketTimeoutException)
                    "Can't reach the light. ${YeelightDiscovery.LAN_CONTROL_HINT}" else "Connection lost: ${e.message}"
            } finally {
                runCatching { music?.close() }; runCatching { control?.close() }
                music = null; control = null
            }
            if (closed) break
            try { Thread.sleep(backoff) } catch (e: InterruptedException) { if (closed) break }
            backoff = minOf(backoff * 2, 15_000L)
        }
    }

    /** One connection; returns or throws when it ends. */
    private fun session() {
        val c = Socket()
        control = c
        c.connect(InetSocketAddress(host, port), 2500)
        c.soTimeout = 50
        c.tcpNoDelay = true
        val ctl = c.getOutputStream()
        write(ctl, YeelightProtocol.command(next(), "set_power", "on", "sudden", 0))
        drain(c)
        var out: OutputStream = tryMusic(c) ?: ctl
        musicMode = out !== ctl
        online = true
        status = if (musicMode) "" else "Limited speed: music mode unavailable"
        var lastRgb = -1; var lastBright = -1
        var lastSend = 0L; var lastMusicTry = System.nanoTime()
        // Smoothed colour in linear light.
        var sr = 0f; var sg = 0f; var sb = 0f
        while (!closed) {
            val period = if (musicMode) 40_000_000L else 1_100_000_000L
            val t0 = System.nanoTime()
            val tg = target.get()
            val tr = LIN[(tg shr 16) and 0xFF]; val tgg = LIN[(tg shr 8) and 0xFF]; val tb = LIN[tg and 0xFF]
            // Fast attack, softer release, so hits still punch on a bulb that can't flicker cleanly.
            val a = if (tr + tgg + tb > sr + sg + sb) 0.75f else 0.35f
            val k = if (musicMode) a else 1f
            sr += (tr - sr) * k; sg += (tgg - sg) * k; sb += (tb - sb) * k
            val (rgb, bright) = YeelightProtocol.split(enc(sr), enc(sg), enc(sb))
            val keepAlive = t0 - lastSend > 2_000_000_000L
            if (rgb != lastRgb || bright != lastBright || keepAlive) {
                if (!musicMode && hasScene && colour) {
                    // One command carries both: the normal-mode rate limit counts commands.
                    write(out, YeelightProtocol.command(next(), "set_scene", "color", rgb, bright))
                    lastRgb = rgb; lastBright = bright
                } else {
                    var sentRgb = false
                    if (colour && (rgb != lastRgb || keepAlive)) {
                        write(out, YeelightProtocol.command(next(), "set_rgb", rgb, "sudden", 0)); lastRgb = rgb; sentRgb = true
                    }
                    if ((bright != lastBright || keepAlive) && (musicMode || !sentRgb)) {
                        write(out, YeelightProtocol.command(next(), "set_bright", bright, "sudden", 0)); lastBright = bright
                    }
                }
                lastSend = t0
            }
            if (!musicMode) {
                drain(c)
                if (t0 - lastMusicTry > 30_000_000_000L) {
                    lastMusicTry = t0
                    tryMusic(c)?.let { out = it; musicMode = true; status = "" }
                }
            }
            val wait = period - (System.nanoTime() - t0)
            if (wait > 0) LockSupport.parkNanos(wait)
        }
    }

    /** Asks the bulb into music mode; the stream to write to, or null if it didn't call back. */
    private fun tryMusic(c: Socket): OutputStream? {
        if ("set_music" !in support && support.isNotEmpty()) return null
        val local = c.localAddress ?: return null
        return runCatching {
            ServerSocket(0, 1, local).use { server ->
                server.soTimeout = 3000
                write(c.getOutputStream(), YeelightProtocol.command(next(), "set_music", 1, local.hostAddress.substringBefore('%'), server.localPort))
                val m = server.accept()
                m.tcpNoDelay = true
                music = m
                m.getOutputStream()
            }
        }.getOrNull()
    }

    private fun write(o: OutputStream, s: String) { o.write(s.toByteArray()); o.flush() }

    /** Reads (and ignores) replies so the control connection's buffer never fills. */
    private fun drain(c: Socket) {
        val inp = c.getInputStream()
        val buf = ByteArray(512)
        try {
            while (inp.available() > 0) if (inp.read(buf) < 0) throw IOException("closed by the light")
        } catch (e: java.net.SocketTimeoutException) { }
    }

    private companion object {
        val LIN = FloatArray(256) { Math.pow(it / 255.0, 2.2).toFloat() }
        fun enc(lin: Float): Int = (Math.pow(lin.coerceIn(0f, 1f).toDouble(), 1 / 2.2) * 255 + 0.5).toInt().coerceIn(0, 255)
    }
}
