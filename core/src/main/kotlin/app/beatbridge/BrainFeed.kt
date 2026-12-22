package app.beatbridge

import kotlin.math.max
import kotlin.math.min

/**
 * History for the Brain panel, shared by the phone and the PC: a scrolling spectrogram, the
 * energy curve, drum hits that glow and fade, the beat and bar position. Feed it every frame
 * the screen gets ([push]); read it from the same thread when drawing.
 *
 * It takes the richer data from [BrainSnapshot] (mel bands, chroma, drums) when the show
 * provides it and falls back to the plain [AudioFrame] (16 GEQ bands) otherwise.
 */
class BrainFeed(val columns: Int = 180) {
    /** Rows in the spectrogram (bands), fixed once the first frame arrives. */
    var rows = 0; private set
    /** Spectrogram cells 0..1, [columns] × [rows], ring buffer by column. */
    private var cells = FloatArray(0)
    private var head = 0            // next column to write
    var filled = 0; private set
    /** Energy 0..1 per column (same ring as the spectrogram). */
    private val energyRing = FloatArray(columns)
    /** Decaying glow 0..1 per drum. */
    var kick = 0f; private set
    var snare = 0f; private set
    var hat = 0f; private set
    var beatGlow = 0f; private set
    var beatPhase = 0f; private set
    var beatInBar = 0; private set
    var bpm = 0f; private set
    var tempoConfidence = 0f; private set
    var energy = 0f; private set
    /** Current chroma (12 pitch classes, 0..1, smoothed) and whether it is real. */
    val chroma = FloatArray(12)
    var hasChroma = false; private set
    var snapshot = BrainSnapshot(); private set
    var section = ""; private set

    fun clear() {
        cells.fill(0f); energyRing.fill(0f); head = 0; filled = 0
        kick = 0f; snare = 0f; hat = 0f; beatGlow = 0f; bpm = 0f; energy = 0f
        chroma.fill(0f); hasChroma = false; snapshot = BrainSnapshot(); section = ""
    }

    /**
     * One frame. [snap] is the show's Brain snapshot (or null), [fallbackSection] the section
     * label to show when the snapshot doesn't name one.
     */
    fun push(f: AudioFrame, snap: BrainSnapshot?, fallbackSection: String = "") {
        val s = snap ?: BrainSnapshot()
        snapshot = s
        val mel = s.mel
        val n = if (mel.isNotEmpty()) mel.size else f.bands.size
        if (n != rows) { rows = n; cells = FloatArray(columns * n); head = 0; filled = 0; energyRing.fill(0f) }
        val base = head * rows
        if (mel.isNotEmpty()) for (b in 0 until rows) cells[base + b] = mel[b].coerceIn(0f, 1f)
        else for (b in 0 until rows) cells[base + b] = f.bands[b] / 254f
        energy = if (s.energy > 0f) s.energy.coerceIn(0f, 1f) else f.volumeSmooth / 255f
        energyRing[head] = energy
        head = (head + 1) % columns
        filled = min(columns, filled + 1)

        kick = max(kick * 0.82f, max(s.kick, f.kick))
        snare = max(snare * 0.8f, max(s.snare, f.snare))
        hat = max(hat * 0.72f, max(s.hat, f.hat))
        beatGlow = if (f.beat) 1f else beatGlow * 0.85f
        beatPhase = f.beatPhase
        beatInBar = f.beatInBar
        bpm = if (s.bpm > 0f) s.bpm else f.bpm
        tempoConfidence = if (s.bpm > 0f) s.tempoConfidence else f.tempoConfidence
        section = s.section.ifEmpty { fallbackSection }
        if (s.chroma.size == 12) {
            hasChroma = true
            for (i in 0 until 12) chroma[i] = chroma[i] * 0.7f + s.chroma[i].coerceIn(0f, 1f) * 0.3f
        }
    }

    /** Spectrogram cell for column [c] (0 = oldest shown) and band [b] (0 = lowest). */
    fun cell(c: Int, b: Int): Float {
        if (c >= filled) return 0f
        val col = (head - filled + c + columns) % columns
        return cells[col * rows + b]
    }

    /** Energy for column [c] (0 = oldest shown). */
    fun energyAt(c: Int): Float {
        if (c >= filled) return 0f
        return energyRing[(head - filled + c + columns) % columns]
    }

    /** True when the tempo is clear enough to show a BPM. */
    val tempoSure get() = bpm > 0f && tempoConfidence >= BeatTracker.CONFIDENT

    /**
     * Writes the spectrogram into [out] as ARGB pixels, [columns] wide and [rows] high, newest
     * column on the right and the lowest band at the bottom. Returns false before any frame.
     */
    fun spectrogramPixels(out: IntArray): Boolean {
        if (rows == 0 || out.size < columns * rows) return false
        val pad = columns - filled
        for (x in 0 until columns) {
            for (b in 0 until rows) {
                val v = if (x < pad) 0f else cell(x - pad, b)
                out[(rows - 1 - b) * columns + x] = BrainStyle.heat(v)
            }
        }
        return true
    }
}

/** Colours, icons and wording for the Brain panel, shared by both apps (ARGB ints). */
object BrainStyle {
    const val BG = 0xFF0B0D12.toInt()
    const val SURFACE = 0xFF151922.toInt()
    const val SURFACE2 = 0xFF1F2430.toInt()
    const val STROKE = 0xFF2A3040.toInt()
    const val TEXT = 0xFFF1F3F8.toInt()
    const val DIM = 0xFF8E95A5.toInt()
    const val PINK = 0xFFFF3D7F.toInt()
    const val ORANGE = 0xFFFF8A3D.toInt()
    const val GREEN = 0xFF3DDC97.toInt()
    const val BLUE = 0xFF5AB8FF.toInt()
    const val PURPLE = 0xFFB57BFF.toInt()
    const val RED = 0xFFFF5C7A.toInt()
    const val YELLOW = 0xFFFFD166.toInt()

    val NOTES = arrayOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")

    fun color(k: BrainEvent.Kind): Int = when (k) {
        BrainEvent.Kind.SECTION -> PURPLE
        BrainEvent.Kind.LOOK -> ORANGE
        BrainEvent.Kind.MOVE -> PINK
        BrainEvent.Kind.DJ -> BLUE
        BrainEvent.Kind.DEVICE -> GREEN
        BrainEvent.Kind.GAME -> RED
    }

    fun icon(k: BrainEvent.Kind): String = when (k) {
        BrainEvent.Kind.SECTION -> "◆"
        BrainEvent.Kind.LOOK -> "✦"
        BrainEvent.Kind.MOVE -> "➜"
        BrainEvent.Kind.DJ -> "♫"
        BrainEvent.Kind.DEVICE -> "◎"
        BrainEvent.Kind.GAME -> "▲"
    }

    fun label(k: BrainEvent.Kind): String = when (k) {
        BrainEvent.Kind.SECTION -> "Music"
        BrainEvent.Kind.LOOK -> "New look"
        BrainEvent.Kind.MOVE -> "Move"
        BrainEvent.Kind.DJ -> "AI DJ"
        BrainEvent.Kind.DEVICE -> "Lights"
        BrainEvent.Kind.GAME -> "Game"
    }

    /** "now", "12 s", "3 min", "1 h". */
    fun ago(timeMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val s = ((nowMs - timeMs) / 1000).coerceAtLeast(0)
        return when {
            s < 3 -> "now"
            s < 60 -> "$s s"
            s < 3600 -> "${s / 60} min"
            else -> "${s / 3600} h"
        }
    }

    /** [s] on one line, cut to about [max] characters at a word. */
    fun excerpt(s: String, max: Int = 220): String {
        val one = s.replace(Regex("\\s+"), " ").trim()
        if (one.length <= max) return one
        val cut = one.lastIndexOf(' ', max).takeIf { it > max / 2 } ?: max
        return one.substring(0, cut) + "…"
    }

    /** Hue (0..1) of a pitch class around the wheel: C red, through the rainbow, B magenta. */
    fun noteHue(i: Int) = i / 12f

    /** Spectrogram colour map: near-black → violet → pink → orange → pale yellow. */
    fun heat(v: Float): Int {
        val x = v.coerceIn(0f, 1f)
        val stops = HEAT
        val pos = x * (stops.size - 1)
        val i = min(stops.size - 2, pos.toInt())
        return lerp(stops[i], stops[i + 1], pos - i)
    }
    private val HEAT = intArrayOf(
        0xFF0E1018.toInt(), 0xFF2A1748.toInt(), 0xFF6A1E7A.toInt(), 0xFFC22A6E.toInt(),
        0xFFFF5A4A.toInt(), 0xFFFFA23D.toInt(), 0xFFFFE9A8.toInt(),
    )

    fun lerp(a: Int, b: Int, t: Float): Int {
        val u = t.coerceIn(0f, 1f)
        fun ch(sh: Int) = (((a shr sh) and 0xFF) * (1 - u) + ((b shr sh) and 0xFF) * u).toInt() and 0xFF
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    fun alpha(c: Int, a: Float) = ((a.coerceIn(0f, 1f) * 255).toInt() shl 24) or (c and 0xFFFFFF)

    fun hsv(h: Float, s: Float, v: Float): Int {
        val hh = ((h % 1f) + 1f) % 1f * 6f
        val i = hh.toInt(); val f = hh - i
        val p = v * (1 - s); val q = v * (1 - s * f); val t = v * (1 - s * (1 - f))
        val (r, g, b) = when (i) { 0 -> Triple(v, t, p); 1 -> Triple(q, v, p); 2 -> Triple(p, v, t); 3 -> Triple(p, q, v); 4 -> Triple(t, p, v); else -> Triple(v, p, q) }
        return (0xFF shl 24) or ((r * 255).toInt() shl 16) or ((g * 255).toInt() shl 8) or (b * 255).toInt()
    }
}

/** The few drawing calls the Brain painters need; one adapter each for Android, Skia and tests. */
interface BrainGfx {
    fun rect(x: Float, y: Float, w: Float, h: Float, argb: Int)
    fun roundRect(x: Float, y: Float, w: Float, h: Float, r: Float, argb: Int)
    fun circle(cx: Float, cy: Float, r: Float, argb: Int)
    fun ring(cx: Float, cy: Float, r: Float, width: Float, argb: Int)
    /** Annular sector from [startDeg] clockwise over [sweepDeg] (0° = 12 o'clock). */
    fun sector(cx: Float, cy: Float, r0: Float, r1: Float, startDeg: Float, sweepDeg: Float, argb: Int)
    fun polyline(xs: FloatArray, ys: FloatArray, n: Int, width: Float, argb: Int)
    /** Closed area under a polyline down to [baseY]. */
    fun area(xs: FloatArray, ys: FloatArray, n: Int, baseY: Float, argb: Int)
    /** [align]: 0 left, 1 centre, 2 right; [y] is the baseline. */
    fun text(s: String, x: Float, y: Float, size: Float, argb: Int, bold: Boolean = false, align: Int = 0)
    /** Width of [s] when drawn with [text]. */
    fun measure(s: String, size: Float, bold: Boolean = false): Float
    /** Clip later drawing to a rounded rectangle until [unclip]. */
    fun clipRound(x: Float, y: Float, w: Float, h: Float, r: Float)
    fun unclip()
    /** ARGB pixels [pw] × [ph] scaled into the rectangle, smoothed. */
    fun image(px: IntArray, pw: Int, ph: Int, x: Float, y: Float, w: Float, h: Float, radius: Float)
}

/**
 * Keeps the decision feed alive for shows that don't log their own decisions (Classic Auto
 * Show, manual mode, WLED's own effects): logs a "New look" when the scene label changes,
 * unless the show logged a look itself in the last 20 s. One per screen.
 */
class SceneWatcher {
    private var last = ""
    private val own = ArrayDeque<BrainEvent>()

    fun observe(brain: Brain?, scene: String, nowMs: Long = System.currentTimeMillis()) {
        if (brain == null || scene.isBlank() || scene == last) return
        val first = last.isEmpty()
        last = scene
        val engine = brain.events(20).any {
            (it.kind == BrainEvent.Kind.LOOK || it.kind == BrainEvent.Kind.SECTION) && nowMs - it.timeMs < 20_000 && own.none { o -> o === it }
        }
        if (engine) return
        brain.log(scene, if (first) "What the show started with" else "The show changed scene", BrainEvent.Kind.LOOK)
        brain.events(1).lastOrNull()?.let { own.addLast(it); while (own.size > 16) own.removeFirst() }
    }
}

/** The Brain as JSON-ready maps, for the web remote (GET /api/brain). */
object BrainApi {
    fun json(brain: Brain?, scene: String = "", fallbackSection: String = "", limit: Int = 20, nowMs: Long = System.currentTimeMillis()): Map<String, Any?> {
        val s = brain?.snapshot ?: BrainSnapshot()
        fun hex(c: Int) = String.format("#%06X", c and 0xFFFFFF)
        return linkedMapOf(
            "look" to s.look.ifEmpty { scene },
            "layers" to s.layers,
            "section" to s.section.ifEmpty { fallbackSection },
            "bpm" to if (s.bpm > 0f && s.tempoConfidence >= BeatTracker.CONFIDENT) Math.round(s.bpm) else 0,
            "energy" to Math.round(s.energy * 100),
            "key" to s.key,
            "modulations" to s.modulations.map { mapOf("route" to it.first, "value" to Math.round(it.second * 100)) },
            "events" to brain?.events(limit).orEmpty().asReversed().map { e ->
                mapOf(
                    "agoMs" to (nowMs - e.timeMs).coerceAtLeast(0), "text" to e.text, "reason" to e.reason, "kind" to e.kind.name,
                    "label" to BrainStyle.label(e.kind), "icon" to BrainStyle.icon(e.kind), "color" to hex(BrainStyle.color(e.kind)),
                )
            },
        )
    }
}
