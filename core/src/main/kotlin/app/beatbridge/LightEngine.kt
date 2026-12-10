package app.beatbridge

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Runs the current effect on a virtual strip, then applies the LedFx-style modifiers:
 * mirror (the effect starts in the centre and runs out to both ends), flip, blur, trails,
 * crossfades between scenes, Auto Show's strobe and flash overlays, brightness and gamma.
 */
class LightEngine(pixelCount: Int = 60) {
    var pixelCount = pixelCount
        set(v) { field = v.coerceIn(1, 4096) }
    var mirror = false
    var flip = false
    var blur = 0.25f          // 0..1 spatial blend between neighbouring LEDs
    var trails = 0.35f        // 0..1 how slowly light fades out
    var brightness = 1f
    var richColors = true     // gamma-correct for LEDs: deeper, more saturated colours
    var speed = 1f
    var paletteShift = 0f

    /** Strobe overlay requested by Auto Show: 0 = off, 1 = full. */
    var strobe = 0f
    var strobeHz = 8f

    val ctx = FxContext()
    var effect: Effect = Effect.SPECTRUM
        private set
    var palette: Palette = Palettes.all[0]
        private set

    private var current: Fx = effect.make()
    private var prev: Fx? = null
    private var prevPalette = palette
    private var fade = 1f
    private var fadeSeconds = 1f
    private var flash = 0f
    private var strobePhase = 0f

    private var bufA = FloatArray(0)
    private var bufB = FloatArray(0)
    private var phys = FloatArray(0)
    private var tmp = FloatArray(0)
    private var last = FloatArray(0)
    private var out = ByteArray(0)
    private var gammaFor = -1f
    private val lut = FloatArray(1025)

    /** Switch effect and/or palette, crossfading over [seconds] (0 = hard cut). */
    fun setScene(e: Effect, p: Palette, seconds: Float) {
        if (e == effect && p == palette) return
        if (seconds <= 0.01f) {
            current = if (e == effect) current else e.make()
            prev = null
            fade = 1f
        } else {
            prev = current
            prevPalette = palette
            current = e.make()
            fade = 0f
            fadeSeconds = seconds
        }
        effect = e
        palette = p
    }

    /** A white flash that fades out (used on drops). */
    fun flash(amount: Float) { flash = max(flash, amount.coerceIn(0f, 1f)) }

    fun render(f: AudioFrame, dt: Float): ByteArray {
        val n = pixelCount
        val m = if (mirror) (n + 1) / 2 else n
        if (bufA.size != m * 3) { bufA = FloatArray(m * 3); bufB = FloatArray(m * 3) }
        if (phys.size != n * 3) { phys = FloatArray(n * 3); tmp = FloatArray(n * 3); last = FloatArray(n * 3); out = ByteArray(n * 3) }

        ctx.f = f; ctx.dt = dt; ctx.time += dt; ctx.speed = speed; ctx.paletteShift = paletteShift

        bufA.fill(0f)
        ctx.palette = palette
        current.render(ctx, bufA, m)

        val p = prev
        if (p != null) {
            fade += dt / fadeSeconds
            if (fade >= 1f) { prev = null } else {
                bufB.fill(0f)
                ctx.palette = prevPalette
                p.render(ctx, bufB, m)
                ctx.palette = palette
                val a = fade * fade * (3 - 2 * fade)
                for (k in bufA.indices) bufA[k] = bufB[k] * (1 - a) + bufA[k] * a
            }
        }

        // Virtual strip → physical LEDs.
        val centre = (n - 1) / 2f
        for (i in 0 until n) {
            var v = if (mirror) floor(abs(i - centre)).toInt().coerceAtMost(m - 1) else i
            if (flip) v = m - 1 - v
            phys[i * 3] = bufA[v * 3]; phys[i * 3 + 1] = bufA[v * 3 + 1]; phys[i * 3 + 2] = bufA[v * 3 + 2]
        }

        // Blur: repeated [1 2 1] passes; more passes on longer strips.
        val passes = (blur * (1f + n / 40f) * 2f).roundToInt()
        repeat(passes) {
            System.arraycopy(phys, 0, tmp, 0, n * 3)
            for (i in 0 until n) {
                val l = max(i - 1, 0); val r = minOf(i + 1, n - 1)
                for (c in 0..2) phys[i * 3 + c] = (tmp[l * 3 + c] + 2 * tmp[i * 3 + c] + tmp[r * 3 + c]) * 0.25f
            }
        }

        // Trails: rise instantly, fall slowly.
        val keep = (trails * 0.96f).pow(dt * 47f)
        for (k in phys.indices) {
            if (phys[k] < last[k]) phys[k] = last[k] * keep + phys[k] * (1 - keep)
        }
        System.arraycopy(phys, 0, last, 0, n * 3)

        // Overlays.
        flash *= exp(-dt * 6f)
        strobePhase = (strobePhase + dt * strobeHz) % 1f
        val strobeOn = if (strobe > 0.01f && strobePhase < 0.3f) strobe else 0f
        val white = max(flash, strobeOn)

        val g = if (richColors) 2.0f else 1.0f
        if (g != gammaFor) { for (k in lut.indices) lut[k] = (k / 1024f).pow(g); gammaFor = g }
        val bright = brightness * 255f
        for (k in 0 until n * 3) {
            var v = phys[k]
            if (white > 0f) v = v * (1 - white * 0.5f) + white
            val idx = (v.coerceIn(0f, 1f) * 1024f).toInt()
            out[k] = (lut[idx] * bright + 0.5f).toInt().toByte()
        }
        return out
    }
}
