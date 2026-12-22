package app.beatbridge.devices.screen

import app.beatbridge.devices.DeviceKind
import app.beatbridge.devices.FoundDevice
import app.beatbridge.devices.openrgb.resampleRgb
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns any browser on the Wi-Fi — a phone, tablet, TV or laptop — into a light, with nothing to
 * install. Open [url] there: GET /light is a full-screen page (it keeps the screen awake with
 * the Wake Lock API and offers solid colour, a gradient across the screen or a strip of
 * blocks), and GET /light/stream is a Server-Sent Events stream of colour frames, base64 RGB,
 * up to 60 a second, newest frame only.
 *
 * Dependency-free (a [ServerSocket] and a thread per browser), so it runs the same on Android
 * and on the desktop. Each browser keeps a random id in localStorage, so it is the same light
 * after a reload or a lost connection; [connected] lists them for the device list and a
 * [ScreenOutput] with that id drives it.
 */
class ScreenServer(private val wantedPort: Int = DEFAULT_PORT) {
    companion object {
        /** Clear of the desktop remote (8787–8789). */
        const val DEFAULT_PORT = 8765
        const val MAX_FPS = 60
        /** A browser that hasn't taken a frame for this long is dropped. */
        private const val STALL_NANOS = 3_000_000_000L

        /** The server the apps share; [ScreenOutput] uses it. Started on first use. */
        @Volatile var shared: ScreenServer? = null
            private set

        @Synchronized fun ensureShared(port: Int = DEFAULT_PORT): ScreenServer =
            shared ?: ScreenServer(port).also { it.start(); shared = it }

        @Synchronized fun stopShared() { shared?.stop(); shared = null }

        /** Friendly name from a browser's User-Agent. */
        fun friendlyName(ua: String): String {
            val u = ua.lowercase()
            return when {
                listOf("smart-tv", "smarttv", "tizen", "web0s", "webos", "bravia", "crkey", "googletv", "android tv", "hbbtv", "aftt", "aftm", "aftb", "aft", "roku", "netcast")
                    .any { u.contains(it) } -> "TV"
                u.contains("ipad") || (u.contains("macintosh") && u.contains("mobile")) -> "iPad"
                u.contains("iphone") -> "iPhone"
                u.contains("android") && u.contains("mobile") -> "Android phone"
                u.contains("android") -> "Android tablet"
                u.contains("cros") -> "Chromebook"
                u.contains("macintosh") || u.contains("mac os") -> "Mac"
                u.contains("windows") -> "Windows PC"
                u.contains("linux") -> "Linux PC"
                else -> "Screen"
            }
        }

        /** IPv4 addresses of this machine on the local network (Wi-Fi/Ethernet), best first. */
        fun lanAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .sortedBy { n -> val nm = n.name.lowercase(); if (nm.startsWith("wlan") || nm.startsWith("wl") || nm.startsWith("en") || nm.startsWith("eth")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .filter { it.isSiteLocalAddress }
                .map { it.hostAddress }
        }.getOrDefault(emptyList())
    }

    /** One connected browser. */
    internal inner class Client(val id: String, val socket: Socket, val name: String, val ua: String) {
        @Volatile var pixels = 1
        @Volatile var mode = "solid"
        @Volatile var writingSince = 0L
        @Volatile var alive = true
        val connectedAt = System.currentTimeMillis()
        val host: String = socket.inetAddress?.hostAddress ?: ""
    }

    /** The newest frame for one light id (guarded by itself). */
    internal class Slot {
        var rgb = ByteArray(0)
        var pixels = 0
        var version = 0L
    }

    private var server: ServerSocket? = null
    @Volatile var port = 0
        private set
    @Volatile private var running = false
    private val clients = ConcurrentHashMap<String, Client>()
    private val slots = ConcurrentHashMap<String, Slot>()

    @Synchronized fun start() {
        if (running) return
        var s: ServerSocket? = null
        for (p in if (wantedPort == 0) listOf(0) else listOf(wantedPort, wantedPort + 1, wantedPort + 2, 0)) {
            if (p < 0 || p > 65535) continue
            s = runCatching { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(p), 32) } }.getOrNull()
            if (s != null) break
        }
        val srv = s ?: throw IOException("No free port for the screen-light server")
        server = srv
        port = srv.localPort
        running = true
        Thread({ acceptLoop(srv) }, "bb-screen").apply { isDaemon = true; start() }
        Thread(::watchdog, "bb-screen-watch").apply { isDaemon = true; start() }
    }

    @Synchronized fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        clients.values.forEach { runCatching { it.socket.close() } }
        clients.clear()
    }

    /** Address to open on the screen, e.g. http://192.168.1.5:8765/light (null while stopped). */
    fun url(): String? {
        if (!running) return null
        val ip = lanAddresses().firstOrNull() ?: "localhost"
        return "http://$ip:$port/light"
    }

    /** Browsers connected right now, as devices: kind SCREEN, props id, pixels, mode, ua. */
    fun connected(): List<FoundDevice> = clients.values.filter { it.alive }.sortedBy { it.connectedAt }.map {
        FoundDevice(
            DeviceKind.SCREEN, it.name, it.host, it.pixels,
            mapOf("id" to it.id, "pixels" to it.pixels.toString(), "mode" to it.mode, "ua" to it.ua),
        )
    }

    fun isConnected(id: String): Boolean = clients[id]?.alive == true

    /** Publishes a frame for light [id]. Copies and returns at once. */
    fun publish(id: String, rgb: ByteArray, pixels: Int) {
        if (pixels <= 0) return
        val slot = slots.getOrPut(id) { Slot() }
        synchronized(slot) {
            if (slot.rgb.size < pixels * 3) slot.rgb = ByteArray(pixels * 3)
            System.arraycopy(rgb, 0, slot.rgb, 0, minOf(rgb.size, pixels * 3))
            slot.pixels = pixels
            slot.version++
            (slot as Object).notifyAll()
        }
    }

    // ---- HTTP ---------------------------------------------------------------------------

    private fun acceptLoop(srv: ServerSocket) {
        while (running) {
            val sock = try { srv.accept() } catch (e: IOException) { if (running) continue else break }
            Thread({ handle(sock) }, "bb-screen-client").apply { isDaemon = true; start() }
        }
    }

    /** Closes browsers stuck in a write (gone without a FIN, or far too slow). */
    private fun watchdog() {
        while (running) {
            Thread.sleep(500)
            val now = System.nanoTime()
            for (c in clients.values) {
                val w = c.writingSince
                if (w != 0L && now - w > STALL_NANOS) { c.alive = false; runCatching { c.socket.close() } }
            }
        }
    }

    private class Request(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>)

    private fun readRequest(input: InputStream): Request? {
        val buf = StringBuilder()
        var last4 = 0
        while (buf.length < 8192) {
            val b = input.read()
            if (b < 0) return null
            buf.append(b.toChar())
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A || buf.endsWith("\n\n")) break
        }
        val lines = buf.toString().split("\r\n", "\n")
        val parts = lines.firstOrNull()?.split(" ") ?: return null
        if (parts.size < 2) return null
        val target = parts[1]
        val q = target.substringAfter('?', "")
        val query = q.split('&').filter { it.isNotEmpty() }.associate {
            val k = it.substringBefore('='); val v = it.substringAfter('=', "")
            dec(k) to dec(v)
        }
        val headers = lines.drop(1).filter { ':' in it }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        return Request(parts[0].uppercase(), target.substringBefore('?'), query, headers)
    }

    private fun dec(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    private fun handle(sock: Socket) {
        try {
            sock.tcpNoDelay = true
            sock.soTimeout = 10_000
            val input = BufferedInputStream(sock.getInputStream())
            val req = readRequest(input) ?: run { sock.close(); return }
            val out = sock.getOutputStream()
            if (req.method != "GET" && req.method != "HEAD") { respond(out, 405, "text/plain", "Method not allowed".toByteArray()); sock.close(); return }
            when (req.path) {
                "/", "/light", "/light/" -> { respond(out, 200, "text/html; charset=utf-8", if (req.method == "HEAD") ByteArray(0) else ScreenPage.HTML.toByteArray()); sock.close() }
                "/light/stream" -> stream(sock, out, req)
                "/favicon.ico" -> { respond(out, 204, "text/plain", ByteArray(0)); sock.close() }
                else -> { respond(out, 404, "text/plain", "Not found".toByteArray()); sock.close() }
            }
        } catch (_: Exception) {
            runCatching { sock.close() }
        }
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val reason = when (code) { 200 -> "OK"; 204 -> "No Content"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; else -> "OK" }
        out.write(("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(body)
        out.flush()
    }

    private fun stream(sock: Socket, out: OutputStream, req: Request) {
        val id = req.query["id"]?.filter { it.isLetterOrDigit() || it == '-' }?.take(40)?.ifEmpty { null } ?: newId()
        val ua = req.headers["user-agent"].orEmpty()
        val custom = req.query["name"]?.trim()?.take(40)?.ifEmpty { null }
        val name = custom ?: "${friendlyName(ua)} (${id.takeLast(4)})"
        val c = Client(id, sock, name, ua)
        c.pixels = (req.query["pixels"]?.toIntOrNull() ?: 1).coerceIn(1, 512)
        c.mode = req.query["mode"]?.take(12) ?: "solid"
        // A reload replaces the old connection of the same browser.
        clients.put(id, c)?.let { old -> old.alive = false; runCatching { old.socket.close() } }
        sock.soTimeout = 0
        val slot = slots.getOrPut(id) { Slot() }
        var sent = -1L
        var lastWrite = 0L
        val frameNanos = 1_000_000_000L / MAX_FPS
        var px = ByteArray(c.pixels * 3)
        val enc = Base64.getEncoder()
        try {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\n" +
                "Connection: keep-alive\r\nAccess-Control-Allow-Origin: *\r\nX-Accel-Buffering: no\r\n\r\n").toByteArray())
            out.write("retry: 1000\nevent: hello\ndata: {\"id\":\"$id\",\"name\":\"${name.replace("\"", "")}\"}\n\n".toByteArray())
            out.flush()
            while (running && c.alive) {
                var frame: String? = null
                synchronized(slot) {
                    // Wait for a new frame (publish() wakes us), at most 250 ms.
                    if (slot.version == sent) (slot as Object).wait(250)
                    if (slot.version != sent && slot.pixels > 0) {
                        sent = slot.version
                        if (px.size != c.pixels * 3) px = ByteArray(c.pixels * 3)
                        resampleRgb(slot.rgb, slot.pixels, px, c.pixels)
                        frame = enc.encodeToString(px)
                    }
                }
                val now = System.nanoTime()
                val f = frame
                if (f != null) {
                    c.writingSince = now
                    out.write("data: $f\n\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    c.writingSince = 0L
                    lastWrite = now
                    // At most MAX_FPS per browser: a burst of frames collapses into the newest.
                    val rest = frameNanos - (System.nanoTime() - now)
                    if (rest > 0) Thread.sleep(rest / 1_000_000L, (rest % 1_000_000L).toInt())
                    continue
                }
                if (now - lastWrite > 5_000_000_000L) {
                    // Keep-alive while the show is quiet, so the page knows the stream is still open.
                    c.writingSince = now
                    out.write("event: ping\ndata: 1\n\n".toByteArray()); out.flush()
                    c.writingSince = 0L
                    lastWrite = now
                }
            }
        } catch (_: Exception) {
        } finally {
            c.alive = false
            clients.remove(id, c)
            runCatching { sock.close() }
        }
    }

    private fun newId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
}
