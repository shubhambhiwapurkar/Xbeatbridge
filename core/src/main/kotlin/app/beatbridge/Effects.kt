package app.beatbridge

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** How intense an effect feels; Auto Show picks effects that match the music's energy. */
enum class Energy { CALM, GROOVE, PEAK }

enum class Effect(val label: String, val blurb: String, val energy: Energy, val make: () -> Fx) {
    SPECTRUM("Spectrum", "Every frequency gets its own colour", Energy.GROOVE, { SpectrumFx() }),
    WAVELENGTH("Wavelength", "Flowing colours lit by the spectrum", Energy.CALM, { WavelengthFx() }),
    ENERGY("Energy", "Bass, mids and highs fill the strip", Energy.GROOVE, { EnergyFx() }),
    POWER("Power", "Bass bar with sparks on the highs", Energy.PEAK, { PowerFx() }),
    SCROLL("Scroll", "The music flows along the strip", Energy.GROOVE, { ScrollFx() }),
    BANDS("Bands", "Equaliser blocks", Energy.GROOVE, { BandsFx() }),
    PITCH("Pitch glow", "Colour follows the melody", Energy.CALM, { PitchFx() }),
    SHOCKWAVE("Shockwave", "Every kick sends out a wave", Energy.PEAK, { ShockwaveFx() }),
    RIPPLES("Ripples", "Drops of light ripple outwards", Energy.PEAK, { RippleFx() }),
    PULSE("Beat pulse", "Whole strip jumps colour on the beat", Energy.PEAK, { PulseFx() }),
    STROBE("Strobe", "Hard flashes on every beat", Energy.PEAK, { StrobeFx() }),
    FLOW("Gradient flow", "Moves faster as it gets louder", Energy.CALM, { FlowFx() }),
    FIRE("Fire", "Flames fed by the bass", Energy.GROOVE, { FireFx() }),
    SPARKLE("Sparkle", "Glitter on the hi-hats", Energy.GROOVE, { SparkleFx() }),
    METEORS("Meteors", "Comets fired on the beat", Energy.PEAK, { MeteorFx() }),
    RAIN("Rain", "Drops of colour, heavier when loud", Energy.GROOVE, { RainFx() }),
    LAVA("Lava lamp", "Slow glowing blobs", Energy.CALM, { LavaFx() }),
    VU("VU meter", "Classic level meter with peak hold", Energy.GROOVE, { VuFx() }),
    SCANNER("Scanner", "A beam sweeping back and forth", Energy.GROOVE, { ScannerFx() }),
    MARCHING("Marching", "Colour blocks marching to the beat", Energy.GROOVE, { MarchingFx() }),
    STARFIELD("Starfield", "Twinkling stars", Energy.CALM, { StarfieldFx() }),
    PLASMA("Plasma", "Liquid colour waves", Energy.CALM, { PlasmaFx() }),
    CHASE("Beat chase", "Blocks of light step along with the beat", Energy.GROOVE, { ChaseFx() }),
    KALEIDO("Kaleidoscope", "Mirrored colour tiles that pump with the kick", Energy.GROOVE, { KaleidoFx() }),
    HEARTBEAT("Heartbeat", "Every kick thumps out from the centre", Energy.PEAK, { HeartbeatFx() }),
    FIREWORKS("Fireworks", "Snares launch rockets that burst into sparks", Energy.PEAK, { FireworksFx() }),
    WATERFALL("Waterfall", "The melody's colour pours down the strip", Energy.GROOVE, { WaterfallFx() }),
    GLITCH("Glitch", "Digital blocks flicker on the hi-hats and snares", Energy.PEAK, { GlitchFx() }),
    CENTRE("Centre spectrum", "Bass in the middle, treble at the ends", Energy.GROOVE, { CentreFx() }),
    BREATHE("Breathe", "The whole strip breathes once a bar", Energy.CALM, { BreatheFx() }),
    STROBE_CHASE("Strobe chase", "White bars racing in 16th notes", Energy.PEAK, { StrobeChaseFx() }),
    COMETS("Twin comets", "Comets fly in from both ends and crash in the middle on the next beat", Energy.PEAK, { CometsFx() }),
    DRUMS("Drum kit", "Kick in the centre, snare around it, hi-hats at the ends", Energy.GROOVE, { DrumsFx() }),
    AURORA("Aurora", "Slow curtains of northern lights", Energy.CALM, { AuroraFx() }),
    // Game mode (Trait.GAME: Auto Show never picks these for music).
    SPEED("Speed lines", "Game: a rev bar from the centre and road dashes rushing past", Energy.PEAK, { SpeedFx() }),
    AMBIENT("Game ambience", "Game: a calm glow that follows the game's sound", Energy.CALM, { AmbientFx() }),
    POLICE("Police lights", "Game: red and blue flashers, in time with the siren", Energy.PEAK, { PoliceFx() }),
}

/** Everything an effect may read while drawing one frame. */
class FxContext {
    var f: AudioFrame = AudioFrame.SILENT
    var dt = 0.02f
    var time = 0f
    var speed = 1f                    // 0.25..2.5 multiplier
    var palette: Palette = Palettes.all[0]
    var paletteShift = 0f
    /** False when the listener turned strobes off: effects then use colour instead of white flashes. */
    var flashes = true
    /** Game mode: engine revs 0..1, siren 0..1 and the police-light phase 0..1 (see [GameDirector]). */
    var rpm = 0f
    var siren = 0f
    var sirenPhase = 0f
    /** True when the engine mirrors the strip (pixel 0 is the physical centre): centre-out effects start at 0. */
    var mirrored = false
    val rnd = java.util.Random(7)

    /** Seconds per beat (falls back to 120 BPM while the tempo is unknown). */
    val beatSeconds get() = if (f.tempoConfidence >= BeatTracker.CONFIDENT && f.bpm > 0f) 60f / f.bpm else 0.5f

    val vol get() = f.volumeSmooth / 255f
    fun col(t: Float, v: Float, out: FloatArray, i: Int) = palette.sample(t + paletteShift, v, out, i)
    fun add(t: Float, v: Float, out: FloatArray, i: Int) = palette.add(t + paletteShift, v, out, i)
    fun rand() = rnd.nextFloat()

    /** Spectrum level 0..1 at position [x] 0..1 (bass at 0). */
    fun band(x: Float): Float {
        val p = x.coerceIn(0f, 1f) * (AudioAnalyzer.NUM_BANDS - 1)
        val b0 = floor(p).toInt()
        val b1 = min(b0 + 1, AudioAnalyzer.NUM_BANDS - 1)
        val t = p - b0
        return (f.bands[b0] * (1 - t) + f.bands[b1] * t) / 254f
    }
}

/** One effect. [render] draws into [out] (RGB floats, 3 per pixel, already zeroed). */
abstract class Fx {
    abstract fun render(c: FxContext, out: FloatArray, n: Int)
    protected fun pos(i: Int, n: Int) = if (n <= 1) 0f else i / (n - 1f)
    protected fun addWhite(out: FloatArray, i: Int, v: Float) {
        out[i * 3] += v; out[i * 3 + 1] += v; out[i * 3 + 2] += v
    }
}

private class SpectrumFx : Fx() {
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        for (i in 0 until n) { val x = pos(i, n); c.col(x * 0.85f, c.band(x), out, i) }
    }
}

private class WavelengthFx : Fx() {
    private var phase = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        phase += c.dt * 0.08f * c.speed
        for (i in 0 until n) {
            val x = pos(i, n)
            c.col(x + phase, 0.06f + 0.94f * c.band(x).pow(0.8f), out, i)
        }
    }
}

private class EnergyFx : Fx() {
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        val levels = floatArrayOf(c.f.bass, c.f.mid, c.f.high)
        val tones = floatArrayOf(0f, 0.36f, 0.68f)
        for (i in 0 until n) {
            val x = pos(i, n)
            for (k in 0..2) {
                val lit = levels[k].pow(1.5f)
                val edge = ((lit - x) * n * 0.5f).coerceIn(0f, 1f)     // soft, 2-pixel edge
                if (edge > 0f) c.add(tones[k], edge * 0.8f, out, i)
            }
        }
    }
}

private class PowerFx : Fx() {
    private val sparks = ArrayList<FloatArray>()   // pos, life
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        val len = c.f.bass.pow(1.3f)
        for (i in 0 until n) {
            val x = pos(i, n)
            val edge = ((len - x) * n * 0.5f).coerceIn(0f, 1f)
            if (edge > 0f) c.col(x * 0.5f + c.time * 0.05f * c.speed, edge * (1f - 0.5f * x / max(len, 0.01f)), out, i)
        }
        val spawn = c.f.high * c.f.high * c.dt * 40f * max(1f, n / 60f) + if (c.f.beat) 2f else 0f
        var s = spawn
        while (s > 0f) { if (c.rand() < s) sparks += floatArrayOf(c.rand(), 1f); s -= 1f }
        val it = sparks.iterator()
        while (it.hasNext()) {
            val sp = it.next()
            sp[1] -= c.dt * 4f
            if (sp[1] <= 0f) { it.remove(); continue }
            val i = (sp[0] * (n - 1)).toInt().coerceIn(0, n - 1)
            addWhite(out, i, sp[1] * 0.9f)
        }
    }
}

private class ScrollFx : Fx() {
    private var hist = FloatArray(0)
    private var acc = 0f
    private val tmp = FloatArray(3)
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (hist.size != n * 3) hist = FloatArray(n * 3)
        acc += c.dt * 60f * c.speed * (0.6f + c.vol)
        val steps = acc.toInt()
        acc -= steps
        repeat(min(steps, n)) {
            for (i in n - 1 downTo 1) for (k in 0..2) hist[i * 3 + k] = hist[(i - 1) * 3 + k] * 0.985f
        }
        hist[0] = 0f; hist[1] = 0f; hist[2] = 0f
        c.col(0f, c.f.bass * c.f.bass, tmp, 0); for (k in 0..2) hist[k] += tmp[k]
        c.col(0.4f, c.f.mid * c.f.mid, tmp, 0); for (k in 0..2) hist[k] += tmp[k]
        c.col(0.75f, c.f.high * c.f.high, tmp, 0); for (k in 0..2) hist[k] += tmp[k]
        System.arraycopy(hist, 0, out, 0, n * 3)
    }
}

private class BandsFx : Fx() {
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        val blocks = max(1, min(8, n / 3))
        val per = AudioAnalyzer.NUM_BANDS / blocks
        for (i in 0 until n) {
            val bp = i.toFloat() * blocks / n
            val b = bp.toInt().coerceIn(0, blocks - 1)
            val p = bp - b
            var lvl = 0
            for (k in b * per until min((b + 1) * per, AudioAnalyzer.NUM_BANDS)) lvl = max(lvl, c.f.bands[k])
            val level = lvl / 254f
            val edge = ((level - p) * (n / blocks.toFloat()) * 0.6f).coerceIn(0f, 1f)
            if (p < 0.92f) c.col(b / blocks.toFloat(), edge, out, i)
        }
    }
}

private class PitchFx : Fx() {
    private var tone = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (c.vol > 0.05f) {
            val target = ((ln(c.f.majorPeakHz.coerceIn(80f, 8000f)) - ln(80f)) / (ln(8000f) - ln(80f)))
            tone += (target - tone) * min(1f, c.dt * 4f)
        }
        for (i in 0 until n) {
            val x = pos(i, n)
            c.col(tone + x * 0.15f, c.vol * (0.35f + 0.65f * (1f - x * 0.5f)), out, i)
        }
    }
}

private class ShockwaveFx : Fx() {
    private val waves = ArrayList<FloatArray>()   // pos, colour, strength
    private var tone = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (c.f.beat) { tone += 0.13f; waves += floatArrayOf(0f, tone, 0.6f + 0.4f * c.f.bass) }
        val it = waves.iterator()
        while (it.hasNext()) {
            val w = it.next()
            w[0] += c.dt * 0.9f * c.speed
            w[2] *= exp(-c.dt * 1.2f)
            if (w[0] > 1.3f || w[2] < 0.02f) it.remove()
        }
        for (i in 0 until n) {
            val x = pos(i, n)
            c.col(tone, c.f.bass * 0.12f, out, i)
            for (w in waves) {
                val k = max(0f, 1f - abs(x - w[0]) / 0.12f) * w[2]
                if (k > 0f) c.add(w[1], k, out, i)
            }
        }
    }
}

private class RippleFx : Fx() {
    private val rings = ArrayList<FloatArray>()   // centre, radius, colour, strength
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (c.f.beat) repeat(2) { rings += floatArrayOf(c.rand(), 0f, c.rand(), 1f) }
        if (c.f.high > 0.85f && c.rand() < c.dt * 6f) rings += floatArrayOf(c.rand(), 0f, c.rand(), 0.6f)
        val it = rings.iterator()
        while (it.hasNext()) {
            val r = it.next()
            r[1] += c.dt * 0.45f * c.speed
            r[3] *= exp(-c.dt * 1.8f)
            if (r[3] < 0.03f) it.remove()
        }
        val w = max(0.025f, 1.5f / n)
        for (i in 0 until n) {
            val x = pos(i, n)
            for (r in rings) {
                val k = max(0f, 1f - abs(abs(x - r[0]) - r[1]) / w) * r[3]
                if (k > 0f) c.add(r[2], k, out, i)
            }
        }
    }
}

private class PulseFx : Fx() {
    private var tone = 0f
    private var level = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (c.f.beat) { tone += 0.17f; level = 1f }
        level = max(c.vol * 0.5f, level * exp(-c.dt * 5f * c.speed))
        for (i in 0 until n) {
            val x = pos(i, n)
            c.col(tone + x * 0.1f, level * (1f - 0.35f * x), out, i)
        }
    }
}

private class StrobeFx : Fx() {
    private var flash = 0f
    private var tone = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (c.f.beat) { flash = 1f; tone += 0.11f }
        flash *= exp(-c.dt * 16f * c.speed)
        for (i in 0 until n) {
            c.col(tone, flash * 0.5f, out, i)
            addWhite(out, i, flash * 0.6f)
        }
    }
}

private class FlowFx : Fx() {
    private var phase = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        phase += c.dt * (0.04f + c.vol * 0.5f) * c.speed + if (c.f.beat) 0.03f else 0f
        val v = 0.15f + 0.85f * c.vol
        for (i in 0 until n) c.col(pos(i, n) * 0.8f + phase, v, out, i)
    }
}

private class FireFx : Fx() {
    private var heat = FloatArray(0)
    private var acc = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (heat.size != n) heat = FloatArray(n)
        acc += c.dt * 60f * c.speed
        val steps = min(acc.toInt(), 4)
        acc -= acc.toInt()
        repeat(steps) {
            val cooling = (55f * (1.4f - c.vol)) * 10f / max(n, 1) + 2f
            for (i in 0 until n) heat[i] = max(0f, heat[i] - c.rand() * cooling / 255f)
            for (k in n - 1 downTo 2) heat[k] = (heat[k - 1] + heat[k - 2] * 2f) / 3f
            if (c.rand() < 0.25f + 0.75f * c.f.bass) {
                val y = (c.rand() * min(7, n)).toInt()
                heat[y] = min(1f, heat[y] + 0.55f + 0.35f * c.rand())
            }
        }
        if (c.f.beat) for (y in 0 until min(4, n)) heat[y] = 1f
        for (i in 0 until n) c.col(heat[i] * 0.55f, heat[i].pow(1.2f), out, i)
    }
}

private class SparkleFx : Fx() {
    private val sparks = ArrayList<FloatArray>()   // pos, life, colour
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        var s = (c.f.high * c.f.high * 40f * c.dt * c.speed + if (c.f.beat) 6f else 0f) * max(1f, n / 60f)
        while (s > 0f) { if (c.rand() < s) sparks += floatArrayOf(c.rand(), 1f, c.rand()); s -= 1f }
        for (i in 0 until n) c.col(pos(i, n) + c.time * 0.02f, 0.05f + 0.2f * c.vol, out, i)
        val it = sparks.iterator()
        while (it.hasNext()) {
            val sp = it.next()
            sp[1] -= c.dt * 3f
            if (sp[1] <= 0f) { it.remove(); continue }
            val i = (sp[0] * (n - 1)).toInt().coerceIn(0, n - 1)
            c.add(sp[2], sp[1] * sp[1], out, i)
            addWhite(out, i, 0.35f * sp[1] * sp[1])
        }
    }
}

private class MeteorFx : Fx() {
    private val meteors = ArrayList<FloatArray>()   // pos, speed, colour
    private var sinceBeat = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        sinceBeat += c.dt
        if (c.f.beat || (sinceBeat > 1f && c.vol > 0.3f)) {
            sinceBeat = 0f
            meteors += floatArrayOf(0f, 0.6f + 0.6f * c.rand(), c.rand())
        }
        val it = meteors.iterator()
        while (it.hasNext()) {
            val m = it.next()
            m[0] += m[1] * c.dt * c.speed
            if (m[0] > 1.25f) it.remove()
        }
        val tail = 0.18f
        for (i in 0 until n) {
            val x = pos(i, n)
            for (m in meteors) {
                val d = m[0] - x
                if (d in 0f..tail) {
                    val k = (1f - d / tail).pow(2f)
                    c.add(m[2], k, out, i)
                    if (d < 1.5f / n) addWhite(out, i, 0.5f)
                }
            }
        }
    }
}

private class RainFx : Fx() {
    private val drops = ArrayList<FloatArray>()   // pos, life, colour
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        var s = (c.vol * 25f * c.dt * c.speed + if (c.f.beat) 3f else 0f) * max(1f, n / 60f)
        while (s > 0f) { if (c.rand() < s) drops += floatArrayOf(c.rand(), 1f, c.rand()); s -= 1f }
        val it = drops.iterator()
        while (it.hasNext()) {
            val d = it.next()
            d[1] -= c.dt * 1.5f
            if (d[1] <= 0f) it.remove()
        }
        for (i in 0 until n) {
            val x = pos(i, n)
            for (d in drops) {
                val k = max(0f, 1f - abs(x - d[0]) * n / 1.5f) * d[1]
                if (k > 0f) c.add(d[2], k, out, i)
            }
        }
    }
}

private class LavaFx : Fx() {
    private var t = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        t += c.dt * c.speed * (0.5f + c.vol)
        val bright = 0.25f + 0.75f * c.vol
        for (i in 0 until n) {
            val x = pos(i, n)
            val v = (sin(x * 6f + t * 0.7f) + 0.6f * sin(x * 13f - t * 1.1f) + 0.8f * sin(x * 3.1f + t * 0.3f + sin(t * 0.2f) * 2f)) / 4.8f + 0.5f
            val blob = ((v - 0.45f) * 3f).coerceIn(0f, 1f)
            c.col(v * 0.6f + t * 0.01f, bright * (0.2f + 0.8f * blob), out, i)
        }
    }
}

private class VuFx : Fx() {
    private var peak = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        val level = c.vol
        peak = max(peak - c.dt * 0.4f, level)
        val pk = (peak * (n - 1)).toInt()
        for (i in 0 until n) {
            val x = pos(i, n)
            val edge = ((level - x) * n * 0.5f).coerceIn(0f, 1f)
            c.col(x * 0.7f, 0.04f + 0.96f * edge, out, i)
        }
        if (peak > 0.02f) addWhite(out, pk.coerceIn(0, n - 1), 0.8f)
    }
}

private class ScannerFx : Fx() {
    private var phase = 0f
    private var trail = FloatArray(0)
    private var tone = 0f
    private val tmp = FloatArray(3)
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (trail.size != n * 3) trail = FloatArray(n * 3)
        phase += c.dt * c.speed * (0.4f + c.vol * 1.2f)
        if (c.f.beat) tone += 0.09f
        val p = abs((phase % 2f) - 1f)                  // bounces 1 → 0 → 1
        val width = 0.04f + c.f.bass * 0.12f
        val fade = exp(-c.dt * 6f)
        for (k in trail.indices) trail[k] *= fade
        for (i in 0 until n) {
            val k = max(0f, 1f - abs(pos(i, n) - p) / width)
            if (k > 0f) {
                c.col(tone, k * (0.4f + 0.6f * c.vol), tmp, 0)
                for (ch in 0..2) trail[i * 3 + ch] = max(trail[i * 3 + ch], tmp[ch])
            }
        }
        System.arraycopy(trail, 0, out, 0, n * 3)
    }
}

private class MarchingFx : Fx() {
    private var offset = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        val seg = max(3f, n / 12f)
        offset += c.dt * c.speed * (4f + c.vol * 20f) + if (c.f.beat) seg * 0.5f else 0f
        val v = 0.3f + 0.7f * c.vol
        for (i in 0 until n) {
            val s = (i + offset) / seg
            val inSeg = s - floor(s)
            if (inSeg < 0.7f) c.col(floor(s) * 0.17f, v * min(1f, (0.7f - inSeg) * seg * 0.7f), out, i)
        }
    }
}

private class StarfieldFx : Fx() {
    private var level = FloatArray(0)
    private var tone = FloatArray(0)
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (level.size != n) { level = FloatArray(n); tone = FloatArray(n) { c.rand() } }
        val chance = (c.f.mid * 0.6f + 0.1f) * c.dt * 8f * c.speed + if (c.f.beat) 0.05f else 0f
        val fade = exp(-c.dt * 2.5f)
        for (i in 0 until n) {
            level[i] *= fade
            if (c.rand() < chance * 0.3f) { level[i] = 1f; tone[i] = c.rand() }
            c.col(tone[i], level[i] * level[i] * (0.3f + 0.7f * c.vol), out, i)
        }
    }
}

private class PlasmaFx : Fx() {
    private var t = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        t += c.dt * c.speed * (0.3f + c.vol) + if (c.f.beat) 0.4f else 0f
        val bright = 0.25f + 0.75f * c.vol
        for (i in 0 until n) {
            val x = pos(i, n)
            val v = (sin(x * 8f + t) + sin(x * 3.3f - t * 1.4f) + sin((x + t * 0.1f) * 12f)) / 6f + 0.5f
            c.col(v + t * 0.02f, bright, out, i)
        }
    }
}


// ---- beat-aware effects (v3.1) -----------------------------------------------------------------

private class ChaseFx : Fx() {
    private var step = 0
    private var tone = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (c.f.beat) { step++; if (c.f.downbeat) tone += 0.19f }
        val blocks = if (n >= 48) 8 else 4
        val decay = 1f - 0.55f * c.f.beatPhase.coerceIn(0f, 1f)
        val v = 0.45f + 0.55f * c.vol
        for (i in 0 until n) {
            val b = i * blocks / n
            val d = ((step - b) % blocks + blocks) % blocks           // 0 = block lit on this beat
            val lvl = when (d) { 0 -> decay; 1 -> 0.3f; 2 -> 0.1f; else -> 0f }
            val inBlock = (i * blocks % n).toFloat() / n * blocks      // 0..1 across the block
            if (lvl > 0f && inBlock < 0.85f) c.col(tone + b * 0.07f, lvl * v, out, i)
        }
    }
}

private class KaleidoFx : Fx() {
    private var t = 0f
    private var pump = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        t += c.dt * c.speed * (0.25f + c.vol)
        pump = max(pump * exp(-c.dt * 6f), if (c.f.kick > 0f) c.f.kick else 0f)
        val bright = (0.3f + 0.7f * c.vol) * (0.5f + 0.5f * pump)
        for (i in 0 until n) {
            val x = pos(i, n)
            val fold = abs(((x * 4f) % 2f) - 1f)                        // four mirrored tiles
            val v = (sin(fold * 5f + t) + sin(fold * 9f - t * 1.3f)) / 4f + 0.5f
            c.col(v * 0.7f + t * 0.03f, bright * (0.35f + 0.65f * v), out, i)
        }
    }
}

private class HeartbeatFx : Fx() {
    private val thumps = ArrayList<FloatArray>()   // strength, age
    private var tone = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (c.f.kick > 0f || (c.f.beat && c.f.kick == 0f && thumps.isEmpty())) {
            thumps += floatArrayOf(max(c.f.kick, 0.6f), 0f); tone += 0.05f
        }
        val it = thumps.iterator()
        while (it.hasNext()) { val th = it.next(); th[1] += c.dt * c.speed; if (th[1] > 0.8f) it.remove() }
        for (i in 0 until n) {
            val d = abs(pos(i, n) - 0.5f) * 2f
            var lvl = c.f.bass * 0.12f
            for (th in thumps) {
                val reach = 0.2f + 0.8f * th[0] * (1f - exp(-th[1] * 14f))
                val edge = ((reach - d) * 8f).coerceIn(0f, 1f)
                lvl += edge * th[0] * exp(-th[1] * 5f)
            }
            c.col(tone + d * 0.25f, min(1f, lvl), out, i)
        }
    }
}

private class FireworksFx : Fx() {
    private val rockets = ArrayList<FloatArray>()  // pos, target, colour
    private val sparks = ArrayList<FloatArray>()   // pos, velocity, life, colour
    private var sinceLaunch = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        sinceLaunch += c.dt
        if (c.f.snare > 0f || c.f.downbeat || (sinceLaunch > 1.2f && c.f.kick > 0f)) {
            sinceLaunch = 0f
            rockets += floatArrayOf(0f, 0.35f + 0.55f * c.rand(), c.rand())
        }
        val rIt = rockets.iterator()
        while (rIt.hasNext()) {
            val r = rIt.next()
            r[0] += c.dt * 1.8f * c.speed
            if (r[0] >= r[1]) {
                rIt.remove()
                repeat(12) { sparks += floatArrayOf(r[1], (c.rand() - 0.5f) * 0.9f, 1f, r[2] + c.rand() * 0.1f) }
            }
        }
        val sIt = sparks.iterator()
        while (sIt.hasNext()) {
            val s = sIt.next()
            s[0] += s[1] * c.dt; s[1] *= exp(-c.dt * 2.5f); s[1] -= c.dt * 0.15f   // drag and a little gravity
            s[2] -= c.dt * 1.1f
            if (s[2] <= 0f || s[0] < 0f || s[0] > 1f) sIt.remove()
        }
        for (r in rockets) {
            val i = (r[0] * (n - 1)).toInt().coerceIn(0, n - 1)
            c.add(r[2], 0.6f, out, i); addWhite(out, i, 0.4f)
        }
        for (s in sparks) {
            val i = (s[0] * (n - 1)).toInt().coerceIn(0, n - 1)
            c.add(s[3], s[2] * s[2], out, i)
        }
    }
}

private class WaterfallFx : Fx() {
    private var hist = FloatArray(0)
    private var acc = 0f
    private var tone = 0f
    private val tmp = FloatArray(3)
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (hist.size != n * 3) hist = FloatArray(n * 3)
        if (c.vol > 0.05f) {
            val target = ((ln(c.f.majorPeakHz.coerceIn(80f, 6000f)) - ln(80f)) / (ln(6000f) - ln(80f))) * 0.6f + c.f.brightness * 0.4f
            tone += (target - tone) * min(1f, c.dt * 5f)
        }
        acc += c.dt * 40f * c.speed * (0.5f + c.vol)
        val steps = min(acc.toInt(), n)
        acc -= acc.toInt()
        repeat(steps) {
            for (i in n - 1 downTo 1) for (k in 0..2) hist[i * 3 + k] = hist[(i - 1) * 3 + k] * 0.99f
            c.col(tone, (c.vol.pow(1.2f) + if (c.f.kick > 0f) 0.3f else 0f).coerceAtMost(1f), tmp, 0)
            for (k in 0..2) hist[k] = tmp[k]
        }
        System.arraycopy(hist, 0, out, 0, n * 3)
    }
}

private class GlitchFx : Fx() {
    private val blocks = ArrayList<FloatArray>()   // start, length, colour (-1 = white), life
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        val trigger = c.f.hat > 0f || c.f.snare > 0f
        if (trigger) {
            val white = c.flashes && c.f.snare > 0f && c.rand() < 0.5f
            blocks += floatArrayOf(c.rand(), 0.04f + c.rand() * 0.2f, if (white) -1f else c.rand(), 0.1f + 0.15f * c.rand())
        }
        if (c.f.downbeat) blocks += floatArrayOf(0f, 1f, c.rand(), 0.08f)
        val it = blocks.iterator()
        while (it.hasNext()) { val b = it.next(); b[3] -= c.dt * c.speed; if (b[3] <= 0f) it.remove() }
        for (i in 0 until n) c.col(pos(i, n) * 0.3f, 0.04f + 0.08f * c.vol, out, i)
        for (b in blocks) {
            val i0 = (b[0] * n).toInt(); val i1 = min(n, i0 + max(1, (b[1] * n).toInt()))
            for (i in i0 until i1) {
                out[i * 3] = 0f; out[i * 3 + 1] = 0f; out[i * 3 + 2] = 0f
                if (b[2] < 0f) addWhite(out, i, 0.9f) else c.col(b[2], 1f, out, i)
            }
        }
    }
}

private class CentreFx : Fx() {
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        for (i in 0 until n) {
            val d = abs(pos(i, n) - 0.5f) * 2f
            c.col(d * 0.8f, c.band(d).pow(0.9f), out, i)
        }
    }
}

private class BreatheFx : Fx() {
    private var drift = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        drift += c.dt * 0.015f * c.speed
        val barPos = (c.f.beatInBar + c.f.beatPhase.coerceIn(0f, 1f)) / 4f
        val breath = 0.5f - 0.5f * kotlin.math.cos(2f * PI.toFloat() * barPos)
        val lvl = 0.12f + 0.88f * breath * (0.35f + 0.65f * c.vol)
        for (i in 0 until n) c.col(pos(i, n) * 0.3f + drift, lvl, out, i)
    }
}

private class StrobeChaseFx : Fx() {
    private var beats = 0
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (c.f.beat) beats++
        val q = beats * 4 + (c.f.beatPhase.coerceIn(0f, 0.999f) * 4f).toInt()     // 16th-note counter
        val sub = (c.f.beatPhase * 4f) % 1f
        val segs = 4
        val lit = q % segs
        val env = exp(-sub * 5f)
        for (i in 0 until n) {
            val s = i * segs / n
            if (s == lit || s == segs - 1 - lit) {
                if (c.flashes) addWhite(out, i, env * (0.5f + 0.5f * c.vol)) else c.col(s * 0.25f, env, out, i)
            }
        }
    }
}

private class CometsFx : Fx() {
    private val pairs = ArrayList<FloatArray>()   // progress 0..1 (reaches the centre at 1), colour
    private val impacts = ArrayList<FloatArray>() // life, colour
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (c.f.beat) pairs += floatArrayOf(0f, c.rand())
        val it = pairs.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p[0] += c.dt / c.beatSeconds                       // lands on the next beat
            if (p[0] >= 1f) { it.remove(); impacts += floatArrayOf(1f, p[1]) }
        }
        val iIt = impacts.iterator()
        while (iIt.hasNext()) { val im = iIt.next(); im[0] -= c.dt * 3f; if (im[0] <= 0f) iIt.remove() }
        for (i in 0 until n) {
            val x = pos(i, n)
            val d = abs(x - 0.5f) * 2f                          // 1 at the ends, 0 in the middle
            for (p in pairs) {
                val head = 1f - p[0]
                val behind = d - head                           // tail trails towards the ends
                if (behind in 0f..0.3f) c.add(p[1], (1f - behind / 0.3f).pow(2f), out, i)
            }
            for (im in impacts) {
                val k = max(0f, 1f - d / (0.15f + 0.4f * (1f - im[0]))) * im[0]
                if (k > 0f) { c.add(im[1], k, out, i); if (c.flashes) addWhite(out, i, k * 0.4f) }
            }
        }
    }
}

private class DrumsFx : Fx() {
    private var kick = 0f
    private var snare = 0f
    private val hats = ArrayList<FloatArray>()     // side (0/1), offset, life
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        kick = max(kick * exp(-c.dt * 7f * c.speed), c.f.kick)
        snare = max(snare * exp(-c.dt * 9f * c.speed), c.f.snare)
        if (c.f.hat > 0f) hats += floatArrayOf(if (c.rand() < 0.5f) 0f else 1f, c.rand() * 0.14f, c.f.hat)
        val it = hats.iterator()
        while (it.hasNext()) { val h = it.next(); h[2] -= c.dt * 6f; if (h[2] <= 0f) it.remove() }
        for (i in 0 until n) {
            val x = pos(i, n)
            val d = abs(x - 0.5f)
            when {
                d < 0.16f -> c.col(0.02f, 0.05f + 0.95f * kick, out, i)
                d < 0.34f -> {
                    c.col(0.45f, 0.03f + 0.9f * snare, out, i)
                    if (c.flashes) addWhite(out, i, snare * 0.3f)
                }
                else -> c.col(0.8f, 0.03f * c.vol, out, i)
            }
        }
        for (h in hats) {
            val x = if (h[0] < 0.5f) h[1] else 1f - h[1]
            val i = (x * (n - 1)).toInt().coerceIn(0, n - 1)
            c.add(0.8f, h[2], out, i); addWhite(out, i, 0.3f * h[2])
        }
    }
}

private class AuroraFx : Fx() {
    private var t = 0f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        t += c.dt * c.speed * (0.2f + 0.5f * c.vol)
        val bright = 0.2f + 0.8f * max(c.f.mid, c.vol)
        for (i in 0 until n) {
            val x = pos(i, n)
            for (l in 0..2) {
                val v = (sin(x * (3f + l * 2.3f) + t * (0.6f + 0.35f * l) + l * 2f) * 0.5f + 0.5f) *
                    (sin(x * (1.3f + l) - t * (0.3f + 0.2f * l)) * 0.5f + 0.5f)
                c.add(l * 0.3f + t * 0.01f, v * v * bright * 0.8f, out, i)
            }
        }
    }
}

// ---- game mode -------------------------------------------------------------------------------

/** Cool → hot colour for a rev counter: cyan, green, yellow, orange, red, white-hot at the limiter. */
private fun revColour(x: Float, out: FloatArray) {
    val stops = arrayOf(
        floatArrayOf(0f, 0.55f, 1f), floatArrayOf(0f, 1f, 0.45f), floatArrayOf(1f, 0.9f, 0f),
        floatArrayOf(1f, 0.45f, 0f), floatArrayOf(1f, 0.05f, 0f), floatArrayOf(1f, 0.6f, 0.6f),
    )
    val p = x.coerceIn(0f, 1f) * (stops.size - 1)
    val a = min(p.toInt(), stops.size - 2)
    val t = p - a
    for (c in 0..2) out[c] = stops[a][c] * (1 - t) + stops[a + 1][c] * t
}

/**
 * Speed lines: a rev bar grows out from the centre with the engine (cool at idle, hot near the
 * limiter) while road dashes stream outwards, faster the harder it revs. Without game mode the
 * loudness stands in for the revs.
 */
private class SpeedFx : Fx() {
    private var road = 0f
    private var revs = 0f
    private val tmp = FloatArray(3)
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        val target = if (c.rpm > 0.01f) c.rpm else c.vol
        revs += (target - revs) * min(1f, c.dt / 0.08f)
        road += c.dt * c.speed * (0.4f + 3.6f * revs)
        // Mirrored, the engine already puts pixel 0 in the middle of the strip.
        val half = if (c.mirrored) (n - 1).toFloat() else (n - 1) / 2f
        val bar = 0.08f + 0.92f * revs                        // half-length of the bar, 0..1
        revColour(revs, tmp)
        for (i in 0 until n) {
            val d = if (half <= 0f) 0f else if (c.mirrored) i / half else abs(i - half) / half    // 0 in the centre, 1 at the ends
            // Dashes: 6 per half, 40 % duty, moving outwards.
            val ph = (d * 6f - road).let { it - floor(it) }
            val dash = if (ph < 0.4f) (0.15f + 0.35f * revs) * (0.4f + 0.6f * d) else 0f
            if (dash > 0f) c.add(0.2f + d * 0.3f, dash, out, i)
            val edge = ((bar - d) * half * 0.5f + 0.5f).coerceIn(0f, 1f)
            if (edge > 0f) {
                val k = edge * (0.55f + 0.45f * d / max(bar, 0.01f))      // brighter towards the tip
                out[i * 3] = max(out[i * 3], tmp[0] * k); out[i * 3 + 1] = max(out[i * 3 + 1], tmp[1] * k); out[i * 3 + 2] = max(out[i * 3 + 2], tmp[2] * k)
            }
        }
        if (revs > 0.92f && c.flashes && (c.time * 12f).toInt() % 2 == 0) {      // limiter blink at the tips
            val tip = max(1, (n * 0.03f).toInt())
            for (j in 0 until min(tip, n)) { addWhite(out, n - 1 - j, 0.5f); if (!c.mirrored) addWhite(out, j, 0.5f) }
        }
    }
}

/** Game ambience: a slow, soft glow; louder sound lifts it, brighter sound shifts the colour. */
private class AmbientFx : Fx() {
    private var t = 0f
    private var level = 0f
    private var tone = 0.5f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        level += (c.vol - level) * min(1f, c.dt / 0.6f)
        tone += (c.f.brightness - tone) * min(1f, c.dt / 1.5f)
        t += c.dt * c.speed * (0.05f + 0.15f * level)
        val bright = 0.2f + 0.6f * level
        for (i in 0 until n) {
            val x = pos(i, n)
            val swell = 0.75f + 0.25f * sin(x * 4.1f + t * 2.3f) * sin(x * 1.7f - t * 1.1f)
            c.col(tone * 0.6f + x * 0.25f + t * 0.05f, bright * swell, out, i)
        }
    }
}

/**
 * Police lights: the two halves flash red and blue in turn, three quick bursts each, at the
 * siren's pace when game mode hears one (else ~1.5 cycles a second). Without strobes it pulses.
 */
private class PoliceFx : Fx() {
    private var phase = 0f
    private var lastSiren = -1f
    override fun render(c: FxContext, out: FloatArray, n: Int) {
        if (c.siren > 0.05f && lastSiren >= 0f) {
            var d = c.sirenPhase - lastSiren
            if (d < 0f) d += 1f
            phase += d
        } else phase += c.dt * 1.5f * c.speed
        lastSiren = if (c.siren > 0.05f) c.sirenPhase else -1f
        phase -= floor(phase)
        val redSide = phase < 0.5f
        val p = (phase * 2f) % 1f                                 // 0..1 through this side's turn
        val k = if (c.flashes) { val b = (p * 6f).toInt(); if (b % 2 == 0 && b < 5) 1f else 0.06f }
            else 0.25f + 0.75f * sin(PI.toFloat() * p)
        val half = n / 2
        for (i in 0 until n) {
            val left = i < half || n == 1
            val lit = if (left == redSide) k else 0.04f
            if (left) { out[i * 3] += lit; out[i * 3 + 2] += lit * 0.04f } else { out[i * 3 + 2] += lit; out[i * 3] += lit * 0.04f; out[i * 3 + 1] += lit * 0.12f }
        }
    }
}
