package app.beatbridge.desktop

import app.beatbridge.DjBrain
import app.beatbridge.DjCommand
import app.beatbridge.DjDecision
import app.beatbridge.MiniJson
import app.beatbridge.Effect
import app.beatbridge.Palettes
import app.beatbridge.Section
import app.beatbridge.Track
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.Writer
import java.net.URI
import java.net.URLEncoder

/**
 * The AI DJ on Windows (experimental). Reads what Windows is playing through the media session
 * API (nowplaying.ps1: Spotify, Chrome/Edge tabs, Windows Media Player…), picks a show style and
 * palettes for each song with [DjBrain], and takes typed commands from the app or phone remote.
 *
 * There is no on-device language model here yet (the phone app uses Gemini Nano); the rules
 * are the same, and a local model via ONNX/DirectML is on the roadmap.
 *
 * Live DJ: the song's pick is only the starting point. [liveLoop] follows Auto Show's idea of
 * where the song is (groove, breakdown, build-up, drop, peak) and re-picks colours and effects
 * for each part with [DjBrain.forSection], plus a refresh every ~35 s, so the look keeps moving.
 */
object DesktopDj {
    val track = MutableStateFlow<Track?>(null)
    val decision = MutableStateFlow<DjDecision?>(null)
    val reply = MutableStateFlow("")
    val available = MutableStateFlow<Boolean?>(null)   // null = still checking
    /** The live DJ's current pick for this part of the song (null until the first section). */
    val live = MutableStateFlow<DjDecision?>(null)
    val liveSection = MutableStateFlow<Section?>(null)
    /** One readable line, e.g. "Live · Build-up: Ice / Neon · Strobe chase + Comets". */
    val liveLine = MutableStateFlow("")

    private var process: Process? = null
    private var stdin: Writer? = null
    @Volatile private var energy = 0.5f
    private var lastLabel = ""
    @Volatile private var base: DjDecision? = null
    @Volatile private var lastLiveMs = 0L
    @Volatile private var holdUntilMs = 0L
    private var liveTurn = 0
    private var sceneAtMs = 0L
    private var sceneFor: Section? = null

    private val isWindows = System.getProperty("os.name").lowercase().contains("win")

    fun start() {
        if (!isWindows) { available.value = false; return }
        Thread(::watchLoop, "bb-dj").apply { isDaemon = true; start() }
        Thread(::energyLoop, "bb-dj-energy").apply { isDaemon = true; start() }
        Thread(::liveLoop, "bb-dj-live").apply { isDaemon = true; start() }
    }

    fun stop() { runCatching { stdin?.close(); process?.destroy() } }

    private fun watchLoop() {
        var failures = 0
        while (failures < 5) {
            val ok = runCatching { runScript() }.getOrDefault(false)
            if (!ok) failures++
            Thread.sleep(if (ok) 1000L else 10_000L)
        }
        available.value = false
    }

    /** Runs nowplaying.ps1 until it exits; true if it produced at least one good line. */
    private fun runScript(): Boolean {
        val script = File(DesktopConfig.dir, "bin/nowplaying.ps1")
        val text = javaClass.getResourceAsStream("/nowplaying.ps1")?.use { it.readBytes() } ?: return false
        script.parentFile.mkdirs()
        if (!script.exists() || !script.readBytes().contentEquals(text)) script.writeBytes(text)
        val p = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", script.absolutePath)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process = p
        stdin = p.outputStream.bufferedWriter()
        var good = false
        p.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (raw in lines) {
                val line = raw.trimStart('﻿').trim()
                if (!line.startsWith("{")) continue
                val m = runCatching { MiniJson.parse(line) as? Map<*, *> }.getOrNull() ?: continue
                if (m["error"] != null && m["title"] == null) { available.value = false; return false }
                good = true
                available.value = true
                val title = m["title"]?.toString().orEmpty()
                val t = if (title.isBlank()) null else Track(title, m["artist"]?.toString().orEmpty(), m["album"]?.toString().orEmpty(), appName(m["app"]?.toString().orEmpty()))
                track.value = t
                if (t != null && t.label != lastLabel && m["playing"] == true) {
                    lastLabel = t.label
                    if (DesktopConfig.aiDj && DesktopConfig.djFollowsSongs) apply(DjBrain.forTrack(t, energy))
                }
            }
        }
        return good
    }

    /** Turns "Spotify.exe" / "SpotifyAB.SpotifyMusic_zpdnekdrzrea0!Spotify" / "Chrome" into a readable name. */
    private fun appName(id: String): String {
        val s = id.substringAfterLast('!').substringBefore('_').removeSuffix(".exe").substringAfterLast('.')
        return when {
            id.contains("spotify", true) -> "Spotify"
            id.contains("chrome", true) -> "Chrome"
            id.contains("msedge", true) -> "Edge"
            id.contains("firefox", true) -> "Firefox"
            else -> s
        }
    }

    /** Recent intensity 0..1 from the live analysis (bass, highs, beat density). */
    private fun energyLoop() {
        var beatRate = 0f
        while (true) {
            Thread.sleep(250)
            val f = DesktopShow.live.value?.frame ?: continue
            beatRate += ((if (f.beat) 4f else 0f) - beatRate) * 0.05f
            val now = (0.45f * f.bass + 0.2f * f.high + 0.35f * (beatRate / 2.5f).coerceAtMost(1f)).coerceIn(0f, 1f)
            energy += (now - energy) * 0.03f
        }
    }

    private fun now() = System.nanoTime() / 1_000_000

    private fun liveLoop() {
        while (true) {
            Thread.sleep(500)
            runCatching { liveTick() }
        }
    }

    /** Same rules as the phone: re-pick on each section change (debounced) and every ~35 s. */
    private fun liveTick() {
        if (!DesktopConfig.aiDj || !DesktopConfig.autoShow) return
        val now = now()
        if (now < holdUntilMs) return
        val r = DesktopShow.runner ?: return
        val b = base ?: return
        val sec = r.director.section
        if (sceneAtMs in 1..now) {
            sceneAtMs = 0L
            if (sec == sceneFor) r.requestNextScene()
        }
        val changed = sec != liveSection.value && sec != Section.INTRO && now - lastLiveMs > 4_000
        val timer = now - lastLiveMs > 35_000 && sec != Section.INTRO
        if (!changed && !timer) return
        liveSection.value = sec
        lastLiveMs = now
        liveTurn++
        val d = DjBrain.forSection(b, sec, energy, r.bpm, liveTurn)
        live.value = d
        DesktopConfig.showStyle = d.style
        DesktopConfig.djPalettes = d.palettes
        DesktopConfig.djEffects = d.effects
        if (changed) {
            // Auto Show's own cut lands first (drops keep their impact), the DJ's look follows.
            val delay = when (sec) { Section.DROP -> 8_000L; Section.BUILD -> 0L; else -> 2_500L }
            if (delay > 0) { sceneAtMs = now + delay; sceneFor = sec }
        }
        val fx = d.effects.take(2).mapNotNull { n -> Effect.entries.firstOrNull { it.name == n }?.label }
        liveLine.value = "Live · ${sec.label}: ${d.palettes.joinToString(" / ")} · ${fx.joinToString(" + ")}"
        brainLog("DJ for the ${sec.label.lowercase()}: ${d.palettes.joinToString(" / ")}" + (if (fx.isNotEmpty()) ", favouring ${fx.joinToString(" + ")}" else ""),
            if (changed) "The song moved into a new part" else "Fresh look after a while in the same part")
        DesktopConfig.save(); RemoteServer.changes.value++
    }

    /** A typed colour or style command wins: the live DJ waits 90 s. */
    private fun holdLive() { holdUntilMs = now() + 90_000; lastLiveMs = holdUntilMs }

    fun retune() { track.value?.let { apply(DjBrain.forTrack(it, energy)) } }

    fun setEnabled(on: Boolean) {
        DesktopConfig.aiDj = on
        if (on) { DesktopConfig.autoShow = true; retune() } else {
            DesktopConfig.djPalettes = emptyList(); DesktopConfig.djEffects = emptyList(); decision.value = null
            base = null; live.value = null; liveSection.value = null; liveLine.value = ""
        }
        DesktopConfig.save(); RemoteServer.changes.value++
    }

    private fun apply(d: DjDecision) {
        decision.value = d
        base = d
        live.value = null; liveSection.value = null; liveLine.value = ""
        lastLiveMs = now(); sceneAtMs = 0L
        DesktopConfig.showStyle = d.style
        DesktopConfig.djPalettes = d.palettes
        DesktopConfig.djEffects = d.effects
        if (!DesktopConfig.autoShow) d.palettes.firstOrNull()?.let { DesktopConfig.palette = Palettes.byName(it) }
        DesktopShow.runner?.requestNextScene()
        brainLog("${if (d.fromAi) "AI DJ" else "DJ rules"}: ${d.style.label} style, ${d.palettes.joinToString(" / ")}", d.reason)
        DesktopConfig.save(); RemoteServer.changes.value++
    }

    /** Runs a typed command ("more energy", "make it blue", "skip", "play …"). Returns the reply. */
    fun command(text: String): String {
        val r = DesktopShow.runner
        val cfg = DesktopConfig
        val msg = when (val c = DjBrain.parseCommand(text)) {
            is DjCommand.Style -> { holdLive(); cfg.autoShow = true; cfg.showStyle = c.style; r?.requestNextScene(); "${c.style.label} mode" }
            is DjCommand.Colours -> { holdLive(); cfg.djPalettes = c.palettes; cfg.palette = Palettes.byName(c.palettes.first()); r?.requestNextScene(); "Colours: ${c.palettes.joinToString(" / ")}" }
            is DjCommand.UseEffect -> { cfg.autoShow = false; cfg.effect = c.effect; "Effect: ${c.effect.label}" }
            is DjCommand.Strobe -> { cfg.allowStrobe = c.on; if (c.on) "Strobes on" else "No more strobes" }
            is DjCommand.Brightness -> { cfg.brightness = (cfg.brightness + c.delta).coerceIn(0.1f, 1f); "Brightness ${(cfg.brightness * 100).toInt()}%" }
            is DjCommand.Play -> play(c.query)
            DjCommand.Skip -> if (send("skip")) "Skipping" else "No music app to skip"
            DjCommand.NextScene -> { r?.requestNextScene(); "New look" }
            DjCommand.Flash -> { r?.requestFlash(); "Flash!" }
            DjCommand.AutoShow -> { cfg.autoShow = true; "Auto Show on" }
            DjCommand.StartShow -> { DesktopShow.start(); "Show started" }
            DjCommand.StopShow -> { DesktopShow.stop(); "Show stopped" }
            is DjCommand.Unknown -> "Didn't catch that. Try \"more energy\", \"make it blue\", \"no strobes\" or \"play …\"."
        }
        cfg.save(); RemoteServer.changes.value++
        reply.value = msg
        if (text.isNotBlank()) brainLog("You asked: “${text.trim()}”", msg)
        return msg
    }

    /** Shows the DJ's thinking in the Brain panel (only while the show runs). */
    private fun brainLog(text: String, reason: String) = DesktopShow.runner?.brain?.log(text, reason, app.beatbridge.BrainEvent.Kind.DJ)

    private fun send(cmd: String): Boolean = runCatching { stdin!!.apply { write(cmd + "\n"); flush() } }.isSuccess

    /** Opens a search for [query] in Spotify if installed, else YouTube Music in the browser. */
    private fun play(query: String): String {
        val q = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val desk = runCatching { java.awt.Desktop.getDesktop() }.getOrNull() ?: return "Can't open apps from here"
        return if (runCatching { desk.browse(URI("spotify:search:$q")) }.isSuccess) "Searching Spotify for \"$query\""
        else if (runCatching { desk.browse(URI("https://music.youtube.com/search?q=$q")) }.isSuccess) "Searching YouTube Music for \"$query\""
        else "Couldn't open a music app"
    }
}
