package app.beatbridge

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class ShowStyle(
    val label: String,
    val blurb: String,
    val phraseBeats: Int,      // switch scenes every this many beats
    val strobes: Boolean,      // strobe during build-ups
    val flashes: Boolean,      // white flash on drops
    val palettes: List<String>,
    val dropPalettes: List<String>,
) {
    CONCERT(
        "Concert", "Big moments: build-ups, drops, strobes", 32, true, true,
        Palettes.all.map { it.name } - "Warm white",
        listOf("Neon", "Cyberpunk", "Party", "Fire", "Ice", "Blood moon", "Toxic"),
    ),
    CLUB(
        "Club", "Fast cuts and hard strobes", 16, true, true,
        listOf("Neon", "Cyberpunk", "Party", "Fire", "Ice", "Toxic", "Blood moon", "Vaporwave", "Deep sea"),
        listOf("Neon", "Ice", "Toxic", "Blood moon", "Cyberpunk"),
    ),
    PARTY(
        "Party", "Colourful and bouncy, no strobe", 16, false, true,
        listOf("Rainbow", "Party", "Candy", "Sunset", "Vaporwave", "Aurora", "Gold", "Neon"),
        listOf("Rainbow", "Party", "Candy", "Neon"),
    ),
    CHILL(
        "Chill", "Slow fades and calm colours", 64, false, false,
        listOf("Ocean", "Aurora", "Deep sea", "Lava", "Warm white", "Forest", "Ice", "Sunset", "Vaporwave"),
        listOf("Aurora", "Ocean", "Sunset"),
    ),
}

enum class Section(val label: String) {
    INTRO("Warming up"), GROOVE("Groove"), PEAK("Peak"), BREAKDOWN("Breakdown"), BUILD("Build-up"), DROP("Drop!"),
}

class SceneChange(
    val effect: Effect,
    val palette: Palette,
    val fadeSeconds: Float,
    val energy: Energy,
    val flash: Float,
    val reason: String,
    /** The full look (zones, second effect). Defaults to [effect] on the whole strip. */
    val look: Look = Look.single(effect, palette),
    /** Drum layer to run on top; null = keep the current one. */
    val accent: Accent? = null,
    /** Fire a colour burst from the centre (drops). */
    val burst: Boolean = false,
    /** A small change inside a phrase (palette, accent, zones) rather than a new scene. */
    val variation: Boolean = false,
)

/**
 * Auto Show: listens to how the song develops and runs the lights like a concert lighting
 * operator.
 *
 *  - Hears the song's character: how much bass, how busy the kick, snare and hi-hats are,
 *    whether it is melodic or percussive, how bright it sounds and whether the tempo is steady.
 *    Effects are scored against that (an effect that reacts to hi-hats for a hi-hat heavy
 *    track, a smooth flowing one when there are no drums) instead of picked at random.
 *  - Recognises sections: breakdowns (bass and kick gone), build-ups (rising loudness or
 *    brightness, snare rolls, no bass), the silent gap before a drop, and the drop itself.
 *  - Changes scenes on musical phrases (every 16/32/64 beats, on the downbeat once the tempo
 *    is locked) and adds small variations every few bars (palette, zone roles, accent).
 *  - On long strips it splits the strip into zones running two contrasting effects.
 *  - Build-ups ramp a strobe (when allowed), chop the zones faster and faster and speed up;
 *    the lights black out in the gap before the drop; the drop cuts hard to the hottest look
 *    with a flash and a colour burst.
 */
class ShowDirector(seed: Long = System.nanoTime()) {
    var style = ShowStyle.CONCERT
    var allowStrobe = true
    /** Palettes the AI DJ picked for the current song; preferred over the style's own list when set. */
    var preferredPalettes: List<String> = emptyList()

    var section = Section.INTRO
        private set
    /** Overlay and speed requests for the light engine. */
    var strobe = 0f; private set
    var strobeHz = 8f; private set
    var speed = 1f; private set
    var beatsPerSecond = 2f; private set
    /** Build-up "chop": 0 = off, 1 = zones blink fully; [chopRate] = blinks per beat (1, 2, 4). */
    var chop = 0f; private set
    var chopRate = 2f; private set
    /** 0..1 master level the lights should fade to (1 = normal, ~0.05 = blackout before a drop). */
    var dim = 1f; private set
    /** Colour wash level for the light engine (see [LightEngine.wash]). */
    var wash = 0.3f; private set
    /** Effects the AI DJ prefers for this song (Effect names); favoured when picking scenes. */
    var preferredEffects: List<String> = emptyList()
    /** Whether Auto Show may split the strip into zones. */
    var allowZones = true

    private val rnd = java.util.Random(seed)

    // ---- what the song sounds like (all smoothed) ------------------------------------------
    private var fast = 0f
    private var mid = 0f
    private var slow = 0.3f
    private var bassAvg = 0f                     // ~1 s
    private var kickRate = 0f                    // hits per second over ~3 s
    private var snareRate = 0f
    private var hatRate = 0f
    private var kickSlow = 0f                    // ~16 s: did the song have a beat recently?
    private var hitRate = 0f                     // all drum hits per second (snare rolls are dense)
    private var sinceSnare = 10f                 // seconds since the last snare hit
    private var sinceGap = 10f                   // seconds since the music last went near-silent
    private var brightAvg = 0.5f
    private var tempoLocked = false
    private var bpm = 120f
    private val midHistory = FloatArray(8)       // one sample every 0.5 s → 4 s of history
    private val brightHistory = FloatArray(8)
    private val snareHistory = FloatArray(8)
    private var histTimer = 0f
    private var histPos = 0

    // ---- timing ------------------------------------------------------------------------------
    private var clock = 0f
    private var sectionTime = 0f
    private var sectionBass = 0f                 // average bass since the section began
    private var sectionFrames = 0
    private var beatsInSection = 0
    private var beatsSinceScene = 0
    private var beatsSinceVariation = 0
    private var timeSinceScene = 0f
    private var timeSinceBeat = 0f
    private var lastBeatTime = -1f
    private var quietTime = 0f                   // how long the music has been near-silent (pre-drop gap)
    private val intervals = FloatArray(8) { 0.5f }
    private var intervalPos = 0

    // ---- what is showing -----------------------------------------------------------------------
    private var look: Look? = null
    private var accent = Accent.NONE
    private val recent = ArrayDeque<Effect>()    // main and second effects of the last few scenes
    private var started = false

    val label: String get() = "${style.label} · ${section.label}"

    /** Jump to a new scene right now (the "Next scene" button), matching the current energy. */
    fun forceNext(): SceneChange {
        val energy = when (section) {
            Section.PEAK, Section.DROP -> Energy.PEAK
            Section.BREAKDOWN -> Energy.CALM
            else -> if (rnd.nextFloat() < 0.25f) Energy.PEAK else Energy.GROOVE
        }
        return pick(energy, beatFade(1f), 0f, "Next scene", section == Section.DROP)
    }

    /** Start over (e.g. when Auto Show is switched back on). */
    fun reset() {
        started = false
        enter(Section.INTRO)
        look = null
        accent = Accent.NONE
        recent.clear()
        dim = 1f; chop = 0f; strobe = 0f
    }

    fun update(f: AudioFrame, dt: Float): SceneChange? {
        clock += dt
        timeSinceScene += dt
        timeSinceBeat += dt
        sectionTime += dt
        listen(f, dt)

        val slope = mid - midHistory[histPos]                      // oldest sample = 4 s ago
        val brightSlope = brightAvg - brightHistory[histPos]
        // A build-up ramps: it keeps rising through both halves of the last 4 s. A beat dropping
        // in is a step: it rose only in the last moment, or rises less and less.
        val half = (histPos + 4) % midHistory.size
        fun ramps(h: FloatArray, now: Float) = (h[half] - h[histPos]) > 0.015f && (now - h[half]) >= 0.7f * (h[half] - h[histPos])
        val midRamps = ramps(midHistory, mid)
        val brightRamps = ramps(brightHistory, brightAvg)
        val canBuild = clock > 15f                                 // a song starting is not a build-up
        val hadBeat = kickSlow > 0.6f                              // an intro without drums is no breakdown
        val beatGone = kickRate < 0.5f && bassAvg < 0.2f
        // A dense snare roll without a kick, in a song that already had a beat (intro hats are no roll).
        val rollingNow = hadBeat && hitRate > 3.5f && snareRate > 1.5f && kickRate < max(1f, 0.6f * snareRate)
        // A roll *starting*: the snare rate climbed over the last 4 s (steady busy drums are no roll).
        val rolling = rollingNow && snareRate > 2.2f && snareRate - snareHistory[histPos] > 0.8f
        // Loudness alone is a weak cue (the analyser auto-gains, and a beat dropping in is not a
        // build-up): a rise only counts while the bass is held back, as producers do in builds.
        val bassHeld = bassAvg < 0.3f
        val buildCue = rolling || (bassHeld && ((slope > 0.06f && midRamps && mid > slow * 0.7f) ||
            (brightSlope > 0.12f && brightRamps && mid > slow * 0.5f)))

        if (f.beat) {
            if (lastBeatTime >= 0f) {
                val iv = clock - lastBeatTime
                if (iv in 0.25f..1.2f) { intervals[intervalPos] = iv; intervalPos = (intervalPos + 1) % intervals.size }
            }
            lastBeatTime = clock
            timeSinceBeat = 0f
            beatsSinceScene++
            beatsSinceVariation++
            beatsInSection++
            beatsPerSecond = if (tempoLocked) bpm / 60f else 1f / intervals.sorted()[intervals.size / 2]
        }

        // ---- section changes -----------------------------------------------------------
        val prevSection = section
        when (section) {
            Section.INTRO -> if (sectionTime > 2f) enter(Section.GROOVE)
            Section.GROOVE, Section.PEAK -> when {
                sectionTime > 2f && hadBeat && (mid < slow * 0.65f || (beatGone && mid < slow * 0.95f)) -> enter(Section.BREAKDOWN)
                canBuild && sectionTime > 2f && buildCue && mid > slow * 0.7f -> enter(Section.BUILD)
                section == Section.GROOVE && mid > slow * 1.12f && mid > 0.5f && kickRate > 1f && sectionTime > 4f -> enter(Section.PEAK)
                section == Section.PEAK && mid < slow * 0.95f && sectionTime > 4f -> enter(Section.GROOVE)
            }
            Section.BREAKDOWN -> when {
                isDrop(f) -> enter(Section.DROP)
                canBuild && sectionTime > 2f && (rolling || (brightSlope > 0.12f && brightRamps && mid > slow * 0.5f) || (slope > 0.12f && midRamps)) -> enter(Section.BUILD)
                sectionTime > 3f && kickRate > 1f && mid > slow * 0.9f -> enter(Section.GROOVE)
            }
            Section.BUILD -> when {
                isDrop(f) -> enter(Section.DROP)
                quietTime > 2.5f -> enter(Section.BREAKDOWN)                                              // the drop never came
                slope < 0.005f && !rollingNow && snareRate < 1.5f && sectionTime > 5f && sectionBass > 0.3f && kickRate > 1f -> enter(Section.GROOVE)   // fizzled out
                sectionTime > 30f -> enter(Section.PEAK)
            }
            Section.DROP -> if (beatsInSection >= 32 || sectionTime > 16f) enter(Section.PEAK)
        }

        // ---- scene changes -------------------------------------------------------------
        var change: SceneChange? = null
        val phraseDue = f.beat && beatsSinceScene >= style.phraseBeats &&
            (!tempoLocked || f.downbeat || beatsSinceScene >= style.phraseBeats + 4)
        if (!started) {
            started = true
            change = pick(Energy.GROOVE, 1.5f, 0f, "Show starts", false)
        } else if (section != prevSection) {
            change = when (section) {
                Section.DROP -> pick(Energy.PEAK, 0f, if (style.flashes && allowStrobe) 1f else 0f, "Drop!", true, burst = true)
                Section.BREAKDOWN -> pick(Energy.CALM, 3f, 0f, "Breakdown", false)
                Section.PEAK -> pick(Energy.PEAK, beatFade(2f), 0f, "Peak", false)
                Section.GROOVE -> if (prevSection == Section.BREAKDOWN || prevSection == Section.BUILD)
                    pick(Energy.GROOVE, beatFade(2f), 0f, "Back in the groove", false) else null
                Section.BUILD -> vary("Build-up", forceAccent = Accent.SNARE_FLASH)
                else -> null
            }
        } else if (phraseDue && section != Section.BUILD && section != Section.DROP) {
            // New musical phrase: new look.
            val energy = when (section) {
                Section.PEAK -> if (rnd.nextFloat() < 0.65f) Energy.PEAK else Energy.GROOVE
                Section.BREAKDOWN -> Energy.CALM
                else -> if (rnd.nextFloat() < 0.2f) Energy.PEAK else Energy.GROOVE
            }
            change = pick(energy, beatFade(2f), 0f, "New phrase", false)
        } else if (f.beat && section != Section.BUILD && beatsSinceVariation >= variationBeats() &&
            (!tempoLocked || f.downbeat) && beatsSinceScene in 4 until style.phraseBeats) {
            change = vary("Variation")
        } else if (timeSinceBeat > 8f && timeSinceScene > 20f) {
            // No clear beat (ambient, classical…): change slowly on a timer.
            change = pick(if (rnd.nextBoolean()) Energy.CALM else Energy.GROOVE, 4f, 0f, "Slow change", false)
        }

        // ---- overlays, speed and level ---------------------------------------------------------
        val p = buildProgress()
        if (section == Section.BUILD) {
            strobe = if (style.strobes && allowStrobe) 0.1f + 0.5f * p * p else 0f
            strobeHz = beatsPerSecond * (if (p < 0.5f) 2f else 4f)
            speed = 1f + 1.2f * p
            chop = 0.15f + 0.85f * p
            chopRate = if (p < 0.34f) 1f else if (p < 0.67f) 2f else 4f
        } else {
            strobe = 0f
            chop = 0f
            speed = when (section) {
                Section.BREAKDOWN -> 0.6f
                Section.DROP, Section.PEAK -> 1.35f
                else -> 1f
            }
            if (style == ShowStyle.CHILL) speed *= 0.7f
        }
        if (tempoLocked) speed *= sqrt(bpm / 120f).coerceIn(0.75f, 1.4f)

        val gap = section == Section.BUILD && quietTime > 0.1f              // the breath before the drop
        val dimTarget = when {
            gap -> 0.05f
            section == Section.BREAKDOWN -> 0.7f
            else -> 1f
        }
        dim = if (section == Section.DROP) 1f else dim + (dimTarget - dim) * (1 - exp(-dt / 0.06f))
        if (gap) { strobe = 0f; chop = 0f }
        // Wash under the effects: quiet in breakdowns, rising through the build, full on drops.
        wash = when (section) {
            Section.INTRO -> 0.25f
            Section.BREAKDOWN -> 0.3f
            Section.BUILD -> 0.25f + 0.2f * p
            Section.DROP -> 0.45f
            Section.PEAK -> 0.4f
            Section.GROOVE -> 0.35f
        } * if (style == ShowStyle.CLUB) 0.7f else 1f       // club shows keep more contrast
        return change
    }

    /** Updates the smoothed picture of the song. */
    private fun listen(f: AudioFrame, dt: Float) {
        fun ease(tau: Float) = 1 - exp(-dt / tau)
        val e = 0.6f * (f.volumeSmooth / 255f) + 0.4f * f.bass
        fast += (e - fast) * ease(0.35f)
        mid += (e - mid) * ease(3f)
        slow += (e - slow) * ease(16f)
        bassAvg += (f.bass - bassAvg) * ease(1f)
        val perSec = 1f / max(dt, 1e-3f)
        // A snare's body also reaches the kick range: a hit only counts as a kick if it isn't mostly snare.
        sinceSnare = if (f.snare > 0f) 0f else sinceSnare + dt
        val kick = realKick(f)
        kickRate += ((if (kick) perSec else 0f) - kickRate) * ease(1.5f)
        hitRate += ((if (f.kick > 0f || f.snare > 0f || f.hat > 0f) perSec else 0f) - hitRate) * ease(2f)
        snareRate += ((if (f.snare > 0f) perSec else 0f) - snareRate) * ease(2f)
        hatRate += ((if (f.hat > 0f) perSec else 0f) - hatRate) * ease(3f)
        kickSlow += ((if (kick) perSec else 0f) - kickSlow) * ease(16f)
        brightAvg += (f.brightness - brightAvg) * ease(1f)
        tempoLocked = f.tempoConfidence >= BeatTracker.CONFIDENT && f.bpm > 0f
        if (tempoLocked) bpm = f.bpm
        quietTime = if (mid > 0.05f && e < 0.25f * mid) quietTime + dt else 0f
        sinceGap = if (quietTime > 0.1f) 0f else sinceGap + dt

        histTimer += dt
        if (histTimer >= 0.5f) {
            histTimer -= 0.5f
            midHistory[histPos] = mid
            brightHistory[histPos] = brightAvg
            snareHistory[histPos] = snareRate
            histPos = (histPos + 1) % midHistory.size
        }
        sectionFrames++
        sectionBass += (f.bass - sectionBass) / min(sectionFrames, (200 * 0.0213f / max(dt, 1e-3f)).toInt().coerceAtLeast(1))
    }

    /** 0..1 how far a build-up has got (by beats when the tempo is locked: 8 bars = full). */
    private fun buildProgress(): Float =
        if (tempoLocked) min(1f, beatsInSection / 32f) else min(1f, sectionTime / 14f)

    private fun variationBeats() = when (section) {
        Section.PEAK -> 4
        Section.DROP, Section.GROOVE -> 8
        else -> 16
    }

    /**
     * A drop: after a breakdown or build-up the bass comes back hard. Either the bass returns
     * after being mostly absent, or a strong beat lands well above the long-term level.
     */
    private fun realKick(f: AudioFrame) = f.kick > 0f && f.snare < 0.5f * f.kick && (f.snare > 0f || sinceSnare > 0.1f)

    private fun isDrop(f: AudioFrame) = sectionTime > 1.5f && (
        // After the breath before the drop, anything that brings the bass back is the drop.
        (sinceGap < 1f && f.bass > 0.5f) ||
        // Otherwise a real kick with the bass back: either the bass was mostly absent, or the
        // hit lands well above the long-term level. Inside a snare roll a stray hit can look
        // like a kick, so in a build-up it also needs a moment without snares.
        (f.kick > 0.3f && realKick(f) && (section != Section.BUILD || sinceSnare > 0.3f) &&
            ((f.bass > 0.6f && sectionBass < 0.25f) || (fast > max(slow * 1.25f, 0.5f) && f.bass > 0.55f)))
    )

    private fun enter(s: Section) {
        section = s
        sectionTime = 0f
        sectionBass = 0f
        sectionFrames = 0
        beatsInSection = 0
    }

    private fun beatFade(beats: Float) = (beats / beatsPerSecond).coerceIn(0.4f, 3f)

    // ---- choosing what to show ------------------------------------------------------------------

    private val allowFlashy get() = allowStrobe && style.strobes

    private fun banned(): Set<Effect> {
        val b = HashSet<Effect>()
        if (!allowFlashy) b += Effect.entries.filter { Trait.FLASHY in it.traits }
        b += Effect.entries.filter { Trait.GAME in it.traits }      // game-mode effects need game sounds
        if (style == ShowStyle.CHILL) b += listOf(Effect.PULSE, Effect.POWER, Effect.MARCHING, Effect.STROBE, Effect.STROBE_CHASE, Effect.GLITCH, Effect.CHASE)
        return b
    }

    /** How well [e] fits the song right now and the [energy] wanted. */
    private fun score(e: Effect, energy: Energy): Float {
        val t = e.traits
        val hatF = (hatRate / 4f).coerceIn(0f, 1f)
        val snareF = (snareRate / 2f).coerceIn(0f, 1f)
        val kickF = (kickRate / 2f).coerceIn(0f, 1f)
        val drums = max(kickF, max(snareF, hatF))
        val melodic = 1f - drums
        var s = 1f
        if (Trait.HATS in t) s += 1.2f * hatF
        if (Trait.SNARE in t) s += 1.2f * snareF
        if (Trait.KICK in t) s += 1.0f * kickF
        if (Trait.BASS in t) s += 1.0f * bassAvg
        if (Trait.MELODY in t) s += 1.2f * melodic
        if (Trait.FLOW in t) s += if (energy == Energy.PEAK) -0.5f else 1.0f * melodic
        if (Trait.GRID in t && tempoLocked) s += 0.8f
        // Keep the room lit: effects that fill the strip make a better main act, "hits"
        // effects (mostly dark with flashes) work best as the second zone or layer.
        if (Trait.FILL in t) s += when (energy) { Energy.PEAK -> 1.2f; Energy.GROOVE -> 0.8f; Energy.CALM -> 0.4f }
        else if (Trait.HITS in t && energy != Energy.PEAK) s -= 0.3f
        s += when {
            e.energy == energy -> 2f
            (e.energy == Energy.GROOVE) != (energy == Energy.GROOVE) -> 0.5f   // neighbouring energy
            else -> 0f
        }
        s += when (style) {
            ShowStyle.CLUB -> if (Trait.GRID in t || Trait.FLASHY in t || Trait.HITS in t) 0.8f else 0f
            ShowStyle.PARTY -> if (Trait.FILL in t || Trait.KICK in t) 0.8f else 0f
            ShowStyle.CHILL -> if (Trait.FLOW in t) 1f else 0f
            ShowStyle.CONCERT -> if (Trait.HITS in t || Trait.KICK in t) 0.5f else 0f
        }
        // The DJ's picks are a nudge, not a cage: a modest bonus, and they wear out like any
        // other effect, so the show keeps moving through the whole library.
        val dj = preferredEffects.any { it.equals(e.name, true) }
        if (dj) s += 1.5f
        if (e in recent) s *= 0.15f
        return max(s, 0.05f)
    }

    /** Weighted random choice among the best few candidates (weights = score²). */
    private fun choose(pool: List<Effect>, energy: Energy, top: Int): Effect {
        val ranked = pool.map { it to score(it, energy) }.sortedByDescending { it.second }.take(top)
        val total = ranked.sumOf { (it.second * it.second).toDouble() }
        var r = rnd.nextDouble() * total
        for ((e, s) in ranked) { r -= s * s; if (r <= 0) return e }
        return ranked.first().first
    }

    private fun pickLayout(sec: Section): ZoneLayout {
        val splits = listOf(ZoneLayout.HALVES, ZoneLayout.CENTRE, ZoneLayout.THIRDS, ZoneLayout.QUARTERS)
        val r = rnd.nextFloat()
        val l = when (sec) {
            Section.DROP, Section.BREAKDOWN -> if (r < 0.6f) ZoneLayout.WHOLE else ZoneLayout.LAYERED
            Section.INTRO -> ZoneLayout.WHOLE
            Section.BUILD -> look?.layout ?: ZoneLayout.WHOLE
            else -> when {
                allowZones && r < (if (sec == Section.PEAK) 0.75f else 0.7f) -> splits[rnd.nextInt(splits.size)]
                r < 0.88f -> ZoneLayout.WHOLE
                else -> ZoneLayout.LAYERED
            }
        }
        return if (!allowZones && l != ZoneLayout.WHOLE && l != ZoneLayout.LAYERED) ZoneLayout.WHOLE else l
    }

    private fun pickAccent(sec: Section): Accent {
        val hatty = hatRate > 2.5f
        return when (sec) {
            Section.PEAK, Section.DROP -> if (kickRate > 1f && rnd.nextFloat() < 0.7f) Accent.KICK_PUMP else Accent.SNARE_FLASH
            Section.GROOVE, Section.INTRO -> when {
                hatty && rnd.nextFloat() < 0.6f -> Accent.HAT_SPARKLE
                rnd.nextBoolean() -> Accent.BEAT_EDGES
                else -> Accent.DOWNBEAT_SWEEP
            }
            Section.BREAKDOWN -> if (hatRate > 1f && rnd.nextBoolean()) Accent.HAT_SPARKLE else Accent.NONE
            Section.BUILD -> Accent.SNARE_FLASH
        }
    }

    private fun palettePool(hot: Boolean): List<String> {
        val dj = preferredPalettes.filter { n -> Palettes.all.any { it.name == n } }
        return when {
            dj.isNotEmpty() && rnd.nextFloat() < (if (hot) 0.3f else 0.45f) -> dj
            hot -> style.dropPalettes
            else -> style.palettes
        }
    }

    private fun pickPalette(names: List<String>, not: Palette?): Palette {
        val choices = names.map { Palettes.byName(it) }.filter { it != not }.ifEmpty { Palettes.all.filter { it != not } }
        return choices[rnd.nextInt(choices.size)]
    }

    private fun remember(vararg es: Effect?) {
        for (e in es) if (e != null) { recent.remove(e); recent.addLast(e) }
        while (recent.size > 6) recent.removeFirst()
    }

    private fun pick(
        energyIn: Energy, fade: Float, flash: Float, reason: String, hotPalette: Boolean, burst: Boolean = false,
    ): SceneChange {
        var energy = energyIn
        if (style == ShowStyle.CHILL && energy == Energy.PEAK) energy = Energy.GROOVE
        val banned = banned()
        val current = look?.main
        var pool = Effect.entries.filter { it !in banned && it != current }
        if (pool.isEmpty()) pool = Effect.entries.filter { it != current }
        // On a drop the main act is always a full-strip effect, so the drop is a wall of light
        // (with a "hits" effect layered or zoned around it) rather than flashes on black.
        val mainPool = if (burst) pool.filter { Trait.FILL in it.traits }.ifEmpty { pool } else pool
        val main = choose(mainPool, energy, 6)

        val sec = if (reason == "Show starts") Section.INTRO else section
        val layout = pickLayout(sec)
        val names = palettePool(hotPalette)
        val palette = pickPalette(names, look?.palette)
        var second: Effect? = null
        var palette2 = palette
        if (layout != ZoneLayout.WHOLE) {
            // Contrast textures: a busy "hits" effect next to a smooth "fill" one.
            val wantFill = Trait.HITS in main.traits
            val partners = pool.filter { it != main && (if (wantFill) Trait.FILL in it.traits else Trait.HITS in it.traits) }
            second = if (partners.isEmpty()) main.complement(rnd, allowFlashy) else choose(partners, energy, 4)
            palette2 = if (rnd.nextBoolean()) palette else pickPalette(names, palette)
        }
        val newLook = Look(main, palette, second, palette2, layout)
        accent = pickAccent(sec)
        look = newLook
        remember(main, second)
        beatsSinceScene = 0
        beatsSinceVariation = 0
        timeSinceScene = 0f
        return SceneChange(main, palette, fade, energy, flash, reason, newLook, accent, burst, variation = false)
    }

    /**
     * Keeps the same main effect but changes something small, so a long phrase never looks
     * static: new colours, the zones swap their effects, another drum accent or a new layout.
     */
    private fun vary(reason: String, forceAccent: Accent? = null): SceneChange? {
        val cur = look ?: return null
        beatsSinceVariation = 0
        if (forceAccent != null) {
            accent = forceAccent
            return SceneChange(cur.main, cur.palette, beatFade(1f), cur.main.energy, 0f, reason, cur, accent, variation = true)
        }
        val hot = section == Section.PEAK || section == Section.DROP
        var next = cur
        when (rnd.nextInt(4)) {
            0 -> {
                val names = palettePool(hot)
                val p = pickPalette(names, cur.palette)
                next = cur.copy(palette = p, palette2 = if (cur.palette2 == cur.palette) p else pickPalette(names, p))
            }
            1 -> next = if (cur.second != null && cur.layout.split && cur.layout != ZoneLayout.LAYERED)
                cur.copy(main = cur.second, second = cur.main, palette = cur.palette2, palette2 = cur.palette)   // zones swap
            else cur.copy(palette = pickPalette(palettePool(hot), cur.palette))
            2 -> accent = pickAccent(section)
            else -> {
                val l = pickLayout(section)
                next = if (l == ZoneLayout.WHOLE || cur.second != null) cur.copy(layout = l)
                else cur.copy(layout = l, second = cur.main.complement(rnd, allowFlashy))
            }
        }
        look = next
        return SceneChange(next.main, next.palette, beatFade(1f), next.main.energy, 0f, reason, next, accent, variation = true)
    }
}
