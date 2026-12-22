package app.beatbridge

import kotlin.math.floor

/*
 * Live mode's looks are not picked from a list: each one is a "genome" of independent building
 * blocks (what draws, where the bass sits, what fires it, how it is coloured, what modulates
 * it), so the combinations run into the millions and the director keeps breeding new ones.
 */

/** What a layer draws. */
enum class Source(val label: String) {
    SPECTRUM("Spectrum"), SCROLL("Scroll"), POWER("Power bar"), COMETS("Comets"), SPARKS("Sparks"),
    RAIN("Rain"), WAVES("Waves"), NOISE("Flow"), BLOCKS("Blocks"), SWEEP("Sweep"), STROBE("Strobe"), WASH("Wash");
}

/** Where low frequencies (and the start of motion) sit on the strip. */
enum class SpaceMap { LINEAR, CENTRE, EDGES }

/** How a layer combines with the ones below it. MASK carves the layers below with its brightness. */
enum class Blend { ADD, SCREEN, MAX, MASK }

/** What fires a rhythmic layer. */
enum class Hit(val plural: String) { KICK("kicks"), SNARE("snares"), HAT("hi-hats"), BEAT("beats"), ONSET("hits") }

/** How a layer picks colours. NOTES turns the note being played into a colour. */
enum class Tint { POSITION, FREQUENCY, TIME, NOTES, WHITE }

/** Parameters the modulation matrix can move. */
enum class Param(val label: String) { SPEED("speed"), DENSITY("density"), WIDTH("width"), HUE("colour"), LEVEL("brightness"), SHIFT("position") }

/** Live audio signals, all 0..1. */
enum class Signal(val label: String) {
    KICK("the kick"), SNARE("the snare"), HAT("the hi-hats"), BASS("the bass"), MID("the mids"), HIGH("the highs"),
    ENERGY("the energy"), BRIGHT("the brightness of the sound"), BEAT("each beat"), BAR("each bar"), LFO("a slow swell");
}

/** How several lights share one look. */
enum class Spread { SAME, ALTERNATE, CHASE, OFFSET }

/** How a procedural palette is built. PALETTE uses a named [Palette] (DJ choices). */
enum class Harmony(val label: String) {
    ANALOGOUS("analogous"), COMPLEMENT("complementary"), TRIAD("triad"), SPLIT("split-complementary"), MONO("single-hue"), PALETTE("");
}

class Mod(val param: Param, val signal: Signal, val depth: Float)

class Layer(
    val source: Source,
    val map: SpaceMap,
    val blend: Blend,
    val hit: Hit,
    val tint: Tint,
    val speed: Float,       // ~0.2..2
    val density: Float,     // 0..1
    val width: Float,       // 0..1
    val level: Float,       // 0..1
    val reverse: Boolean,
    val hueOffset: Float,
    val mods: List<Mod>,
) {
    /** Modulation per parameter (or null), resolved once so the renderer doesn't search lists. */
    val modFor: Array<Mod?> = Array(Param.entries.size) { p -> mods.firstOrNull { it.param.ordinal == p } }

    fun copy(mods: List<Mod> = this.mods, blend: Blend = this.blend, reverse: Boolean = this.reverse) =
        Layer(source, map, blend, hit, tint, speed, density, width, level, reverse, hueOffset, mods)

    /** One line for the Brain panel. */
    fun line(): String {
        val m = if (mods.isEmpty()) "" else " · " + mods.joinToString(", ") { "${it.param.label} ← ${it.signal.label}" }
        val trig = if (source in Genome.RHYTHM && source != Source.SWEEP) " on ${hit.plural}" else ""
        return "${source.label}$trig (${blend.name.lowercase()}, ${tint.name.lowercase()} colour)$m"
    }
}

class Genome(
    val layers: List<Layer>,
    val symmetry: Int,
    val palette: LivePalette,
    val harmony: Harmony,
    val spread: Spread,
    val energy: Energy,
    val trails: Float,      // 0..1 how slowly light fades
    val hueBucket: Int,
) {
    /** Identity for the novelty memory: the block choices, not the exact numbers. */
    val key: String = buildString {
        for (l in layers) append(l.source.ordinal).append('.').append(l.map.ordinal).append(l.hit.ordinal).append(l.tint.ordinal).append(l.blend.ordinal).append('|')
        append(symmetry).append(harmony.ordinal).append(spread.ordinal).append(':').append(hueBucket)
    }

    val title: String get() = layers.joinToString(" + ") { it.source.label }

    /** Plain-English description of what the lights do, for the Brain panel. */
    val description: String by lazy { describe() }

    private fun describe(): String {
        val parts = layers.map { phrase(it) }
        val colours = when {
            layers.any { it.tint == Tint.NOTES } -> "the notes being played as colours, over ${palette.name}"
            harmony == Harmony.PALETTE -> "${palette.name} colours"
            else -> palette.name
        }
        val sym = if (symmetry > 1) ", mirrored ×$symmetry" else ""
        val spreadText = when (spread) {
            Spread.ALTERNATE -> " Lights answer each other hit by hit."
            Spread.CHASE -> " Motion runs across all lights as one."
            Spread.OFFSET -> " Each light gets its own shade."
            Spread.SAME -> ""
        }
        val mods = layers.flatMap { it.mods }.distinctBy { it.param to it.signal }.take(3)
            .joinToString(", ") { "${it.param.label} follows ${it.signal.label}" }
        return buildString {
            append(parts.first().replaceFirstChar { it.uppercase() })
            for (p in parts.drop(1)) append("; ").append(p)
            append(", in ").append(colours).append(sym).append('.')
            if (mods.isNotEmpty()) append(' ').append(mods.replaceFirstChar { it.uppercase() }).append('.')
            append(spreadText)
        }
    }

    private fun phrase(l: Layer): String = when (l.source) {
        Source.SPECTRUM -> "the spectrum " + when (l.map) {
            SpaceMap.CENTRE -> "with the bass in the middle"
            SpaceMap.EDGES -> "with the bass at the ends"
            SpaceMap.LINEAR -> if (l.reverse) "from treble to bass" else "from bass to treble"
        } + if (l.blend == Blend.MASK) " carving the light" else ""
        Source.SCROLL -> "the sound scrolling " + if (l.reverse) "inwards" else "along the strip"
        Source.POWER -> "a power bar pumping with the bass"
        Source.COMETS -> "${l.hit.plural} fire comets"
        Source.SPARKS -> "${l.hit.plural} throw ${if (l.tint == Tint.WHITE) "white " else ""}sparks"
        Source.RAIN -> "${l.hit.plural} drop rain"
        Source.WAVES -> if (l.blend == Blend.MASK) "waves carving it in time with the beat" else "waves riding the beat"
        Source.NOISE -> if (l.blend == Blend.MASK) "drifting shadows" else "slow flowing colour"
        Source.BLOCKS -> "${l.hit.plural} light up blocks"
        Source.SWEEP -> "a beam sweeping with the beat"
        Source.STROBE -> "${l.hit.plural} fire the strobe"
        Source.WASH -> "a colour wash breathing with the bass"
    }

    companion object {
        /** Sources that work as the bottom layer (they fill the strip). */
        val BASE = listOf(Source.SPECTRUM, Source.SCROLL, Source.POWER, Source.WAVES, Source.NOISE, Source.WASH)
        /** Sources that answer drum hits. */
        val RHYTHM = listOf(Source.COMETS, Source.SPARKS, Source.RAIN, Source.BLOCKS, Source.SWEEP, Source.STROBE)

        /** Classic effects (from the AI DJ) → the Live source closest to them. */
        fun sourceFor(e: Effect): Source = when (e.name) {
            "SPECTRUM", "BANDS", "PITCH", "VU" -> Source.SPECTRUM
            "SCROLL", "WATERFALL" -> Source.SCROLL
            "ENERGY", "POWER", "CENTRE" -> Source.POWER
            "METEORS", "COMETS", "CHASE", "SHOCKWAVE" -> Source.COMETS
            "SPARKLE", "FIREWORKS", "STARFIELD" -> Source.SPARKS
            "RAIN" -> Source.RAIN
            "WAVELENGTH", "RIPPLES", "PLASMA", "KALEIDO" -> Source.WAVES
            "FLOW", "LAVA", "FIRE", "AURORA", "BREATHE", "AMBIENT" -> Source.NOISE
            "DRUMS", "GLITCH", "MARCHING" -> Source.BLOCKS
            "SCANNER", "STROBE_CHASE", "SPEED" -> Source.SWEEP
            "STROBE" -> Source.STROBE
            else -> Source.WASH
        }
    }
}

/**
 * A 256-step colour lookup, built once per look: from harmony rules around a base hue, or
 * from a named [Palette].
 */
class LivePalette private constructor(val name: String, private val lut: FloatArray) {
    /** Writes colour at [t] (wraps) × [v] into [out] at [i]*3. */
    fun put(t: Float, v: Float, out: FloatArray, i: Int) {
        val k = idx(t)
        out[i * 3] = lut[k] * v; out[i * 3 + 1] = lut[k + 1] * v; out[i * 3 + 2] = lut[k + 2] * v
    }

    fun add(t: Float, v: Float, out: FloatArray, i: Int) {
        val k = idx(t)
        out[i * 3] += lut[k] * v; out[i * 3 + 1] += lut[k + 1] * v; out[i * 3 + 2] += lut[k + 2] * v
    }

    fun r(t: Float) = lut[idx(t)]
    fun g(t: Float) = lut[idx(t) + 1]
    fun b(t: Float) = lut[idx(t) + 2]

    private fun idx(t: Float): Int {
        val x = t - floor(t)
        return (x * 255.99f).toInt().coerceIn(0, 255) * 3
    }

    fun argbAt(t: Float): Int {
        val k = idx(t)
        return (0xFF shl 24) or ((lut[k] * 255).toInt() shl 16) or ((lut[k + 1] * 255).toInt() shl 8) or (lut[k + 2] * 255).toInt()
    }

    companion object {
        private val HUE_NAMES = arrayOf("red", "orange", "amber", "yellow", "lime", "green", "teal", "cyan", "azure", "blue", "violet", "magenta")

        fun hueName(h: Float): String {
            val x = ((h % 1f) + 1f) % 1f
            return HUE_NAMES[(x * 12f + 0.5f).toInt() % 12]
        }

        fun from(p: Palette): LivePalette {
            val lut = FloatArray(256 * 3)
            for (k in 0 until 256) p.sample(k / 256f, 1f, lut, k)
            return LivePalette(p.name, lut)
        }

        /** Hue stops from [harmony] around [hue] (0..1), with [sat] saturation. */
        fun harmony(hue: Float, harmony: Harmony, sat: Float, rnd: java.util.Random): LivePalette {
            val stops = when (harmony) {
                Harmony.ANALOGOUS -> floatArrayOf(hue, hue + 0.07f, hue + 0.15f, hue + 0.07f)
                Harmony.COMPLEMENT -> floatArrayOf(hue, hue + 0.03f, hue + 0.5f, hue + 0.47f)
                Harmony.TRIAD -> floatArrayOf(hue, hue + 0.333f, hue + 0.667f)
                Harmony.SPLIT -> floatArrayOf(hue, hue + 0.42f, hue + 0.58f)
                Harmony.MONO, Harmony.PALETTE -> floatArrayOf(hue, hue + 0.02f, hue - 0.02f)
            }
            val n = stops.size
            val cols = Array(n) { i ->
                // MONO varies saturation and value instead of hue; the others vary saturation a little.
                val s = if (harmony == Harmony.MONO) (if (i == 1) sat * 0.45f else sat) else (sat - rnd.nextFloat() * 0.15f).coerceIn(0.5f, 1f)
                val v = if (harmony == Harmony.MONO && i == 2) 0.55f else 1f
                hsv(stops[i], s, v)
            }
            val lut = FloatArray(256 * 3)
            for (k in 0 until 256) {
                val x = k / 256f * n
                val i0 = x.toInt() % n; val i1 = (i0 + 1) % n
                var f = x - floor(x); f = f * f * (3 - 2 * f)
                for (c in 0..2) lut[k * 3 + c] = cols[i0][c] + (cols[i1][c] - cols[i0][c]) * f
            }
            val name = when (harmony) {
                Harmony.COMPLEMENT -> "${hueName(hue)} and ${hueName(hue + 0.5f)}"
                Harmony.TRIAD -> "${hueName(hue)}, ${hueName(hue + 0.333f)} and ${hueName(hue + 0.667f)}"
                Harmony.SPLIT -> "${hueName(hue)} against ${hueName(hue + 0.42f)} and ${hueName(hue + 0.58f)}"
                Harmony.ANALOGOUS -> "${hueName(hue)} to ${hueName(hue + 0.15f)} tones"
                else -> "${hueName(hue)} tones"
            }
            return LivePalette(name, lut)
        }

        fun hsv(h: Float, s: Float, v: Float): FloatArray {
            val x = ((h % 1f) + 1f) % 1f * 6f
            val i = x.toInt() % 6
            val f = x - floor(x)
            val p = v * (1 - s); val q = v * (1 - s * f); val t = v * (1 - s * (1 - f))
            return when (i) {
                0 -> floatArrayOf(v, t, p); 1 -> floatArrayOf(q, v, p); 2 -> floatArrayOf(p, v, t)
                3 -> floatArrayOf(p, q, v); 4 -> floatArrayOf(t, p, v); else -> floatArrayOf(v, p, q)
            }
        }

        /** Hue for a pitch class around the circle of fifths: related keys get neighbouring colours. */
        fun noteHue(pitchClass: Int): Float = ((pitchClass * 7) % 12) / 12f
    }
}

/** Breeds genomes for an energy level, never repeating one the novelty memory still holds. */
class GenomeFactory(private val rnd: java.util.Random) {
    private val seen = LinkedHashSet<String>()
    /** Per-song colour offset: a new song gets a new one. */
    var songHue = rnd.nextFloat()
    var created = 0; private set
    val remembered: Int get() = seen.size

    fun newSong() { songHue = rnd.nextFloat() }

    private fun <T> pick(list: List<T>): T = list[rnd.nextInt(list.size)]
    private fun chance(p: Float) = rnd.nextFloat() < p

    private fun remember(g: Genome) {
        seen += g.key
        if (seen.size > 1500) seen.remove(seen.first())
        created++
    }

    /**
     * @param build true during a build-up (faster, tighter, snare-driven)
     * @param drop true on the drop (a kick-driven layer is guaranteed)
     */
    fun create(
        energy: Energy, build: Boolean, drop: Boolean, allowStrobe: Boolean, keyClass: Int,
        preferredSources: List<Source>, preferredPalettes: List<Palette>, devices: Int,
    ): Genome {
        var g = make(energy, build, drop, allowStrobe, keyClass, preferredSources, preferredPalettes, devices)
        var tries = 0
        while (g.key in seen && tries++ < 60) g = make(energy, build, drop, allowStrobe, keyClass, preferredSources, preferredPalettes, devices)
        remember(g)
        return g
    }

    /** The same look with one thing changed: modulations rewired, one layer swapped, new colours or symmetry. */
    fun mutate(g: Genome, allowStrobe: Boolean, keyClass: Int, preferredPalettes: List<Palette>, devices: Int): Pair<Genome, String> {
        var last: Pair<Genome, String>? = null
        repeat(30) {
            val r = rnd.nextFloat()
            val layers = g.layers.toMutableList()
            var palette = g.palette; var harmony = g.harmony; var hueBucket = g.hueBucket
            var symmetry = g.symmetry; var spread = g.spread
            val what: String
            when {
                r < 0.3f -> {
                    val i = rnd.nextInt(layers.size)
                    val l = layers[i]
                    layers[i] = l.copy(mods = mods(l.source, g.energy), reverse = if (chance(0.3f)) !l.reverse else l.reverse)
                    what = "rewired the ${l.source.label.lowercase()}: " +
                        layers[i].mods.joinToString(", ") { "${it.param.label} now follows ${it.signal.label}" }.ifEmpty { "steady" }
                }
                r < 0.6f -> {
                    val i = if (layers.size > 1) 1 + rnd.nextInt(layers.size - 1) else 0
                    val used = layers.map { it.source }.toSet()
                    val options = (if (i == 0) Genome.BASE else Genome.RHYTHM).filter { it !in used && (allowStrobe || it != Source.STROBE) }
                    val src = if (options.isEmpty()) layers[i].source else pick(options)
                    val old = layers[i]
                    val hit = if (src == Source.SWEEP) Hit.BEAT else old.hit
                    layers[i] = layer(src, g.energy, top = i > 0, hit = hit).let { if (old.blend == Blend.MASK) it.copy(blend = Blend.MASK) else it }
                    what = "swapped ${old.source.label.lowercase()} for ${src.label.lowercase()}" + if (i > 0) " on ${layers[i].hit.plural}" else ""
                }
                r < 0.85f -> {
                    val (p, h, b) = palette(keyClass, preferredPalettes, g.energy)
                    palette = p; harmony = h; hueBucket = b
                    what = "new colours: ${p.name}"
                }
                else -> {
                    symmetry = pick(listOf(1, 2, 2, 3, 4).filter { it != g.symmetry })
                    if (devices > 1) spread = pick(Spread.entries)
                    what = if (symmetry > 1) "mirrored it ×$symmetry" else "opened it to the full length"
                }
            }
            val ng = Genome(layers, symmetry, palette, harmony, spread, g.energy, g.trails, hueBucket)
            last = ng to what
            if (ng.key !in seen) { remember(ng); return ng to what }
        }
        val l = last!!
        remember(l.first)
        return l
    }

    private fun palette(keyClass: Int, preferred: List<Palette>, energy: Energy): Triple<LivePalette, Harmony, Int> {
        if (preferred.isNotEmpty() && chance(0.45f)) {
            val p = pick(preferred)
            return Triple(LivePalette.from(p), Harmony.PALETTE, 1000 + Palettes.all.indexOf(p))
        }
        if (chance(0.2f)) {
            val p = pick(Palettes.all)
            return Triple(LivePalette.from(p), Harmony.PALETTE, 1000 + Palettes.all.indexOf(p))
        }
        // Base hue: the song's key around the circle of fifths, nudged per song and per look.
        val keyHue = if (keyClass >= 0) LivePalette.noteHue(keyClass) else songHue
        val hue = keyHue + songHue * 0.5f + (rnd.nextFloat() - 0.5f) * 0.5f
        val harmony = when (energy) {
            Energy.CALM -> pick(listOf(Harmony.ANALOGOUS, Harmony.MONO, Harmony.ANALOGOUS, Harmony.SPLIT))
            Energy.GROOVE -> pick(listOf(Harmony.ANALOGOUS, Harmony.COMPLEMENT, Harmony.SPLIT, Harmony.TRIAD))
            Energy.PEAK -> pick(listOf(Harmony.COMPLEMENT, Harmony.TRIAD, Harmony.SPLIT, Harmony.COMPLEMENT))
        }
        val sat = if (energy == Energy.CALM) 0.85f else 1f
        val h = ((hue % 1f) + 1f) % 1f
        return Triple(LivePalette.harmony(h, harmony, sat, rnd), harmony, (h * 12).toInt() * 10 + harmony.ordinal)
    }

    private fun make(
        energy: Energy, build: Boolean, drop: Boolean, allowStrobe: Boolean, keyClass: Int,
        prefer: List<Source>, preferredPalettes: List<Palette>, devices: Int,
    ): Genome {
        val layers = ArrayList<Layer>(3)
        val baseOptions = when (energy) {
            Energy.CALM -> listOf(Source.WASH, Source.NOISE, Source.WAVES, Source.SPECTRUM, Source.NOISE, Source.SCROLL)
            Energy.GROOVE -> if (build) listOf(Source.SCROLL, Source.WAVES, Source.SPECTRUM, Source.POWER) else Genome.BASE
            Energy.PEAK -> listOf(Source.SPECTRUM, Source.POWER, Source.SCROLL, Source.WAVES, Source.SPECTRUM, Source.NOISE)
        }
        val preferredBase = prefer.filter { it in baseOptions }
        val base = if (preferredBase.isNotEmpty() && chance(0.5f)) pick(preferredBase) else pick(baseOptions)
        layers += layer(base, energy, top = false, hit = Hit.KICK, build = build)

        val rhythmCount = when (energy) {
            Energy.CALM -> if (chance(0.55f)) 1 else 0
            Energy.GROOVE -> 1 + if (chance(0.35f)) 1 else 0
            Energy.PEAK -> 1 + if (chance(0.6f)) 1 else 0
        }
        val used = HashSet<Source>().apply { add(base) }
        for (k in 0 until rhythmCount) {
            var options = when (energy) {
                Energy.CALM -> listOf(Source.SPARKS, Source.SWEEP, Source.RAIN, Source.COMETS)
                else -> Genome.RHYTHM
            }.filter { it !in used && (allowStrobe || it != Source.STROBE) }
            // Strobes only as the top layer of a peak or a drop.
            if (energy != Energy.PEAK && !drop) options = options.filter { it != Source.STROBE }
            if (options.isEmpty()) break
            val preferredTop = prefer.filter { it in options }
            val src = if (preferredTop.isNotEmpty() && chance(0.5f)) pick(preferredTop) else pick(options)
            val hit = when {
                drop && k == 0 -> Hit.KICK
                src == Source.SWEEP -> Hit.BEAT
                build -> pick(listOf(Hit.SNARE, Hit.ONSET, Hit.SNARE))
                src == Source.SPARKS -> pick(listOf(Hit.HAT, Hit.HAT, Hit.SNARE, Hit.ONSET))
                src == Source.STROBE -> pick(listOf(Hit.KICK, Hit.SNARE))
                energy == Energy.CALM -> pick(listOf(Hit.HAT, Hit.BEAT, Hit.ONSET))
                else -> pick(listOf(Hit.KICK, Hit.KICK, Hit.SNARE, Hit.HAT, Hit.ONSET, Hit.BEAT))
            }
            layers += layer(src, energy, top = true, hit = hit, build = build)
            used += src
        }
        // Sometimes a mask layer carves the base (waves through a spectrum, drifting shadows over a wash...).
        if (layers.size < 3 && energy != Energy.CALM && chance(0.2f)) {
            val options = listOf(Source.WAVES, Source.NOISE).filter { it !in used }
            if (options.isNotEmpty()) layers += layer(pick(options), energy, top = true, hit = Hit.BEAT).copy(blend = Blend.MASK)
        }
        val (palette, harmony, hueBucket) = palette(keyClass, preferredPalettes, energy)
        val symmetry = when (energy) {
            Energy.CALM -> pick(listOf(1, 1, 2))
            Energy.GROOVE -> pick(listOf(1, 2, 2, 3))
            Energy.PEAK -> pick(listOf(1, 2, 2, 3, 4))
        }
        val spread = if (devices > 1) pick(listOf(Spread.SAME, Spread.ALTERNATE, Spread.CHASE, Spread.OFFSET)) else Spread.SAME
        val trails = when (energy) { Energy.CALM -> 0.85f; Energy.GROOVE -> 0.62f; Energy.PEAK -> 0.45f } + (rnd.nextFloat() - 0.5f) * 0.2f
        return Genome(layers, symmetry, palette, harmony, spread, energy, trails, hueBucket)
    }

    private fun layer(src: Source, energy: Energy, top: Boolean, hit: Hit, build: Boolean = false): Layer {
        val e = energy.ordinal / 2f                                         // 0 calm .. 1 peak
        val tint = when {
            src == Source.STROBE -> Tint.WHITE
            src == Source.SPARKS && chance(0.35f) -> Tint.WHITE
            src == Source.SPECTRUM -> pick(listOf(Tint.FREQUENCY, Tint.FREQUENCY, Tint.POSITION, Tint.NOTES))
            else -> pick(listOf(Tint.POSITION, Tint.TIME, Tint.FREQUENCY, Tint.NOTES, Tint.POSITION))
        }
        val blend = if (!top) Blend.ADD else pick(listOf(Blend.ADD, Blend.SCREEN, Blend.MAX))
        val speed = (0.35f + e * 0.9f + rnd.nextFloat() * 0.6f) * (if (build) 1.3f else 1f)
        val level = if (top) 0.75f + rnd.nextFloat() * 0.25f else 0.8f + rnd.nextFloat() * 0.2f
        return Layer(
            source = src, map = pick(SpaceMap.entries), blend = blend, hit = hit, tint = tint, speed = speed,
            density = (0.2f + e * 0.4f + rnd.nextFloat() * 0.4f).coerceIn(0f, 1f),
            width = rnd.nextFloat(), level = if (src == Source.STROBE) level * 0.7f else level,
            reverse = chance(0.5f), hueOffset = rnd.nextFloat() * 0.3f, mods = mods(src, energy),
        )
    }

    private fun mods(src: Source, energy: Energy): List<Mod> {
        val n = when (energy) { Energy.CALM -> rnd.nextInt(2) + 1; Energy.GROOVE -> rnd.nextInt(2) + 1; Energy.PEAK -> rnd.nextInt(3) + 1 }
        val params = when (src) {
            Source.SPECTRUM, Source.WASH -> listOf(Param.LEVEL, Param.HUE, Param.SHIFT, Param.WIDTH)
            Source.STROBE -> listOf(Param.LEVEL)
            else -> Param.entries
        }
        val signals = when (energy) {
            Energy.CALM -> listOf(Signal.BASS, Signal.ENERGY, Signal.LFO, Signal.BRIGHT, Signal.MID, Signal.HIGH)
            else -> Signal.entries
        }
        val out = ArrayList<Mod>()
        repeat(n) {
            val p = pick(params)
            if (out.none { it.param == p }) out += Mod(p, pick(signals), 0.25f + rnd.nextFloat() * 0.6f)
        }
        return out
    }
}
