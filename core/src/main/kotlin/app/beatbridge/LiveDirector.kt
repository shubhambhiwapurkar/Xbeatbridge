package app.beatbridge

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Live mode's light jockey. Every frame it turns the music into signals the renderers read
 * directly (drum envelopes, bass, energy, the beat clock, the note being played), so the
 * lights follow the sound with no scene in between. On top of that it makes moves the way a
 * person at a lighting desk would: small ones on bars, a mutation of the look every phrase,
 * and a new look for every section (builds speed up and tighten, the breath before the drop
 * goes dark, drops hit with a hard cut and a burst, breakdowns go wide and slow).
 *
 * Looks are bred by [GenomeFactory] with a novelty memory, so they don't repeat. Every move
 * goes to the [Brain] with its reason.
 *
 * One director feeds any number of [LiveRenderer]s (one per light), which is what keeps a room
 * of lights moving as one show: the same look, the same hits, with per-light slots for
 * call-and-response, chases and offsets.
 */
class LiveDirector(private val brain: Brain? = null, seed: Long = System.nanoTime()) {
    private val rnd = java.util.Random(seed)
    val factory = GenomeFactory(rnd)

    // ---- settings (ShowRunner sets them each frame) ------------------------------------------
    var allowStrobe = true
    var preferredPalettes: List<String> = emptyList()
    var preferredEffects: List<String> = emptyList()
    /** Global speed (the Speed slider). */
    var speed = 1f
    /** How many lights share the show. */
    var devices = 1

    // ---- what the renderers read --------------------------------------------------------------
    /** Live signal values 0..1, indexed by [Signal.ordinal]. */
    val sig = FloatArray(Signal.entries.size)
    /** Hits so far per [Hit] (cumulative), and the strength of the latest one. */
    val hitCount = IntArray(Hit.entries.size)
    val hitStrength = FloatArray(Hit.entries.size)
    var genome: Genome = factory.create(Energy.GROOVE, false, false, true, -1, emptyList(), emptyList(), 1); private set
    /** Bumped whenever [genome] changes; renderers crossfade over [fadeSeconds]. */
    var version = 0; private set
    var fadeSeconds = 0f; private set
    /** Continuous beat count (fractional), locked to the tracker when it is confident. */
    var beatTime = 0.0; private set
    var time = 0f; private set
    /** Master level 0..1 (pre-drop dips, build-up chop). */
    var level = 1f; private set
    /** Speed multiplier from the show itself (builds speed up, breakdowns slow down) × [speed]. */
    var motion = 1f; private set
    /** Colour floor 0..1 under the look, per section (the wash lights of a stage). */
    var wash = 0.3f; private set
    /** White strobe 0..1 at [strobeHz] (drops, only when strobes are allowed). */
    var strobe = 0f; private set
    var strobeHz = 8f; private set
    /** Bumped for a white flash of [flashAmount] / a burst from the centre. */
    var flashVersion = 0; private set
    var flashAmount = 0f; private set
    var burstVersion = 0; private set
    /** Small moves the renderers apply on top of the genome: a hue drift and a direction flip. */
    var hueDrift = 0f; private set
    var flipMove = false; private set
    /** Colour of the note being played (smoothed), for [Tint.NOTES]. */
    val noteRgb = floatArrayOf(1f, 1f, 1f)

    var section = Section.INTRO; private set
    val label: String get() = "Live · ${section.label} — ${genome.title}"

    private var kickEnv = 0f; private var snareEnv = 0f; private var hatEnv = 0f
    private var silentFor = 0f
    private var heardSound = false
    private var lastChange = 0f
    private var beatsSinceMove = 0
    private var lastSnapshot = -1f
    private var sectionStart = 0f
    private var lastBeatTime = 0.0
    private var lastPitchName = ""

    private fun preferredSources(): List<Source> = preferredEffects.mapNotNull { n ->
        Effect.entries.firstOrNull { it.name.equals(n, true) }?.let { Genome.sourceFor(it) }
    }.distinct()

    private fun preferredPaletteList(): List<Palette> = preferredPalettes.mapNotNull { n -> Palettes.all.firstOrNull { it.name.equals(n, true) } }

    private fun energyFor(s: Section) = when (s) {
        Section.INTRO, Section.BREAKDOWN -> Energy.CALM
        Section.GROOVE, Section.BUILD -> Energy.GROOVE
        Section.PEAK, Section.DROP -> Energy.PEAK
    }

    private fun setGenome(g: Genome, fade: Float) {
        genome = g; version++; fadeSeconds = fade; lastChange = time; beatsSinceMove = 0
        hueDrift = 0f; flipMove = false
    }

    private fun breed(s: Section, keyClass: Int): Genome = factory.create(
        energyFor(s), build = s == Section.BUILD, drop = s == Section.DROP, allowStrobe = allowStrobe,
        keyClass = keyClass, preferredSources = preferredSources(), preferredPalettes = preferredPaletteList(), devices = devices,
    )

    /** Start over for a new song: new colours, fresh structure. [why] goes to the Brain. */
    fun newSong(why: String) {
        factory.newSong()
        brain?.log("New song", why, BrainEvent.Kind.SECTION)
        val g = breed(section, -1)
        setGenome(g, 1.5f)
        brain?.log("New look: ${g.title}", g.description, BrainEvent.Kind.LOOK)
    }

    /** The "Next scene" button. */
    fun forceNext() {
        val g = breed(section, -1)
        setGenome(g, 0.6f)
        brain?.log("New look: ${g.title}", "You asked for the next scene. ${g.description}", BrainEvent.Kind.LOOK)
    }

    /**
     * @param ears the Auto Show director, used for song structure (sections, phrases, the
     *   pre-drop dip, build-up chop and drop strobes); its own look picks are ignored here.
     * @param change what [ears] returned this frame.
     */
    fun update(f: AudioFrame, dt: Float, ears: ShowDirector, change: SceneChange?) {
        time += dt

        // ---- signals ------------------------------------------------------------------------
        kickEnv = max(kickEnv * exp(-dt / 0.12f), f.kick)
        snareEnv = max(snareEnv * exp(-dt / 0.15f), f.snare)
        hatEnv = max(hatEnv * exp(-dt / 0.06f), f.hat)
        val confident = f.tempoConfidence >= BeatTracker.CONFIDENT && f.bpm > 0f
        val bps = if (confident) f.bpm / 60f else 2f
        beatTime += dt * bps
        if (confident) {
            // Pull the clock onto the tracker's phase.
            var d = f.beatPhase - (beatTime - floor(beatTime)).toFloat()
            if (d > 0.5f) d -= 1f; if (d < -0.5f) d += 1f
            beatTime += d * 0.15f
        }
        val phase = (beatTime - floor(beatTime)).toFloat()
        val barPos = ((f.beatInBar + phase) / 4f).coerceIn(0f, 1f)
        sig[Signal.KICK.ordinal] = kickEnv
        sig[Signal.SNARE.ordinal] = snareEnv
        sig[Signal.HAT.ordinal] = hatEnv
        sig[Signal.BASS.ordinal] = f.bass
        sig[Signal.MID.ordinal] = f.mid
        sig[Signal.HIGH.ordinal] = f.high
        sig[Signal.ENERGY.ordinal] = (f.volumeSmooth / 255f).coerceIn(0f, 1f)
        sig[Signal.BRIGHT.ordinal] = f.brightness
        sig[Signal.BEAT.ordinal] = (1f - phase).let { it * it }
        sig[Signal.BAR.ordinal] = 1f - barPos
        sig[Signal.LFO.ordinal] = 0.5f + 0.5f * sin((2 * PI * beatTime / 16.0).toFloat())

        if (f.kick > 0f) { hitCount[Hit.KICK.ordinal]++; hitStrength[Hit.KICK.ordinal] = f.kick }
        if (f.snare > 0f) { hitCount[Hit.SNARE.ordinal]++; hitStrength[Hit.SNARE.ordinal] = f.snare }
        if (f.hat > 0f) { hitCount[Hit.HAT.ordinal]++; hitStrength[Hit.HAT.ordinal] = f.hat }
        if (f.beat) { hitCount[Hit.BEAT.ordinal]++; hitStrength[Hit.BEAT.ordinal] = 0.6f + 0.4f * kickEnv }
        if (f.impact > 0f) { hitCount[Hit.ONSET.ordinal]++; hitStrength[Hit.ONSET.ordinal] = f.impact }

        // The note being played → colour (circle of fifths), smoothed so it glides.
        if (f.pitchClass >= 0) {
            val c = LivePalette.hsv(LivePalette.noteHue(f.pitchClass), 1f, 1f)
            val a = min(1f, dt / 0.25f)
            for (i in 0..2) noteRgb[i] += (c[i] - noteRgb[i]) * a
        }

        // ---- a new song: sound after a couple of seconds of silence ---------------------------
        if (f.volumeRaw < 2f) silentFor += dt
        else {
            if (heardSound && silentFor > 2.5f) newSong("Sound came back after ${"%.0f".format(silentFor)} s of silence")
            silentFor = 0f; heardSound = true
        }

        // ---- structure: sections, phrases and moves --------------------------------------------
        if (ears.section != section) {
            val prev = section
            section = ears.section
            sectionStart = time
            onSection(prev, f.keyClass)
        } else if (change != null && !change.variation) {
            phraseMove(f.keyClass, change.reason)
        } else if (f.beat) {
            beatsSinceMove++
            // A small move every 4 bars inside a phrase; a mutation if nothing changed for 8 bars.
            if (beatsSinceMove >= 32) phraseMove(f.keyClass, "8 bars without a change")
            else if (beatsSinceMove % 16 == 0 && f.beatInBar == 0 && section != Section.BUILD && section != Section.DROP) smallMove()
        }

        // ---- dynamics ---------------------------------------------------------------------------
        val inSection = time - sectionStart
        motion = speed * when (section) {
            Section.BUILD -> 1f + min(1f, inSection / 16f) * 0.9f
            Section.BREAKDOWN -> 0.6f
            Section.DROP, Section.PEAK -> 1.25f
            else -> 1f
        }
        // Build-up chop: the lights blink in step with the beat, faster as the build goes on.
        val chopOn = ears.chop > 0.01f && ((beatTime * ears.chopRate) - floor(beatTime * ears.chopRate)) > 0.5
        level = ears.dim * if (chopOn) 1f - ears.chop else 1f
        val washTarget = when (section) {
            Section.INTRO -> 0.36f; Section.BREAKDOWN -> 0.4f; Section.BUILD -> 0.3f + 0.14f * min(1f, inSection / 16f)
            Section.GROOVE -> 0.36f; Section.PEAK -> 0.3f; Section.DROP -> 0.26f
        }
        wash += (washTarget - wash) * min(1f, dt / 0.5f)
        strobe = if (allowStrobe) ears.strobe else 0f
        strobeHz = ears.strobeHz
        lastBeatTime = beatTime

        if (time - lastSnapshot >= 0.1f) { lastSnapshot = time; snapshot(f) }
    }

    private fun onSection(prev: Section, keyClass: Int) {
        val reason = when (section) {
            Section.DROP -> "The bass came back hard after the ${if (prev == Section.BUILD) "build" else prev.label.lowercase()}"
            Section.BUILD -> "Snare rolls and the sound getting brighter: a drop is coming"
            Section.BREAKDOWN -> "The kick dropped out and the energy fell"
            Section.PEAK -> "The energy is at its highest"
            Section.GROOVE -> if (prev == Section.DROP || prev == Section.PEAK) "Settled back into the groove" else "A steady beat"
            Section.INTRO -> "Listening"
        }
        brain?.log(section.label.removeSuffix("!"), reason, BrainEvent.Kind.SECTION)
        val g = breed(section, keyClass)
        val fade = when (section) {
            Section.DROP -> 0f
            Section.BREAKDOWN -> 3f
            Section.BUILD -> 1f
            else -> (60f / 120f) * 2f
        }
        setGenome(g, fade)
        val how = when (section) {
            Section.DROP -> "Hard cut on the drop" + (if (allowStrobe) " with a white flash" else "") + ". "
            Section.BUILD -> "Speeding up as the build rises. "
            Section.BREAKDOWN -> "Going wide and slow for the breakdown. "
            else -> ""
        }
        brain?.log("New look: ${g.title}", how + g.description, BrainEvent.Kind.LOOK)
        if (section == Section.DROP) {
            burstVersion++
            if (allowStrobe) { flashAmount = 1f; flashVersion++ }
            else { flashAmount = 0.5f; flashVersion++ }
        }
    }

    private fun phraseMove(keyClass: Int, why: String) {
        if (time - lastChange < 4f) return
        if (rnd.nextFloat() < 0.35f) {
            val g = breed(section, keyClass)
            setGenome(g, 1.5f)
            brain?.log("New look: ${g.title}", "$why. ${g.description}", BrainEvent.Kind.LOOK)
        } else {
            val (g, what) = factory.mutate(genome, allowStrobe, keyClass, preferredPaletteList(), devices)
            setGenome(g, 1f)
            brain?.log(what.replaceFirstChar { it.uppercase() }, "$why. Now: ${g.description}", BrainEvent.Kind.MOVE)
        }
    }

    private fun smallMove() {
        if (rnd.nextBoolean()) {
            flipMove = !flipMove
            brain?.log("Flipped the direction", "A new 4-bar line", BrainEvent.Kind.MOVE)
        } else {
            hueDrift += 0.06f + rnd.nextFloat() * 0.08f
            brain?.log("Shifted the colours", "A new 4-bar line", BrainEvent.Kind.MOVE)
        }
    }

    private fun snapshot(f: AudioFrame) {
        val b = brain ?: return
        val pitch = if (f.pitchClass >= 0) AudioFrame.NOTE_NAMES[f.pitchClass] else ""
        val key = if (f.keyClass >= 0) "${AudioFrame.NOTE_NAMES[f.keyClass]} centre" + if (pitch.isNotEmpty()) ", playing $pitch" else "" else pitch
        if (pitch.isNotEmpty()) lastPitchName = pitch
        val mods = ArrayList<Pair<String, Float>>()
        for (l in genome.layers) for (m in l.mods) mods += "${m.signal.label.removePrefix("the ")} → ${l.source.label.lowercase()} ${m.param.label}" to sig[m.signal.ordinal]
        b.snapshot = BrainSnapshot(
            bpm = f.bpm, tempoConfidence = f.tempoConfidence, section = section.label.removeSuffix("!"),
            energy = sig[Signal.ENERGY.ordinal], kick = kickEnv, snare = snareEnv, hat = hatEnv, key = key,
            mel = f.mel.copyOf(), chroma = f.chroma.copyOf(), look = genome.description,
            layers = genome.layers.map { it.line() }, modulations = mods,
        )
    }
}
