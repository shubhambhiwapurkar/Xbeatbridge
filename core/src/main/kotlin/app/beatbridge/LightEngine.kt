package app.beatbridge

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

private const val PI_F = 3.1415927f

/**
 * Runs the current [Look] (one or two effects in zones) on a virtual strip, then applies the
 * LedFx-style modifiers: mirror (the effect starts in the centre and runs out to both ends),
 * flip, blur, trails, crossfades between scenes, Auto Show's drum accents, build-up chop,
 * blackout dimming, drop bursts, strobe and flash overlays, brightness and gamma.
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
    /** False when strobes are off: accents and effects use colour instead of white. */
    var flashes = true

    /** Strobe overlay requested by Auto Show: 0 = off, 1 = full. */
    var strobe = 0f
    var strobeHz = 8f

    /** Drum layer on top of the look; changes fade over 0.3 s. */
    var accent = Accent.NONE
        set(v) { if (v != field) { prevAccent = field; accentFade = 0f; field = v } }
    /** Build-up chop: 0..1 how dark the "off" zones go; [chopRate] blinks per beat. */
    var chop = 0f
    var chopRate = 2f
    /** Master level target 0..1, smoothed (~0.15 s). */
    var dim = 1f
    /**
     * Colour wash under the effect, 0..1 (Auto Show sets it per section): like a stage's wash
     * lights, it keeps the room coloured between hits. Pixels only rise to the wash level, so
     * bright effects are untouched; kick pump and chop still act on it.
     */
    var wash = 0f
    private var washNow = 0f

    /** Game mode: engine revs 0..1 for the effects (Speed lines). */
    var rpm = 0f
    /** Game mode: police light over the effect, 0 = off, 1 = full red/blue (also tells effects a siren is on). */
    var siren = 0f
    /** Game mode: police-light phase 0..1 from [GameDirector.sirenPhase]. */
    var sirenPhase = 0f
    /** Game mode: level of the effect under the game flashes, 0..1 (smoothed ~0.5 s); flashes stay full. */
    var baseLevel = 1f
    private var baseNow = 1f
    private var sirenNow = 0f
    private val shots = ArrayList<FloatArray>()     // centre, half-width, age, strength
    private val booms = ArrayList<FloatArray>()     // age, strength
    private var shotBump = 0f
    private var gearDip = 0f
    private val gameRnd = java.util.Random(23)
    private var washDrift = 0f
    private val washTmp = FloatArray(3)

    val ctx = FxContext()
    var look: Look = Look.single(Effect.SPECTRUM, Palettes.all[0])
        private set
    val effect: Effect get() = look.main
    val palette: Palette get() = look.palette

    private var current = ZoneRenderer(look)
    private var prev: ZoneRenderer? = null
    private var fade = 1f
    private var fadeSeconds = 1f
    private var flash = 0f
    private var strobePhase = 0f

    private var prevAccent = Accent.NONE
    private var accentFade = 1f
    private var pumpEnv = 0f
    private var snareEnv = 0f
    private var edgeEnv = 0f
    private var sweepAge = 10f
    private val sparkles = ArrayList<FloatArray>()   // pos, life
    private var dimNow = 1f
    private var burstAge = 10f
    private val accentRnd = java.util.Random(11)

    private var bufA = FloatArray(0)
    private var bufB = FloatArray(0)
    private var phys = FloatArray(0)
    private var tmp = FloatArray(0)
    private var last = FloatArray(0)
    private var out = ByteArray(0)
    private var gammaFor = -1f
    private val lut = FloatArray(1025)
    private val col = FloatArray(3)

    /** Switch effect and/or palette on the whole strip, crossfading over [seconds] (0 = hard cut). */
    fun setScene(e: Effect, p: Palette, seconds: Float) = setLook(Look.single(e, p), seconds)

    /** Switch to [l], crossfading over [seconds] (0 = hard cut). */
    fun setLook(l: Look, seconds: Float) {
        if (l == look) return
        val next = ZoneRenderer(l, flashes)
        if (seconds <= 0.01f) {
            prev = null
            fade = 1f
        } else {
            prev = current
            fade = 0f
            fadeSeconds = seconds
        }
        current = next
        look = l
    }

    /** A white flash that fades out (used on drops). */
    fun flash(amount: Float) { flash = max(flash, amount.coerceIn(0f, 1f)) }

    /**
     * Game mode: something just happened in the game. A gunshot is a white-yellow muzzle flash
     * (8–20 % of the strip, ~80 ms) at a random spot plus a small bump of the whole strip; an
     * explosion is an orange/red fireball that grows from the centre over 0.5 s, flickers and
     * fades over 1.5 s, with a short white core; a gear shift briefly dips the strip.
     * With strobes off, flashes are drawn in colour instead of white.
     */
    fun gameEvent(type: GameEventType, strength: Float) {
        val s = strength.coerceIn(0.1f, 1f)
        when (type) {
            GameEventType.GUNSHOT -> {
                if (shots.size >= 8) shots.removeAt(0)
                shots += floatArrayOf(0.1f + 0.8f * gameRnd.nextFloat(), 0.04f + 0.06f * gameRnd.nextFloat(), 0f, s)
                shotBump = max(shotBump, 0.12f + 0.18f * s)
            }
            GameEventType.EXPLOSION -> { if (booms.size >= 4) booms.removeAt(0); booms += floatArrayOf(0f, s) }
            GameEventType.GEAR_SHIFT -> gearDip = max(gearDip, 0.4f + 0.3f * s)
        }
    }

    /** A ring of bright colour bursting out from the centre (drops). */
    fun burst() { burstAge = 0f }

    fun render(f: AudioFrame, dt: Float): ByteArray {
        val n = pixelCount
        val m = if (mirror) (n + 1) / 2 else n
        if (bufA.size != m * 3) { bufA = FloatArray(m * 3); bufB = FloatArray(m * 3) }
        if (phys.size != n * 3) { phys = FloatArray(n * 3); tmp = FloatArray(n * 3); last = FloatArray(n * 3); out = ByteArray(n * 3) }

        ctx.f = f; ctx.dt = dt; ctx.time += dt; ctx.speed = speed; ctx.paletteShift = paletteShift; ctx.flashes = flashes
        ctx.rpm = rpm; ctx.siren = siren; ctx.sirenPhase = sirenPhase; ctx.mirrored = mirror
        ctx.palette = look.palette

        bufA.fill(0f)
        current.render(ctx, bufA, m)

        val p = prev
        if (p != null) {
            fade += dt / fadeSeconds
            if (fade >= 1f) { prev = null } else {
                bufB.fill(0f)
                ctx.palette = p.look.palette
                p.render(ctx, bufB, m)
                ctx.palette = look.palette
                val a = fade * fade * (3 - 2 * fade)
                for (k in bufA.indices) bufA[k] = bufB[k] * (1 - a) + bufA[k] * a
            }
        }

        // Wash, then drum accents and Auto Show overlays on the virtual strip.
        washNow += (wash.coerceIn(0f, 1f) - washNow) * min(1f, dt / 0.5f)
        washDrift += dt * 0.02f
        if (washNow > 0.005f) {
            for (i in 0 until m) {
                palette.sample(i.toFloat() / max(1, m - 1) * 0.5f + washDrift + paletteShift, washNow, washTmp, 0)
                for (c in 0..2) if (bufA[i * 3 + c] < washTmp[c]) bufA[i * 3 + c] = washTmp[c]
            }
        }
        accents(f, dt, m)
        chopAndBurst(f, dt, m)
        gameOverlays(dt, m)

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
        dimNow += (dim.coerceIn(0f, 1f) - dimNow) * (1 - exp(-dt / 0.15f))

        val g = if (richColors) 2.0f else 1.0f
        if (g != gammaFor) { for (k in lut.indices) lut[k] = (k / 1024f).pow(g); gammaFor = g }
        val bright = brightness * 255f
        for (k in 0 until n * 3) {
            var v = phys[k] * dimNow
            if (white > 0f) v = v * (1 - white * 0.5f) + white * dimNow
            if (v.isNaN()) v = 0f
            val idx = (v.coerceIn(0f, 1f) * 1024f).toInt()
            out[k] = (lut[idx] * bright + 0.5f).toInt().toByte()
        }
        return out
    }

    private fun accents(f: AudioFrame, dt: Float, m: Int) {
        // Envelopes run all the time so switching accents mid-song starts in step.
        pumpEnv = if (f.kick > 0f) 1f else pumpEnv * exp(-dt * 7f)
        snareEnv = if (f.snare > 0f) max(snareEnv, f.snare.coerceAtLeast(0.6f)) else snareEnv * exp(-dt * 12f)
        edgeEnv = if (f.beat) 1f else edgeEnv * exp(-dt * 6f)
        sweepAge = if (f.downbeat) 0f else sweepAge + dt
        if (f.hat > 0f && (accent == Accent.HAT_SPARKLE || prevAccent == Accent.HAT_SPARKLE)) {
            repeat(1 + accentRnd.nextInt(3)) { sparkles += floatArrayOf(accentRnd.nextFloat(), 1f) }
        }
        val it = sparkles.iterator()
        while (it.hasNext()) { val s = it.next(); s[1] -= dt / 0.15f; if (s[1] <= 0f) it.remove() }

        accentFade = min(1f, accentFade + dt / 0.3f)
        if (accentFade < 1f) applyAccent(prevAccent, 1f - accentFade, m)
        applyAccent(accent, accentFade, m)
    }

    private fun applyAccent(a: Accent, w: Float, m: Int) {
        if (w <= 0f) return
        when (a) {
            Accent.NONE -> {}
            Accent.KICK_PUMP -> {
                val k = 1f - w * (1f - (0.45f + 0.55f * pumpEnv))
                for (i in 0 until m * 3) bufA[i] *= k
            }
            Accent.HAT_SPARKLE -> for (s in sparkles) {
                val i = (s[0] * (m - 1)).toInt().coerceIn(0, m - 1)
                val v = s[1] * s[1] * w
                if (flashes) white(i, v * 0.9f) else addCol(0.9f, v, i)
            }
            Accent.SNARE_FLASH -> if (snareEnv > 0.01f) for (i in 0 until m) {
                addCol(0.6f, snareEnv * 0.6f * w, i)
                if (flashes) white(i, snareEnv * 0.3f * w)
            }
            Accent.BEAT_EDGES -> if (edgeEnv > 0.01f) {
                val edge = max(1, (m * 0.1f).toInt())
                for (j in 0 until min(edge, m)) {
                    val k = (1f - j / edge.toFloat()) * edgeEnv * w
                    addCol(0.1f, k, j)
                    if (m - 1 - j != j) addCol(0.1f, k, m - 1 - j)
                }
            }
            Accent.DOWNBEAT_SWEEP -> {
                val p = sweepAge / ctx.beatSeconds
                if (p < 1.2f) {
                    val width = 0.08f
                    for (i in 0 until m) {
                        val x = if (m <= 1) 0f else i / (m - 1f)
                        val k = max(0f, 1f - abs(x - p) / width) * (1f - p / 1.2f) * w
                        if (k > 0f) { addCol(0.3f, k, i); if (flashes) white(i, k * 0.4f) }
                    }
                }
            }
        }
    }

    private fun chopAndBurst(f: AudioFrame, dt: Float, m: Int) {
        if (chop > 0.01f && m > 1) {
            val slot = floor((f.beatInBar + f.beatPhase.coerceIn(0f, 0.999f)) * chopRate.coerceAtLeast(0.25f)).toInt()
            val zones = current.zoneCount()
            val k = 1f - chop.coerceIn(0f, 1f)
            if (zones >= 2) {
                // Alternate zones blink against each other.
                for (z in 0 until zones) if ((z + slot) % 2 == 1) {
                    for (i in current.zoneStart(z) until current.zoneEnd(z)) for (c in 0..2) bufA[i * 3 + c] *= k
                }
            } else {
                // One zone: halves alternate.
                val half = m / 2
                val darkLeft = slot % 2 == 0
                for (i in 0 until m) if ((i < half) == darkLeft) for (c in 0..2) bufA[i * 3 + c] *= k
            }
        }
        if (burstAge < 0.8f) {
            burstAge += dt
            val r = (burstAge / 0.6f).coerceAtMost(1.3f)
            val fadeOut = (1f - burstAge / 0.8f).coerceIn(0f, 1f)
            val width = 0.18f
            for (i in 0 until m) {
                val x = if (m <= 1) 0f else i / (m - 1f)
                // With mirror on, virtual LED 0 is the physical centre.
                val d = if (mirror) x else abs(x - 0.5f) * 2f
                val k = max(0f, 1f - abs(d - r) / width) * fadeOut
                if (k > 0f) { addCol(0f, k, i); addCol(0.5f, k * 0.7f, i) }
            }
        }
    }

    private fun gameOverlays(dt: Float, m: Int) {
        baseNow += (baseLevel.coerceIn(0f, 1f) - baseNow) * min(1f, dt / 0.5f)
        if (baseNow < 0.995f) for (i in 0 until m * 3) bufA[i] *= baseNow

        // Siren: police red / blue blended over the effect, halves taking turns.
        sirenNow += (siren.coerceIn(0f, 1f) - sirenNow) * min(1f, dt / 0.3f)
        if (sirenNow > 0.01f && m > 0) {
            val redSide = sirenPhase < 0.5f
            val p = (sirenPhase * 2f) % 1f
            val k = if (flashes) { if ((p * 6f).toInt() % 2 == 0) 1f else 0.35f } else 0.5f + 0.5f * kotlin.math.sin(PI_F * p)
            val a = 0.45f * sirenNow
            val half = m / 2
            for (i in 0 until m) {
                // With mirror on, the virtual strip runs centre → ends: split it into inner and outer.
                val left = i < half || m == 1
                val on = left == redSide
                val r = if (left) k else 0.03f; val b = if (left) 0.03f else k
                val w = if (on) a else a * 0.5f
                bufA[i * 3] = bufA[i * 3] * (1 - w) + (if (on) r else 0f) * w
                bufA[i * 3 + 1] = bufA[i * 3 + 1] * (1 - w) + (if (on && !left) 0.08f * k else 0f) * w
                bufA[i * 3 + 2] = bufA[i * 3 + 2] * (1 - w) + (if (on) b else 0f) * w
            }
        }

        // Gear shift: a quick dip, as if the strip took a breath between gears.
        if (gearDip > 0.005f) {
            val k = 1f - gearDip
            for (i in 0 until m * 3) bufA[i] *= k
            gearDip *= exp(-dt / 0.06f)
        }

        // Explosions: a flickering fireball from the centre.
        val bi = booms.iterator()
        while (bi.hasNext()) {
            val b = bi.next()
            b[0] += dt
            val age = b[0]; val s = b[1]
            if (age > 2f) { bi.remove(); continue }
            val grow = min(1f, age / 0.5f)
            val r = (0.25f + 0.75f * s) * (1f - (1f - grow) * (1f - grow))        // ease-out
            val fade = if (age < 0.5f) 1f else (1f - (age - 0.5f) / 1.5f).coerceIn(0f, 1f)
            val flicker = 0.85f + 0.2f * gameRnd.nextFloat()
            for (i in 0 until m) {
                val x = if (m <= 1) 0f else i / (m - 1f)
                val d = if (mirror) x else abs(x - 0.5f) * 2f
                if (d > r) continue
                val q = d / max(r, 0.01f)                               // 0 core … 1 rim
                val heat = min(1f, (1.1f - 0.6f * q) * fade * flicker * (0.85f + 0.3f * gameRnd.nextFloat() * q))
                val cool = min(1f, age / 1.2f)                          // yellow-orange → deep red as it burns out
                val cr = heat; val cg = heat * (0.55f - 0.45f * q) * (1f - 0.7f * cool); val cb = heat * 0.04f
                bufA[i * 3] = max(bufA[i * 3], cr); bufA[i * 3 + 1] = max(bufA[i * 3 + 1], cg); bufA[i * 3 + 2] = max(bufA[i * 3 + 2], cb)
                if (age < 0.12f && q < 0.35f) {
                    val core = (1f - age / 0.12f) * (1f - q / 0.35f) * s
                    if (flashes) white(i, core) else { bufA[i * 3] += core; bufA[i * 3 + 1] += core * 0.6f }
                }
            }
        }

        // Gunshots: muzzle flashes, plus a small bump of the whole strip.
        if (shotBump > 0.005f) {
            for (i in 0 until m) {
                if (flashes) { bufA[i * 3] += shotBump; bufA[i * 3 + 1] += shotBump * 0.9f; bufA[i * 3 + 2] += shotBump * 0.6f }
                else addCol(0.05f, shotBump, i)
            }
            shotBump *= exp(-dt / 0.05f)
        }
        val si = shots.iterator()
        while (si.hasNext()) {
            val sh = si.next()
            sh[2] += dt
            if (sh[2] > 0.08f) { si.remove(); continue }
            val life = 1f - sh[2] / 0.08f
            val c = sh[0] * (m - 1); val w = max(1f, sh[1] * m)
            val lo = max(0, (c - w).toInt()); val hi = minOf(m - 1, (c + w).toInt() + 1)
            for (i in lo..hi) {
                // A solid core with soft edges.
                val k = ((w - abs(i - c)) / max(1f, w * 0.35f)).coerceIn(0f, 1f) * life * (0.7f + 0.3f * sh[3])
                if (k <= 0f) continue
                if (flashes) { bufA[i * 3] += k; bufA[i * 3 + 1] += k * 0.92f; bufA[i * 3 + 2] += k * 0.6f } else addCol(0.1f, k * 1.2f, i)
            }
        }
    }

    private fun addCol(t: Float, v: Float, i: Int) {
        look.palette.sample(t + paletteShift, v, col, 0)
        bufA[i * 3] += col[0]; bufA[i * 3 + 1] += col[1]; bufA[i * 3 + 2] += col[2]
    }

    private fun white(i: Int, v: Float) { bufA[i * 3] += v; bufA[i * 3 + 1] += v; bufA[i * 3 + 2] += v }
}
