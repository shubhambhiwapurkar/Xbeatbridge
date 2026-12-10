package app.beatbridge

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

enum class Effect(val label: String) {
    SPECTRUM("Spectrum"),
    ENERGY("Energy"),
    SCROLL("Scroll"),
    BASS_WAVE("Bass wave"),
    PULSE("Beat pulse"),
    RAINBOW("Rainbow flow"),
}

/**
 * LedFx-style effects rendered on the phone and streamed to WLED over DDP.
 * Stateful (scroll buffers, waves), so keep one instance per strip.
 */
class EffectRenderer(var pixelCount: Int) {
    var effect = Effect.SPECTRUM
    var mirror = true          // draw from the middle outwards
    var brightness = 1f        // 0..1
    var hueShift = 0f          // 0..1, rotates the colour scheme

    private var rgb = FloatArray(pixelCount * 3)
    private var out = ByteArray(pixelCount * 3)
    private var time = 0f
    private var flowPhase = 0f
    private var pulseHue = 0f
    private var pulseLevel = 0f
    private var scrollBuf = FloatArray(0)
    private val waves = ArrayList<FloatArray>()   // [position 0..1, hue, strength]

    private fun ensureSize() {
        if (rgb.size != pixelCount * 3) {
            rgb = FloatArray(pixelCount * 3)
            out = ByteArray(pixelCount * 3)
        }
    }

    /** Renders one frame; [dt] in seconds. Returns RGB bytes, 3 per pixel. */
    fun render(f: AudioFrame, dt: Float): ByteArray {
        ensureSize()
        time += dt
        val n = pixelCount
        if (n == 0) return out
        when (effect) {
            Effect.SPECTRUM -> spectrum(f)
            Effect.ENERGY -> energy(f)
            Effect.SCROLL -> scroll(f, dt)
            Effect.BASS_WAVE -> bassWave(f, dt)
            Effect.PULSE -> pulse(f, dt)
            Effect.RAINBOW -> rainbow(f, dt)
        }
        for (i in 0 until n * 3) {
            out[i] = (rgb[i].coerceIn(0f, 1f) * brightness * 255f + 0.5f).toInt().toByte()
        }
        return out
    }

    /** Position 0..1 along the effect's axis for pixel [i] (folded in half when mirrored). */
    private fun axis(i: Int): Float {
        val n = pixelCount
        if (n <= 1) return 0f
        return if (mirror) {
            val half = (n - 1) / 2f
            abs(i - half) / max(half, 1f)
        } else i / (n - 1f)
    }

    private fun spectrum(f: AudioFrame) {
        for (i in 0 until pixelCount) {
            val x = axis(i) * (AudioAnalyzer.NUM_BANDS - 1)
            val b0 = floor(x).toInt().coerceIn(0, AudioAnalyzer.NUM_BANDS - 1)
            val b1 = min(b0 + 1, AudioAnalyzer.NUM_BANDS - 1)
            val t = x - b0
            val v = (f.bands[b0] * (1 - t) + f.bands[b1] * t) / 254f
            setHsv(i, axis(i) * 0.8f, 1f, v)
        }
    }

    /** LedFx "Energy": bass, mid and high each fill outward from the start in their own colour. */
    private fun energy(f: AudioFrame) {
        val levels = floatArrayOf(f.bass, f.mid, f.high)
        val hues = floatArrayOf(0.0f, 0.33f, 0.62f)
        for (i in 0 until pixelCount) {
            val x = axis(i)
            var r = 0f; var g = 0f; var b = 0f
            for (k in 0..2) {
                val lit = levels[k] * levels[k]
                if (x <= lit) {
                    val c = hsv(hues[k], 1f, 1f)
                    r += c[0]; g += c[1]; b += c[2]
                }
            }
            rgb[i * 3] = r; rgb[i * 3 + 1] = g; rgb[i * 3 + 2] = b
        }
    }

    /** LedFx "Scroll": a colour made of bass/mid/high enters at the start and scrolls away. */
    private fun scroll(f: AudioFrame, dt: Float) {
        val n = pixelCount
        val len = if (mirror) (n + 1) / 2 else n
        if (scrollBuf.size != len * 3) scrollBuf = FloatArray(len * 3)
        val steps = max(1, (dt * 60f + 0.5f).toInt())      // ~60 pixels per second
        repeat(steps) {
            for (i in len - 1 downTo 1) {
                for (c in 0..2) scrollBuf[i * 3 + c] = scrollBuf[(i - 1) * 3 + c] * 0.985f
            }
        }
        val c0 = hsv(0.0f, 1f, f.bass * f.bass)
        val c1 = hsv(0.33f, 1f, f.mid * f.mid)
        val c2 = hsv(0.62f, 1f, f.high * f.high)
        for (c in 0..2) scrollBuf[c] = c0[c] + c1[c] + c2[c]
        // history index k = distance from the entry point
        for (i in 0 until n) {
            val k = if (mirror) abs(i - (n - 1) / 2f).toInt().coerceAtMost(len - 1) else i
            for (c in 0..2) rgb[i * 3 + c] = scrollBuf[k * 3 + c]
        }
    }

    /** Every beat launches a coloured wave that travels outward and fades. */
    private fun bassWave(f: AudioFrame, dt: Float) {
        if (f.beat) {
            pulseHue = (pulseHue + 0.13f) % 1f
            waves += floatArrayOf(0f, pulseHue, 0.6f + 0.4f * f.bass)
        }
        val it = waves.iterator()
        while (it.hasNext()) {
            val w = it.next()
            w[0] += dt * 0.9f
            w[2] *= exp(-dt * 1.2f)
            if (w[0] > 1.3f || w[2] < 0.02f) it.remove()
        }
        val glow = f.bass * 0.15f
        for (i in 0 until pixelCount) {
            val x = axis(i)
            var r = 0f; var g = 0f; var b = 0f
            for (w in waves) {
                val d = abs(x - w[0])
                val k = max(0f, 1f - d / 0.12f) * w[2]
                if (k > 0f) {
                    val c = hsv(w[1], 1f, k)
                    r += c[0]; g += c[1]; b += c[2]
                }
            }
            val base = hsv(pulseHue, 1f, glow)
            rgb[i * 3] = r + base[0]; rgb[i * 3 + 1] = g + base[1]; rgb[i * 3 + 2] = b + base[2]
        }
    }

    /** Whole strip breathes with the volume and jumps to a new colour on every beat. */
    private fun pulse(f: AudioFrame, dt: Float) {
        if (f.beat) {
            pulseHue = (pulseHue + 0.17f) % 1f
            pulseLevel = 1f
        }
        pulseLevel = max(f.volumeSmooth / 255f * 0.6f, pulseLevel * exp(-dt * 5f))
        for (i in 0 until pixelCount) {
            val x = axis(i)
            setHsv(i, pulseHue + x * 0.08f, 1f, pulseLevel * (1f - 0.35f * x))
        }
    }

    /** A rainbow that moves faster and shines brighter the louder the music is. */
    private fun rainbow(f: AudioFrame, dt: Float) {
        val vol = f.volumeSmooth / 255f
        flowPhase = (flowPhase + dt * (0.05f + vol * 0.8f) + if (f.beat) 0.05f else 0f) % 1f
        for (i in 0 until pixelCount) {
            setHsv(i, axis(i) * 0.7f + flowPhase, 1f, 0.12f + 0.88f * vol)
        }
    }

    private fun setHsv(i: Int, h: Float, s: Float, v: Float) {
        val c = hsv(h, s, v)
        rgb[i * 3] = c[0]; rgb[i * 3 + 1] = c[1]; rgb[i * 3 + 2] = c[2]
    }

    private fun hsv(h: Float, s: Float, v: Float): FloatArray {
        val hh = ((h + hueShift) % 1f + 1f) % 1f * 6f
        val sector = floor(hh).toInt()
        val fr = hh - sector
        val p = v * (1 - s); val q = v * (1 - s * fr); val t = v * (1 - s * (1 - fr))
        val c = FloatArray(3)
        when (sector % 6) {
            0 -> { c[0] = v; c[1] = t; c[2] = p }
            1 -> { c[0] = q; c[1] = v; c[2] = p }
            2 -> { c[0] = p; c[1] = v; c[2] = t }
            3 -> { c[0] = p; c[1] = q; c[2] = v }
            4 -> { c[0] = t; c[1] = p; c[2] = v }
            else -> { c[0] = v; c[1] = p; c[2] = q }
        }
        return c
    }
}
