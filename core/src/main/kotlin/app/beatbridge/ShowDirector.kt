package app.beatbridge

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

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
 * operator. It recognises breakdowns, build-ups and drops from short, medium and long-term
 * loudness, changes scenes on musical phrases (every 16/32/64 beats), cuts hard on drops,
 * and ramps a strobe through build-ups.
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
    /** Effects the AI DJ prefers for this song (Effect names); favoured when picking scenes. */
    var preferredEffects: List<String> = emptyList()
    /** Whether Auto Show may split the strip into zones. */
    var allowZones = true

    private val rnd = java.util.Random(seed)
    private var fast = 0f
    private var mid = 0f
    private var slow = 0.3f
    private var highAvg = 0f
    private val midHistory = FloatArray(8)       // one sample every 0.5 s → 4 s of history
    private var histTimer = 0f
    private var histPos = 0
    private var sectionTime = 0f
    private var sectionBass = 0f                 // average bass since the section began
    private var sectionFrames = 0
    private var beatsInSection = 0
    private var beatsSinceScene = 0
    private var timeSinceScene = 0f
    private var timeSinceBeat = 0f
    private var lastBeatTime = -1f
    private var clock = 0f
    private val intervals = FloatArray(8) { 0.5f }
    private var intervalPos = 0
    private var currentEffect: Effect? = null
    private var currentPalette: Palette? = null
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
        currentEffect = null
    }

    fun update(f: AudioFrame, dt: Float): SceneChange? {
        clock += dt
        timeSinceScene += dt
        timeSinceBeat += dt
        sectionTime += dt

        val e = 0.6f * (f.volumeSmooth / 255f) + 0.4f * f.bass
        fast += (e - fast) * (1 - exp(-dt / 0.35f))
        mid += (e - mid) * (1 - exp(-dt / 3f))
        slow += (e - slow) * (1 - exp(-dt / 16f))
        highAvg += (f.high - highAvg) * (1 - exp(-dt / 2f))

        histTimer += dt
        if (histTimer >= 0.5f) {
            histTimer -= 0.5f
            midHistory[histPos] = mid
            histPos = (histPos + 1) % midHistory.size
        }
        val slope = mid - midHistory[histPos]          // oldest sample = 4 s ago
        sectionFrames++
        sectionBass += (f.bass - sectionBass) / min(sectionFrames, 200)
        val canBuild = clock > 15f                      // a song starting is not a build-up

        if (f.beat) {
            if (lastBeatTime >= 0f) {
                val iv = clock - lastBeatTime
                if (iv in 0.25f..1.2f) { intervals[intervalPos] = iv; intervalPos = (intervalPos + 1) % intervals.size }
            }
            lastBeatTime = clock
            timeSinceBeat = 0f
            beatsSinceScene++
            beatsInSection++
            beatsPerSecond = 1f / intervals.sorted()[intervals.size / 2]
        }

        // ---- section changes -----------------------------------------------------------
        var change: SceneChange? = null
        val prevSection = section
        when (section) {
            Section.INTRO -> if (sectionTime > 2f) enter(Section.GROOVE)
            Section.GROOVE, Section.PEAK -> when {
                mid < slow * 0.65f && sectionTime > 2f -> enter(Section.BREAKDOWN)
                canBuild && slope > 0.06f && mid > slow * 0.7f && sectionTime > 2f -> enter(Section.BUILD)
                section == Section.GROOVE && mid > slow * 1.12f && mid > 0.5f && sectionTime > 4f -> enter(Section.PEAK)
                section == Section.PEAK && mid < slow * 0.95f && sectionTime > 4f -> enter(Section.GROOVE)
            }
            Section.BREAKDOWN -> when {
                isDrop(f) -> enter(Section.DROP)
                canBuild && slope > 0.06f && sectionTime > 2f -> enter(Section.BUILD)
                mid > slow * 0.9f && sectionTime > 3f -> enter(Section.GROOVE)
            }
            Section.BUILD -> when {
                isDrop(f) -> enter(Section.DROP)
                slope < 0.005f && sectionTime > 5f && sectionBass > 0.3f -> enter(Section.GROOVE)   // fizzled out
                sectionTime > 30f -> enter(Section.PEAK)
            }
            Section.DROP -> if (beatsInSection >= 16 || sectionTime > 10f) enter(Section.PEAK)
        }

        if (!started) {
            started = true
            change = pick(Energy.GROOVE, 1.5f, 0f, "Show starts", false)
        } else if (section != prevSection) {
            change = when (section) {
                Section.DROP -> pick(Energy.PEAK, 0f, if (style.flashes && allowStrobe) 1f else 0f, "Drop!", true)
                Section.BREAKDOWN -> pick(Energy.CALM, 3f, 0f, "Breakdown", false)
                Section.PEAK -> pick(Energy.PEAK, beatFade(2f), 0f, "Peak", false)
                Section.GROOVE -> if (prevSection == Section.BREAKDOWN || prevSection == Section.BUILD)
                    pick(Energy.GROOVE, beatFade(2f), 0f, "Back in the groove", false) else null
                else -> null
            }
        } else if (f.beat && beatsSinceScene >= style.phraseBeats && section != Section.BUILD && section != Section.DROP) {
            // New musical phrase: new look.
            val energy = when (section) {
                Section.PEAK -> if (rnd.nextFloat() < 0.65f) Energy.PEAK else Energy.GROOVE
                Section.BREAKDOWN -> Energy.CALM
                else -> if (rnd.nextFloat() < 0.2f) Energy.PEAK else Energy.GROOVE
            }
            change = pick(energy, beatFade(2f), 0f, "New phrase", false)
        } else if (timeSinceBeat > 8f && timeSinceScene > 20f) {
            // No clear beat (ambient, classical…): change slowly on a timer.
            change = pick(if (rnd.nextBoolean()) Energy.CALM else Energy.GROOVE, 4f, 0f, "Slow change", false)
        }

        // ---- overlays and speed ----------------------------------------------------------
        if (section == Section.BUILD) {
            val p = min(1f, sectionTime / 12f)
            strobe = if (style.strobes && allowStrobe) 0.1f + 0.5f * p * p else 0f
            strobeHz = beatsPerSecond * (if (p < 0.5f) 2f else 4f)
            speed = 1f + 1.2f * p
        } else {
            strobe = 0f
            speed = when (section) {
                Section.BREAKDOWN -> 0.6f
                Section.DROP, Section.PEAK -> 1.35f
                else -> 1f
            }
            if (style == ShowStyle.CHILL) speed *= 0.7f
        }
        return change
    }

    /**
     * A drop: after a breakdown or build-up the bass comes back hard. Either the bass returns
     * after being mostly absent, or a strong beat lands well above the long-term level.
     */
    private fun isDrop(f: AudioFrame) = sectionTime > 1.5f && (
        (f.bass > 0.6f && sectionBass < 0.25f) ||
        (f.beat && fast > max(slow * 1.25f, 0.5f) && f.bass > 0.55f)
    )

    private fun enter(s: Section) {
        section = s
        sectionTime = 0f
        sectionBass = 0f
        sectionFrames = 0
        beatsInSection = 0
    }

    private fun beatFade(beats: Float) = (beats / beatsPerSecond).coerceIn(0.4f, 3f)

    private fun pick(energyIn: Energy, fade: Float, flash: Float, reason: String, hotPalette: Boolean): SceneChange {
        var energy = energyIn
        if (style == ShowStyle.CHILL && energy == Energy.PEAK) energy = Energy.GROOVE
        val banned = mutableSetOf<Effect>()
        if (!allowStrobe || !style.strobes) banned += Effect.STROBE
        if (style == ShowStyle.CHILL) banned += listOf(Effect.PULSE, Effect.POWER, Effect.MARCHING)
        var pool = Effect.entries.filter { it.energy == energy && it !in banned && it != currentEffect }
        if (pool.isEmpty()) pool = Effect.entries.filter { it !in banned && it != currentEffect }
        val effect = pool[rnd.nextInt(pool.size)]

        val dj = preferredPalettes.filter { n -> Palettes.all.any { it.name == n } }
        val names = when {
            dj.isNotEmpty() && rnd.nextFloat() < (if (hotPalette) 0.5f else 0.8f) -> dj
            hotPalette -> style.dropPalettes
            else -> style.palettes
        }
        val choices = names.map { Palettes.byName(it) }.filter { it != currentPalette }.ifEmpty { Palettes.all }
        val palette = choices[rnd.nextInt(choices.size)]

        currentEffect = effect
        currentPalette = palette
        beatsSinceScene = 0
        timeSinceScene = 0f
        return SceneChange(effect, palette, fade, energy, flash, reason)
    }
}
