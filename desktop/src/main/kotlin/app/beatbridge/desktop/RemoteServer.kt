package app.beatbridge.desktop

import app.beatbridge.Effect
import app.beatbridge.BrainApi
import app.beatbridge.MiniJson
import app.beatbridge.Palettes
import app.beatbridge.ShowStyle
import app.beatbridge.Trait
import app.beatbridge.traits
import app.beatbridge.ZoneLayout
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.Executors

/**
 * The phone remote: serves the web remote (resources/web/index.html) and a small JSON API on
 * the LAN. Any phone browser works (scan the QR code); the Android app finds it via mDNS.
 *
 *  GET  /api/state            show state, config, devices, effects, palettes, styles
 *  POST /api/config  {..}     change any config keys (same keys as ShowConfig.toMap)
 *  POST /api/action  {action} start | stop | shuffle | flash | next
 *  POST /api/device  {host, enabled}
 *  GET  /api/live             bands, beat, volume, rgb (base64, ≤64 px), scene
 *  GET  /api/brain            what the show is doing and its last 20 decisions, newest first
 */
object RemoteServer {
    @Volatile var port = 0
        private set
    /** Bumped when a remote changes something, so the desktop UI recomposes. */
    val changes = MutableStateFlow(0)
    /** Bumped when a second copy of the app asks this one to show its window. */
    val showRequests = MutableStateFlow(0)
    private var server: HttpServer? = null

    fun start() {
        val wanted = DesktopConfig.remotePort
        for (p in listOf(wanted, wanted + 1, wanted + 2, 0)) {
            val s = runCatching { HttpServer.create(InetSocketAddress(p), 0) }.getOrNull() ?: continue
            s.executor = Executors.newFixedThreadPool(4) { r -> Thread(r, "bb-remote").apply { isDaemon = true } }
            s.createContext("/") { ex -> handle(ex) }
            s.start()
            server = s
            port = s.address.port
            return
        }
    }

    fun url(): String? = Network.lanAddress()?.let { "http://${it.hostAddress}:$port/" }

    fun stop() { server?.stop(0) }

    private fun handle(ex: HttpExchange) {
        try {
            val path = ex.requestURI.path
            val body = if (ex.requestMethod == "POST") ex.requestBody.readBytes().toString(Charsets.UTF_8) else ""
            fun json(): Map<String, Any?> = (runCatching { MiniJson.parse(body) }.getOrNull() as? Map<*, *>)
                ?.mapKeys { it.key.toString() } ?: emptyMap()
            when (path) {
                "/", "/index.html" -> {
                    val page = javaClass.getResourceAsStream("/web/index.html")?.use { it.readBytes() } ?: "BeatBridge".toByteArray()
                    send(ex, 200, "text/html; charset=utf-8", page)
                }
                "/api/state" -> sendJson(ex, state())
                "/api/live" -> sendJson(ex, live())
                "/api/brain" -> sendJson(ex, brainJson())
                "/api/config" -> {
                    DesktopConfig.applyMap(json()); DesktopConfig.save(); changes.value++
                    sendJson(ex, state())
                }
                "/api/action" -> {
                    when (json()["action"]?.toString()) {
                        "start" -> DesktopShow.start()
                        "stop" -> DesktopShow.stop()
                        "shuffle" -> { DesktopShow.runner?.shuffle() ?: shuffleConfig(); DesktopConfig.autoShow = false; DesktopConfig.save() }
                        "flash" -> DesktopShow.runner?.requestFlash()
                        "next" -> DesktopShow.runner?.requestNextScene()
                        "show" -> showRequests.value++
                    }
                    changes.value++
                    sendJson(ex, state())
                }
                "/api/command" -> {
                    // Free-text command for the DJ: {"text": "make it blue"} → {"reply": "...", state...}
                    val reply = DesktopDj.command(json()["text"]?.toString().orEmpty())
                    sendJson(ex, state() + ("reply" to reply))
                }
                "/api/dj" -> {
                    json()["enabled"]?.let { DesktopDj.setEnabled(it == true) }
                    sendJson(ex, state())
                }
                "/api/device" -> {
                    val m = json()
                    DesktopConfig.devices.firstOrNull { it.host == m["host"]?.toString() }?.let { d ->
                        m["enabled"]?.let { d.enabled = it == true }
                    }
                    DesktopConfig.save(); Network.devicesVersion.value++
                    sendJson(ex, state())
                }
                else -> send(ex, 404, "text/plain", "Not found".toByteArray())
            }
        } catch (e: Exception) {
            runCatching { send(ex, 500, "text/plain", (e.message ?: "error").toByteArray()) }
        } finally {
            ex.close()
        }
    }

    private fun shuffleConfig() {
        DesktopConfig.effect = Effect.entries.filter { Trait.GAME !in it.traits }.random()
        DesktopConfig.palette = Palettes.all.random()
    }

    private fun hex(argb: Int) = String.format("#%06X", argb and 0xFFFFFF)

    fun state(): Map<String, Any?> {
        val l = DesktopShow.live.value
        return linkedMapOf(
            "running" to DesktopShow.running.value,
            "scene" to (l?.scene ?: ""),
            "section" to (DesktopShow.runner?.director?.section?.label ?: ""),
            "version" to "3.3",
            "status" to DesktopShow.status.value,
            "config" to DesktopConfig.toMap(),
            "devices" to DesktopConfig.devicesToList(),
            "effects" to Effect.entries.map { mapOf("id" to it.name, "label" to it.label, "blurb" to it.blurb, "energy" to it.energy.name) },
            "palettes" to Palettes.all.map { p -> mapOf("name" to p.name, "colors" to p.argb.map { hex(it) }) },
            "styles" to ShowStyle.entries.map { mapOf("id" to it.name, "label" to it.label, "blurb" to it.blurb) },
            "layouts" to ZoneLayout.entries.map { mapOf("id" to it.name, "label" to it.label, "blurb" to it.blurb, "split" to it.split, "minLeds" to it.minLeds) },
            "gameLabel" to (DesktopShow.runner?.gameLabel ?: ""),
            "bpm" to (l?.frame?.let { f -> if (f.tempoConfidence >= app.beatbridge.BeatTracker.CONFIDENT && f.bpm > 0f) Math.round(f.bpm) else 0 } ?: 0),
            "dj" to mapOf(
                "enabled" to DesktopConfig.aiDj,
                "track" to DesktopDj.track.value?.let { mapOf("title" to it.title, "artist" to it.artist, "app" to it.app) },
                "decision" to DesktopDj.decision.value?.let { mapOf("style" to it.style.name, "palettes" to it.palettes, "reason" to it.reason) },
                "reply" to DesktopDj.reply.value,
            ),
        )
    }

    private fun live(): Map<String, Any?> {
        val l = DesktopShow.live.value ?: return mapOf("bands" to List(16) { 0 }, "beat" to false, "volume" to 0, "rgb" to "", "scene" to "")
        val rgb = l.rgb
        val b64 = if (rgb == null) "" else {
            // downsample to at most 64 pixels
            val n = rgb.size / 3
            val m = minOf(64, n)
            val out = ByteArray(m * 3)
            for (k in 0 until m) { val i = k * n / m; out[k * 3] = rgb[i * 3]; out[k * 3 + 1] = rgb[i * 3 + 1]; out[k * 3 + 2] = rgb[i * 3 + 2] }
            Base64.getEncoder().encodeToString(out)
        }
        return mapOf("bands" to l.frame.bands.toList(), "beat" to l.frame.beat, "volume" to l.frame.volumeSmooth.toInt(), "rgb" to b64, "scene" to l.scene, "gameLabel" to (DesktopShow.runner?.gameLabel ?: ""))
    }

    private fun brainJson(): Map<String, Any?> = BrainApi.json(DesktopShow.runner?.brain, DesktopShow.live.value?.scene.orEmpty(),
        DesktopShow.runner?.director?.section?.label.orEmpty())

    private fun sendJson(ex: HttpExchange, v: Any?) = send(ex, 200, "application/json; charset=utf-8", MiniJson.stringify(v).toByteArray())

    private fun send(ex: HttpExchange, code: Int, type: String, data: ByteArray) {
        ex.responseHeaders.add("Content-Type", type)
        ex.responseHeaders.add("Access-Control-Allow-Origin", "*")
        ex.responseHeaders.add("Cache-Control", "no-store")
        ex.sendResponseHeaders(code, data.size.toLong())
        ex.responseBody.use { it.write(data) }
    }
}
