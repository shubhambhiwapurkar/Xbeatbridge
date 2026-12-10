package app.beatbridge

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
}

/** Everything an effect may read while drawing one frame. */
class FxContext {
    var f: AudioFrame = AudioFrame.SILENT
    var dt = 0.02f
    var time = 0f
    var speed = 1f                    // 0.25..2.5 multiplier
    var palette: Palette = Palettes.all[0]
    var paletteShift = 0f
    val rnd = java.util.Random(7)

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
