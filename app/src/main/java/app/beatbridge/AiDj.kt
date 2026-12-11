package app.beatbridge

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The experimental AI DJ.
 *
 *  1. Watches what the music app plays ([NowPlaying]) and how intense the music sounds.
 *  2. For every new song, picks a show style and palettes ([DjBrain] rules at once; Gemini Nano
 *     refines it when the phone has it and the app is open).
 *  3. Optionally lines up a next song and asks the music app to play it as the current one ends.
 *  4. Takes voice or typed commands ("more energy", "make it blue", "play Daft Punk", "skip").
 */
object AiDj : NowPlaying.Listener {
    interface Listener { fun onDjChanged() }

    var listener: Listener? = null
    var decision: DjDecision? = null; private set
    var log = ArrayDeque<String>(); private set
    /** Next song the DJ will ask for when the current one ends ("Artist - Title"). */
    var upNext: String? = null
    /** Whether the main screen is visible: Gemini Nano is refused in the background. */
    @Volatile var foreground = false

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var appCtx: Context? = null
    private val history = ArrayList<String>()
    private var energy = 0.5f
    private var beatRate = 0f
    private var lastFrameTime = 0L
    private var queuedFor: Track? = null
    private var running = false

    private val ticker = object : Runnable {
        override fun run() {
            sample()
            maybePlayNext()
            main.postDelayed(this, 250)
        }
    }

    fun start(ctx: Context) {
        appCtx = ctx.applicationContext
        NowPlaying.listener = this
        NowPlaying.attach(ctx)
        if (!running) { running = true; main.post(ticker) }
        LocalAi.init(ctx)
        if (NanoAi.state == NanoAi.State.UNKNOWN) scope.launch { NanoAi.check(ctx); listener?.onDjChanged() }
        NowPlaying.track?.let { if (decision == null) onTrack(it, NowPlaying.playing) }
    }

    fun stop() {
        running = false
        main.removeCallbacks(ticker)
        if (NowPlaying.listener === this) NowPlaying.listener = null
    }

    /** Recent intensity, 0..1, from bass, highs and how often beats land. */
    private fun sample() {
        val f = AudioService.lastFrame ?: return
        if (f.timeNanos == lastFrameTime) return
        lastFrameTime = f.timeNanos
        val beats = AudioService.recentBeats().count { f.timeNanos - it < 4_000_000_000L } / 4f   // beats per second
        beatRate += (beats - beatRate) * 0.1f
        val now = (0.45f * f.bass + 0.2f * f.high + 0.35f * (beatRate / 2.5f).coerceAtMost(1f)).coerceIn(0f, 1f)
        energy += (now - energy) * 0.03f
    }

    override fun onTrack(track: Track?, playing: Boolean) {
        if (track == null || !Settings.aiDj) { listener?.onDjChanged(); return }
        if (track.label != history.lastOrNull()) {
            history += track.label
            if (history.size > 20) history.removeAt(0)
            if (upNext != null && queuedFor != null && queuedFor != track) upNext = null    // our pick (or another) started
            if (Settings.djFollowsSongs) retune(track)
        }
        listener?.onDjChanged()
    }

    /** Re-picks the look for [track]: rules now, then the on-device AI if allowed. */
    fun retune(track: Track? = NowPlaying.track, askAi: Boolean = true) {
        val t = track ?: return
        apply(DjBrain.forTrack(t, energy))
        // Gemini Nano only answers while the app is on screen; the backup model answers any time.
        if (askAi && DjAi.ready) scope.launch {
            val reply = DjAi.ask(DjBrain.prompt(t, energy, history.dropLast(1), bpm = AudioService.runner?.bpm ?: 0f))
            val d = reply?.let { DjBrain.parseAnswer(it) }
            if (d != null && NowPlaying.track == t) {
                apply(d)
                if (upNext == null) upNext = d.nextSongs.firstOrNull()
            } else if (reply != null) note("AI answer wasn't usable, kept the rules' pick")
        }
    }

    private fun apply(d: DjDecision) {
        decision = d
        Settings.showStyle = d.style
        Settings.djPalettes = d.palettes
        Settings.djEffects = d.effects
        if (!Settings.autoShow) d.palettes.firstOrNull()?.let { Settings.palette = Palettes.byName(it) }
        AudioService.runner?.requestNextScene()
        note("${if (d.fromAi) "AI" else "Rules"}: ${d.style.label}, ${d.palettes.joinToString(" / ")} (${d.reason})")
        appCtx?.let { Settings.save(it) }
        listener?.onDjChanged()
    }

    /** Fires the queued song a moment before the current one ends. */
    private fun maybePlayNext() {
        val next = upNext ?: return
        if (!Settings.djAutoQueue || !NowPlaying.playing) return
        val left = NowPlaying.remainingMs() ?: return
        val t = NowPlaying.track ?: return
        if (left in 0..2500 && queuedFor != t) {
            queuedFor = t
            playNow(next)
        }
    }

    fun playNow(query: String): Boolean {
        val ok = NowPlaying.playFromSearch(query)
        if (!ok) appCtx?.let { ctx -> runCatching { ctx.startActivity(NowPlaying.searchIntent(query)) }.onFailure { return false } }
        note("Asked the music app to play: $query")
        upNext = null
        return true
    }

    /** Runs a voice or typed command; returns what to tell the user. */
    fun command(text: String, ctx: Context, done: (String) -> Unit) {
        when (val c = DjBrain.parseCommand(text)) {
            is DjCommand.Unknown -> {
                if (!DjAi.ready) { done("Didn't catch that. Try \"more energy\", \"make it blue\" or \"play …\"."); return }
                // Let the model translate free speech into one of our commands.
                scope.launch {
                    val reply = DjAi.ask(
                        "Turn this request for a light show into ONE short command from this list, reply with the command only: " +
                            "more energy | calm | club | party | make it <colour> | strobe | no strobe | brighter | dimmer | next | flash | play <song> | skip.\n" +
                            "Request: \"$text\"", 20,
                    )
                    val c2 = reply?.let { DjBrain.parseCommand(it.lines().first()) }
                    if (c2 == null || c2 is DjCommand.Unknown) done("Didn't catch that.") else done(run(c2, ctx))
                }
            }
            else -> done(run(c, ctx))
        }
    }

    private fun run(c: DjCommand, ctx: Context): String {
        val r = AudioService.runner
        val msg = when (c) {
            is DjCommand.Style -> { Settings.autoShow = true; Settings.showStyle = c.style; r?.requestNextScene(); "${c.style.label} mode" }
            is DjCommand.Colours -> {
                Settings.djPalettes = c.palettes; Settings.palette = Palettes.byName(c.palettes.first()); r?.requestNextScene()
                "Colours: ${c.palettes.joinToString(" / ")}"
            }
            is DjCommand.UseEffect -> { Settings.autoShow = false; Settings.effect = c.effect; "Effect: ${c.effect.label}" }
            is DjCommand.Strobe -> { Settings.allowStrobe = c.on; if (c.on) r?.requestFlash(); if (c.on) "Strobes on" else "No more strobes" }
            is DjCommand.Brightness -> { Settings.brightness = (Settings.brightness + c.delta).coerceIn(0.1f, 1f); "Brightness ${(Settings.brightness * 100).toInt()}%" }
            is DjCommand.Play -> if (playNow(c.query)) "Playing \"${c.query}\"" else "No music app to ask. Open one first."
            DjCommand.Skip -> { NowPlaying.skip(); "Skipping" }
            DjCommand.NextScene -> { r?.requestNextScene(); "New look" }
            DjCommand.Flash -> { r?.requestFlash(); "Flash!" }
            DjCommand.AutoShow -> { Settings.autoShow = true; "Auto Show on" }
            DjCommand.StartShow -> "Tap Start on the Live tab to begin"   // capture needs the user's tap
            DjCommand.StopShow -> { ctx.startService(Intent(ctx, AudioService::class.java).setAction(AudioService.ACTION_STOP)); "Show stopped" }
            is DjCommand.Unknown -> "Didn't catch that."
        }
        Settings.save(ctx)
        note("You: ${c.javaClass.simpleName} → $msg")
        return msg
    }

    private fun note(s: String) {
        log.addFirst(s)
        while (log.size > 8) log.removeLast()
    }
}
