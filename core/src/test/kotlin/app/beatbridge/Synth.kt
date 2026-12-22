package app.beatbridge

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * A tiny drum machine for tests: renders kicks, snares, hi-hats, crashes, bass and pads at
 * known times, so the analyser's tempo, beat and drum detection can be checked against the
 * truth. Deterministic (fixed noise seed).
 */
class Synth(val rate: Int = 48000, seconds: Float) {
    val out = FloatArray((rate * seconds).toInt())
    private val rnd = java.util.Random(42)

    // Pitch sweeps 150 → 50 Hz: phase is the integral of 50 + 100·e^(−x/0.03).
    fun kick(t: Float, amp: Float = 0.8f) = hit(t, 0.35f) { x ->
        amp * exp(-x / 0.12f) * sin(2 * PI * (50f * x + 3f * (1 - exp(-x / 0.03f)))).toFloat()
    }

    fun snare(t: Float, amp: Float = 0.5f) {
        var lp = 0f
        hit(t, 0.25f) { x ->
            val n = rnd.nextFloat() * 2 - 1
            lp += (n - lp) * 0.5f                                    // gentle low-pass: energy 1–8 kHz
            amp * exp(-x / 0.07f) * (0.8f * lp + 0.4f * sin(2 * PI * 190 * x).toFloat())
        }
    }

    fun hat(t: Float, amp: Float = 0.22f) {
        var p1 = 0f; var p2 = 0f
        hit(t, 0.06f) { x ->
            val n = rnd.nextFloat() * 2 - 1
            val h = n - 2 * p1 + p2                                  // second difference: high-pass
            p2 = p1; p1 = n
            amp * 0.4f * exp(-x / 0.02f) * h
        }
    }

    fun crash(t: Float, amp: Float = 0.3f) {
        var p1 = 0f
        hit(t, 1.5f) { x -> val n = rnd.nextFloat() * 2 - 1; val h = n - p1; p1 = n; amp * exp(-x / 0.5f) * h }
    }

    /** Sustained tone (bass line or pad) from [t] for [len] seconds. */
    fun tone(t: Float, len: Float, hz: Float, amp: Float) = hit(t, len) { x ->
        val env = minOf(1f, x / 0.01f) * minOf(1f, (len - x) / 0.05f).coerceAtLeast(0f)
        amp * env * sin(2 * PI * hz * x).toFloat()
    }

    /** White noise rising from [amp0] to [amp1] with a brightening filter (a build-up riser). */
    fun riser(t: Float, len: Float, amp0: Float, amp1: Float) {
        var a = 0f; var b = 0f; var c = 0f
        hit(t, len) { x ->
            val p = x / len
            val k = 0.01f + 0.89f * p * p                            // filter opens up
            a += (rnd.nextFloat() * 2 - 1 - a) * k; b += (a - b) * k; c += (b - c) * k
            (amp0 + (amp1 - amp0) * p) * c / (0.3f + 0.7f * k)
        }
    }

    // ---- game sounds ------------------------------------------------------------------------

    /** A gunshot: a sharp broadband crack (~40 ms) with a short low thump and a quick room tail. */
    fun gunshot(t: Float, amp: Float = 0.9f) {
        var lp = 0f
        hit(t, 0.3f) { x ->
            val n = rnd.nextFloat() * 2 - 1
            lp += (n - lp) * 0.7f
            val crack = exp(-x / 0.018f) * n
            val body = exp(-x / 0.05f) * (0.6f * lp + 0.4f * sin(2 * PI * 120 * x).toFloat())
            amp * minOf(1f, x / 0.0008f) * (0.7f * crack + 0.5f * body)
        }
    }

    /** An explosion: a loud low-passed noise boom with a sub-bass drop, decaying over ~1.5 s. */
    fun explosion(t: Float, amp: Float = 0.9f) {
        var a = 0f; var b = 0f
        hit(t, 2.2f) { x ->
            val n = rnd.nextFloat() * 2 - 1
            a += (n - a) * 0.08f; b += (a - b) * 0.08f            // rumble: energy mostly below ~500 Hz
            val crack = exp(-x / 0.03f) * n * 0.4f
            val boom = exp(-x / 0.55f) * (b * 6f + 0.5f * sin(2 * PI * (45f * x + 0.6f * (1 - exp(-x / 0.1f)))).toFloat())
            amp * minOf(1f, x / 0.004f) * (crack + boom)
        }
    }

    /**
     * An engine from [t] for [len] seconds: a harmonic series (firing frequency and 5 overtones)
     * whose fundamental rises from [f0Start] to [f0End] through [gears] gears; at every shift the
     * pitch drops by 35 % within 0.1 s. Returns the shift times.
     */
    fun engine(t: Float, len: Float, f0Start: Float, f0End: Float, gears: Int = 3, amp: Float = 0.4f): List<Float> {
        val shifts = (1 until gears).map { t + len * it / gears }
        val per = len / gears
        var phase = 0.0
        var rough = 0f
        val s0 = (t * rate).toInt(); val n = (len * rate).toInt()
        for (i in 0 until n) {
            val x = i.toFloat() / rate
            val g = minOf(gears - 1, (x / per).toInt())
            val inGear = (x - g * per) / per                       // 0..1 through this gear
            val top = f0Start + (f0End - f0Start) * (g + 1f) / gears
            val prevTop = f0Start + (f0End - f0Start) * g.toFloat() / gears
            // Rev up through each gear; after a shift the revs start 35 % below the last gear's top.
            val lo = if (g == 0) f0Start else prevTop * 0.65f
            var f = lo + (top - lo) * inGear
            if (g > 0 && x - g * per < 0.1f) f = prevTop + (lo - prevTop) * ((x - g * per) / 0.1f)   // the drop itself, 0.1 s
            phase += 2 * PI * f / rate
            rough += ((rnd.nextFloat() * 2 - 1) - rough) * 0.05f
            var v = 0.0
            for (h in 1..6) v += sin(h * phase) / h
            val env = minOf(1f, x / 0.2f) * minOf(1f, (len - x) / 0.2f).coerceAtLeast(0f)
            val j = s0 + i
            if (j in out.indices) out[j] += amp * env * (0.8f * v.toFloat() * (1f + 0.15f * rough) + 0.08f * rough)
        }
        return shifts
    }

    /** A wailing siren from [t] for [len] seconds: a slightly square tone sweeping 700↔1600 Hz with a [period] s cycle. */
    fun siren(t: Float, len: Float, period: Float = 3f, amp: Float = 0.3f) {
        var phase = 0.0
        val s0 = (t * rate).toInt(); val n = (len * rate).toInt()
        for (i in 0 until n) {
            val x = i.toFloat() / rate
            val f = 1150f - 450f * kotlin.math.cos(2 * PI * x / period).toFloat()
            phase += 2 * PI * f / rate
            val v = sin(phase) + sin(3 * phase) / 5
            val env = minOf(1f, x / 0.1f) * minOf(1f, (len - x) / 0.1f).coerceAtLeast(0f)
            val j = s0 + i
            if (j in out.indices) out[j] += amp * env * v.toFloat()
        }
    }

    /** Ambience: soft pink-ish wind noise with a gentle swell, from [t] for [len] seconds. */
    fun ambience(t: Float, len: Float, amp: Float = 0.03f) {
        var a = 0f; var b = 0f
        hit(t, len) { x ->
            val n = rnd.nextFloat() * 2 - 1
            a += (n - a) * 0.1f; b += (a - b) * 0.3f
            amp * (0.7f + 0.3f * sin(2 * PI * x / 7f).toFloat()) * (b * 3f + 0.2f * n)
        }
    }

    /** Speech-like babble: band-limited noise in 0.15–0.4 s syllables with a wandering voiced pitch. */
    fun speech(t: Float, len: Float, amp: Float = 0.06f) {
        var x0 = 0f
        while (x0 < len - 0.2f) {
            val syl = 0.15f + 0.25f * rnd.nextFloat()
            val f0 = 110f + 60f * rnd.nextFloat()
            var lp = 0f
            hit(t + x0, syl) { x ->
                val env = sin(PI * x / syl).toFloat()
                val n = rnd.nextFloat() * 2 - 1
                lp += (n - lp) * 0.3f
                amp * env * (0.6f * sin(2 * PI * f0 * x).toFloat() + 0.3f * sin(2 * PI * 2 * f0 * x).toFloat() + 0.4f * lp)
            }
            x0 += syl + 0.05f + 0.2f * rnd.nextFloat()
        }
    }

    private inline fun hit(t: Float, len: Float, f: (Float) -> Float) {
        val s0 = (t * rate).toInt()
        val n = (len * rate).toInt()
        for (i in 0 until n) {
            val j = s0 + i
            if (j < 0 || j >= out.size) continue
            out[j] += f(i.toFloat() / rate)
        }
    }

    /** Runs the analyser over the whole buffer in 10 ms blocks; returns frames with their time in seconds. */
    fun analyse(a: AudioAnalyzer = AudioAnalyzer(rate, hopSize = DEFAULT_HOP)): List<Pair<Float, AudioFrame>> {
        val res = ArrayList<Pair<Float, AudioFrame>>()
        val block = rate / 100
        var i = 0
        while (i < out.size) {
            val c = minOf(block, out.size - i)
            val end = i + c
            a.process(out, i, c, end.toLong() * 1_000_000_000L / rate) { f -> res += f.timeNanos / 1e9f to f }
            i = end
        }
        return res
    }

    companion object {
        /** Analysis hop for the tests: BB_HOP=512 runs the whole suite at the apps' low-latency hop. */
        val DEFAULT_HOP = System.getenv("BB_HOP")?.toIntOrNull() ?: 1024

        /** Four-on-the-floor: kick every beat, snare/clap on 2 and 4, open hats on the off-beats. */
        fun house(bpm: Float, seconds: Float, rate: Int = 48000): Pair<Synth, Map<String, List<Float>>> {
            val s = Synth(rate, seconds)
            val beat = 60f / bpm
            val kicks = ArrayList<Float>(); val snares = ArrayList<Float>(); val hats = ArrayList<Float>()
            var b = 0
            var t = 0.5f
            while (t < seconds - 0.5f) {
                s.kick(t); kicks += t
                if (b % 2 == 1) { s.snare(t); snares += t }
                s.hat(t + beat / 2); hats += t + beat / 2
                s.tone(t, beat * 0.45f, 55f, 0.25f)
                b++; t += beat
            }
            return s to mapOf("kick" to kicks, "snare" to snares, "hat" to hats)
        }

        /** Rock/pop beat: kick on 1 and 3, snare on 2 and 4, closed hats on 8ths, a crash every 4 bars. */
        fun rock(bpm: Float, seconds: Float, rate: Int = 48000): Pair<Synth, Map<String, List<Float>>> {
            val s = Synth(rate, seconds)
            val beat = 60f / bpm
            val kicks = ArrayList<Float>(); val snares = ArrayList<Float>(); val bars = ArrayList<Float>()
            var b = 0
            var t = 0.5f
            while (t < seconds - 0.5f) {
                if (b % 4 == 0) { bars += t; if (b % 16 == 0) s.crash(t); s.tone(t, beat * 1.9f, 82f, 0.2f) }
                if (b % 2 == 0) { s.kick(t); kicks += t } else { s.snare(t); snares += t }
                s.hat(t, 0.15f); s.hat(t + beat / 2, 0.12f)
                b++; t += beat
            }
            return s to mapOf("kick" to kicks, "snare" to snares, "bar" to bars)
        }

        /**
         * A whole dance track at [bpm]: intro 8 bars (hats + pad), groove 16 bars (house beat
         * and bass), breakdown 8 bars (pad only), build 8 bars (snare roll speeding up from 8ths
         * to 16ths over a riser, no kick or bass), a short silent gap, then the drop: 16 bars of
         * loud kick, bass and hats. Returns the start time of each part.
         */
        fun song(bpm: Float = 124f, gap: Float = 0.5f, rate: Int = 48000): Pair<Synth, Map<String, Float>> {
            val beat = 60f / bpm
            val bar = 4 * beat
            val t0 = 0.5f
            val parts = linkedMapOf(
                "intro" to t0, "groove" to t0 + 8 * bar, "breakdown" to t0 + 24 * bar,
                "build" to t0 + 32 * bar, "gap" to t0 + 40 * bar, "drop" to t0 + 40 * bar + gap,
            )
            val end = parts.getValue("drop") + 16 * bar
            parts["end"] = end
            val s = Synth(rate, end + 1f)
            fun pad(from: Float, to: Float, amp: Float) {
                var t = from
                while (t < to - 0.01f) {
                    val len = minOf(bar, to - t)
                    for (hz in listOf(330f, 415f, 494f)) s.tone(t, len, hz, amp)
                    t += bar
                }
            }
            // Intro: hats and a pad.
            var t = parts.getValue("intro")
            while (t < parts.getValue("groove") - 0.01f) { s.hat(t + beat / 2); t += beat }
            pad(parts.getValue("intro"), parts.getValue("groove"), 0.05f)
            // Groove: house beat.
            fun house(from: Float, to: Float, kickAmp: Float, bassAmp: Float) {
                var b = 0; var x = from
                while (x < to - 0.01f) {
                    s.kick(x, kickAmp)
                    if (b % 2 == 1) s.snare(x, 0.4f)
                    s.hat(x + beat / 2)
                    s.tone(x, beat * 0.45f, 55f, bassAmp)
                    b++; x += beat
                }
            }
            house(parts.getValue("groove"), parts.getValue("breakdown"), 0.8f, 0.25f)
            pad(parts.getValue("groove"), parts.getValue("breakdown"), 0.04f)
            // Breakdown: pad only.
            pad(parts.getValue("breakdown"), parts.getValue("build"), 0.1f)
            // Build: snare roll 8ths → 16ths, rising, over a riser and the pad.
            val b0 = parts.getValue("build"); val b1 = parts.getValue("gap")
            t = b0
            while (t < b1 - 0.01f) {
                val p = (t - b0) / (b1 - b0)
                s.snare(t, 0.15f + 0.45f * p)
                t += if (p < 0.5f) beat / 2 else beat / 4
            }
            s.riser(b0, b1 - b0, 0.01f, 0.25f)
            pad(b0, b1, 0.06f)
            // Gap of silence, then the drop.
            house(parts.getValue("drop"), end, 0.95f, 0.35f)
            pad(parts.getValue("drop"), end, 0.04f)
            return s to parts
        }
    }
}
