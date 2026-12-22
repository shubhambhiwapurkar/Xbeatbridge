package app.beatbridge

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Draws [LiveDirector]'s current [Genome] on one light (one canvas). Several renderers can
 * share a director: [slot] / [slots] place this light in the room, for looks that answer hit
 * by hit between lights, chase across them or give each its own shade.
 *
 * Allocation-free per frame once the strip length is known.
 */
class LiveRenderer(private val dir: LiveDirector, pixelCount: Int = 60) {
    var pixelCount = pixelCount
        set(v) { field = v.coerceIn(1, 4096) }
    var slot = 0
    var slots = 1
    var brightness = 1f
    var flip = false
    var richColors = true

    private val stacks = arrayOf(Stack(), Stack())
    private var cur = 0
    private var fade = 1f
    private var fadeSeconds = 1f
    private var version = -1
    private var acc = FloatArray(0)
    private var mix = FloatArray(0)
    private var last = FloatArray(0)
    private var out = ByteArray(0)
    private var gammaFor = -1f
    private val gamma = FloatArray(1025)
    private var levelNow = 1f
    private var flashNow = 0f
    private var flashSeen = 0
    private var burstSeen = 0
    private var burstAge = 10f
    private var strobePhase = 0f
    private var gameFlash = 0f
    private var boom = 0f
    private var boomAge = 10f
    private val rnd = java.util.Random(31L)

    /** One-off white flash (the Flash button). */
    fun flash(amount: Float) { flashNow = max(flashNow, amount.coerceIn(0f, 1f)) }

    /** Game mode on top of the music: shots flash, explosions bloom orange from the centre. */
    fun gameEvent(type: GameEventType, strength: Float) {
        when (type) {
            GameEventType.GUNSHOT -> gameFlash = max(gameFlash, 0.5f + 0.5f * strength)
            GameEventType.EXPLOSION -> { boom = max(boom, strength); boomAge = 0f }
            GameEventType.GEAR_SHIFT -> {}
        }
    }

    fun render(f: AudioFrame, dt: Float): ByteArray {
        val n = pixelCount
        if (acc.size != n * 3) { acc = FloatArray(n * 3); mix = FloatArray(n * 3); last = FloatArray(n * 3); out = ByteArray(n * 3) }

        if (dir.version != version) {
            if (version == -1) { stacks[cur].reset(dir.genome); fade = 1f } else {
                cur = 1 - cur
                stacks[cur].reset(dir.genome)
                fadeSeconds = dir.fadeSeconds
                fade = if (fadeSeconds <= 0.01f) 1f else 0f
            }
            version = dir.version
        }
        stacks[cur].render(f, dt, n, acc)
        if (fade < 1f) {
            fade = min(1f, fade + dt / fadeSeconds)
            stacks[1 - cur].render(f, dt, n, mix)
            val a = fade * fade * (3 - 2 * fade)
            for (k in 0 until n * 3) acc[k] = mix[k] * (1 - a) + acc[k] * a
        }

        // Trails: rise at once, fall as slowly as the look wants.
        val keep = (0.45f + stacks[cur].trails * 0.5f).coerceIn(0f, 0.96f).pow(dt * 47f)
        for (k in 0 until n * 3) {
            if (acc[k] < last[k]) acc[k] = last[k] * keep + acc[k] * (1 - keep)
            last[k] = acc[k]
        }

        // Overlays: drop burst, flashes, strobe, game.
        if (dir.burstVersion != burstSeen) { burstSeen = dir.burstVersion; burstAge = 0f }
        if (dir.flashVersion != flashSeen) { flashSeen = dir.flashVersion; flashNow = max(flashNow, dir.flashAmount) }
        burstAge += dt
        boomAge += dt
        flashNow *= exp(-dt * 7f)
        gameFlash *= exp(-dt * 12f)
        boom *= exp(-dt * 2.5f)
        strobePhase = (strobePhase + dt * dir.strobeHz) % 1f
        val strobeOn = if (dir.strobe > 0.01f && strobePhase < 0.3f) dir.strobe else 0f
        val white = max(max(flashNow, strobeOn), gameFlash)
        levelNow += (dir.level.coerceIn(0f, 1f) - levelNow) * (1 - exp(-dt / 0.08f))

        val g = if (richColors) 2.0f else 1.0f
        if (g != gammaFor) { for (k in gamma.indices) gamma[k] = (k / 1024f).pow(g); gammaFor = g }
        val bright = brightness * 255f
        val centre = (n - 1) / 2f
        val half = max(1f, n / 2f)
        val burstR = burstAge * 2.2f
        val boomR = boomAge * 1.2f
        for (i in 0 until n) {
            val d = abs(i - centre) / half
            val burst = if (burstAge < 0.6f) max(0f, 1f - abs(d - burstR) / 0.18f) * (1f - burstAge / 0.6f) else 0f
            val bm = if (boom > 0.02f) max(0f, 1f - abs(d - boomR) / 0.35f) * boom else 0f
            val o = (if (flip) n - 1 - i else i) * 3
            for (c in 0..2) {
                var v = acc[i * 3 + c] * levelNow
                v += burst
                if (bm > 0f) v += bm * (if (c == 0) 1f else if (c == 1) 0.45f else 0.05f)
                if (white > 0f) v = v * (1 - white * 0.5f) + white
                if (v.isNaN()) v = 0f
                out[o + c] = (gamma[(v.coerceIn(0f, 1f) * 1024f).toInt()] * bright + 0.5f).toInt().toByte()
            }
        }
        return out
    }

    /** Value noise in 0..1, smooth, period 4096. */
    private fun noise(x: Float): Float {
        val fl = floor(x)
        val i = fl.toInt()
        var t = x - fl
        t = t * t * (3 - 2 * t)
        val a = hash(i); val b = hash(i + 1)
        return a + (b - a) * t
    }

    private fun hash(i: Int): Float {
        var h = (i and 4095) * 374761393 + 668265263
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return (h and 0xFFFF) / 65535f
    }

    /** Per-layer state: phase, scroll history, particles, blocks. */
    private class LayerState {
        var ph = 0f
        var seen = -1
        var scroll = FloatArray(0)
        var scrollAcc = 0f
        val pPos = FloatArray(MAX_P); val pVel = FloatArray(MAX_P); val pLife = FloatArray(MAX_P)
        val pDecay = FloatArray(MAX_P); val pTail = FloatArray(MAX_P); val pT = FloatArray(MAX_P)
        var pNext = 0
        val blocks = FloatArray(16)
        var blockNext = 0
        var env = 0f

        fun clear() {
            ph = 0f; seen = -1; scroll.fill(0f); scrollAcc = 0f
            pLife.fill(0f); pNext = 0; blocks.fill(0f); blockNext = 0; env = 0f
        }

        companion object { const val MAX_P = 96 }
    }

    /** Renders one genome: its layers on a virtual line, then mirrored out to the strip. */
    private inner class Stack {
        var genome: Genome? = null
        val st = Array(3) { LayerState() }
        var line = FloatArray(0)
        var tmp = FloatArray(0)
        val trails: Float get() = genome?.trails ?: 0.5f

        fun reset(g: Genome) { genome = g; for (s in st) s.clear() }

        fun render(f: AudioFrame, dt: Float, n: Int, into: FloatArray) {
            val g = genome ?: return
            val sym = g.symmetry.coerceIn(1, 8)
            val v = max(4, ceil(n / sym.toFloat()).toInt()).coerceAtMost(n.coerceAtLeast(4))
            if (line.size < v * 3) { line = FloatArray(v * 3); tmp = FloatArray(v * 3) }
            java.util.Arrays.fill(line, 0, v * 3, 0f)
            for (li in g.layers.indices) {
                if (li >= st.size) break
                val l = g.layers[li]
                java.util.Arrays.fill(tmp, 0, v * 3, 0f)
                drawLayer(f, dt, g, l, st[li], v)
                blend(l.blend, v)
            }
            // A colour floor (like a stage's wash lights) so the room stays coloured between hits;
            // it breathes a little with the energy. Bright pixels are untouched.
            val wash = dir.wash * (0.55f + 0.45f * dir.sig[Signal.ENERGY.ordinal])
            if (wash > 0.005f) {
                val drift = dir.time * 0.015f + dir.hueDrift
                val inv = 1f / max(1, v - 1)
                for (j in 0 until v) {
                    val t = drift + j * inv * 0.45f
                    val k = j * 3
                    val r = g.palette.r(t) * wash; val gg = g.palette.g(t) * wash; val b = g.palette.b(t) * wash
                    if (line[k] < r) line[k] = r
                    if (line[k + 1] < gg) line[k + 1] = gg
                    if (line[k + 2] < b) line[k + 2] = b
                }
            }
            // Virtual line → strip, with mirrored repeats.
            if (sym == 1 && v == n) { System.arraycopy(line, 0, into, 0, n * 3); return }
            for (i in 0 until n) {
                val pos = (i + 0.5f) / n * sym
                val seg = pos.toInt().coerceAtMost(sym - 1)
                var local = pos - seg
                if (seg % 2 == 1) local = 1f - local
                val x = local * (v - 1)
                val j0 = x.toInt().coerceIn(0, v - 1)
                val j1 = min(j0 + 1, v - 1)
                val fr = x - j0
                for (c in 0..2) into[i * 3 + c] = line[j0 * 3 + c] * (1 - fr) + line[j1 * 3 + c] * fr
            }
        }

        private fun blend(b: Blend, v: Int) {
            when (b) {
                Blend.ADD -> for (k in 0 until v * 3) line[k] += tmp[k]
                Blend.MAX -> for (k in 0 until v * 3) line[k] = max(line[k], tmp[k])
                Blend.SCREEN -> for (k in 0 until v * 3) {
                    val a = min(1f, line[k]); val c = min(1f, tmp[k])
                    line[k] = a + c - a * c
                }
                Blend.MASK -> for (j in 0 until v) {
                    val m = max(tmp[j * 3], max(tmp[j * 3 + 1], tmp[j * 3 + 2])).coerceIn(0f, 1f)
                    val k = 0.08f + 0.92f * m
                    line[j * 3] *= k; line[j * 3 + 1] *= k; line[j * 3 + 2] *= k
                }
            }
        }

        private fun param(l: Layer, p: Param, base: Float): Float {
            val m = l.modFor[p.ordinal] ?: return base
            val s = dir.sig[m.signal.ordinal]
            return when (p) {
                Param.SPEED, Param.DENSITY, Param.WIDTH -> base * (1f + m.depth * (2f * s - 1f))
                Param.LEVEL -> base * (1f - m.depth + m.depth * s)
                Param.HUE -> base + m.depth * s * 0.5f
                Param.SHIFT -> base + m.depth * s * 0.5f
            }
        }

        /** New hits of the layer's trigger since the last frame (0 = none), honouring call-and-response. */
        private fun fired(s: LayerState, l: Layer, g: Genome): Float {
            val c = dir.hitCount[l.hit.ordinal]
            if (s.seen < 0) { s.seen = c; return 0f }
            if (c == s.seen) return 0f
            s.seen = c
            if (g.spread == Spread.ALTERNATE && slots > 1 && Math.floorMod(c, slots) != slot) return 0f
            return dir.hitStrength[l.hit.ordinal].coerceIn(0.2f, 1f)
        }

        private fun mapSpace(map: SpaceMap, x: Float) = when (map) {
            SpaceMap.LINEAR -> x
            SpaceMap.CENTRE -> abs(2f * x - 1f)
            SpaceMap.EDGES -> 1f - abs(2f * x - 1f)
        }

        private fun paint(l: Layer, g: Genome, j: Int, t: Float, value: Float, u: Float) {
            if (value <= 0.002f) return
            val p = g.palette
            when (l.tint) {
                Tint.POSITION -> p.add(t + u * 0.6f, value, tmp, j)
                Tint.FREQUENCY -> p.add(t + u * 0.85f, value, tmp, j)
                Tint.TIME -> p.add(t + dir.time * 0.04f, value, tmp, j)
                Tint.NOTES -> {
                    val k = j * 3
                    val pr = p.r(t + u * 0.5f); val pg = p.g(t + u * 0.5f); val pb = p.b(t + u * 0.5f)
                    tmp[k] += (dir.noteRgb[0] * 0.7f + pr * 0.3f) * value
                    tmp[k + 1] += (dir.noteRgb[1] * 0.7f + pg * 0.3f) * value
                    tmp[k + 2] += (dir.noteRgb[2] * 0.7f + pb * 0.3f) * value
                }
                Tint.WHITE -> {
                    val k = j * 3
                    tmp[k] += (0.85f + 0.15f * p.r(t)) * value
                    tmp[k + 1] += (0.85f + 0.15f * p.g(t)) * value
                    tmp[k + 2] += (0.85f + 0.15f * p.b(t)) * value
                }
            }
        }

        private fun melAt(f: AudioFrame, u: Float): Float {
            val mel = f.mel
            if (mel.isEmpty()) {
                val b = u * 15f
                val i0 = b.toInt().coerceIn(0, 15); val i1 = min(15, i0 + 1)
                return (f.bands[i0] + (f.bands[i1] - f.bands[i0]) * (b - i0)) / 254f
            }
            val b = u * (mel.size - 1)
            val i0 = b.toInt().coerceIn(0, mel.size - 1); val i1 = min(mel.size - 1, i0 + 1)
            return mel[i0] + (mel[i1] - mel[i0]) * (b - i0)
        }

        private fun third(f: AudioFrame, k: Int): Float {
            val mel = f.mel
            if (mel.isEmpty()) return when (k) { 0 -> f.bass; 1 -> f.mid; else -> f.high }
            val m = mel.size
            var x = 0f
            for (i in k * m / 3 until (k + 1) * m / 3) x = max(x, mel[i])
            return x * x
        }

        private fun spawn(s: LayerState, pos: Float, vel: Float, decay: Float, tail: Float, t: Float, strength: Float) {
            val i = s.pNext
            s.pNext = (s.pNext + 1) % LayerState.MAX_P
            s.pPos[i] = pos; s.pVel[i] = vel; s.pLife[i] = strength; s.pDecay[i] = decay; s.pTail[i] = tail; s.pT[i] = t
        }

        private fun drawLayer(f: AudioFrame, dt: Float, g: Genome, l: Layer, s: LayerState, v: Int) {
            val speed = param(l, Param.SPEED, l.speed) * dir.motion
            val density = param(l, Param.DENSITY, l.density).coerceIn(0f, 1f)
            val width = param(l, Param.WIDTH, l.width).coerceIn(0f, 1f)
            val level = param(l, Param.LEVEL, l.level).coerceIn(0f, 1.2f)
            val slotHue = if (g.spread == Spread.OFFSET && slots > 1) slot.toFloat() / slots * 0.3f else 0f
            val hue = param(l, Param.HUE, l.hueOffset) + dir.hueDrift + slotHue
            val shift = param(l, Param.SHIFT, 0f)
            val reverse = l.reverse != (dir.flipMove && l.source in Genome.RHYTHM)
            s.ph += dt * speed
            val energy = dir.sig[Signal.ENERGY.ordinal]
            val inv = 1f / max(1, v - 1)
            val chase = g.spread == Spread.CHASE && slots > 1

            fun xAt(j: Int): Float {
                var x = j * inv
                if (chase) x = (slot + x) / slots
                x += shift
                x -= floor(x)
                return if (reverse) 1f - x else x
            }

            when (l.source) {
                Source.SPECTRUM -> {
                    val curve = 1.6f - width
                    for (j in 0 until v) {
                        val u = mapSpace(l.map, xAt(j))
                        val a = melAt(f, u)
                        val value = a * a * (curve - 0.6f) + a * (1.6f - curve)
                        paint(l, g, j, hue, value * level, u)
                    }
                }
                Source.SCROLL -> {
                    if (s.scroll.size < v * 3) s.scroll = FloatArray(v * 3)
                    val sc = s.scroll
                    val lo = third(f, 0); val mid = third(f, 1); val hi = third(f, 2)
                    val p = g.palette
                    val nr = (p.r(hue) * lo + p.r(hue + 0.33f) * mid + p.r(hue + 0.66f) * hi).coerceAtMost(1f)
                    val ng = (p.g(hue) * lo + p.g(hue + 0.33f) * mid + p.g(hue + 0.66f) * hi).coerceAtMost(1f)
                    val nb = (p.b(hue) * lo + p.b(hue + 0.33f) * mid + p.b(hue + 0.66f) * hi).coerceAtMost(1f)
                    s.scrollAcc += dt * speed * 90f
                    val decay = 0.965f + width * 0.03f
                    var steps = s.scrollAcc.toInt().coerceAtMost(v)
                    s.scrollAcc -= s.scrollAcc.toInt()
                    if (steps == 0) {
                        sc[0] = max(sc[0], nr); sc[1] = max(sc[1], ng); sc[2] = max(sc[2], nb)
                    }
                    while (steps-- > 0) {
                        System.arraycopy(sc, 0, sc, 3, (v - 1) * 3)
                        for (k in 3 until v * 3) sc[k] *= decay
                        sc[0] = nr; sc[1] = ng; sc[2] = nb
                    }
                    for (j in 0 until v) {
                        val src = if (reverse) v - 1 - j else j
                        tmp[j * 3] = sc[src * 3] * level; tmp[j * 3 + 1] = sc[src * 3 + 1] * level; tmp[j * 3 + 2] = sc[src * 3 + 2] * level
                    }
                }
                Source.POWER -> {
                    val bass = dir.sig[Signal.BASS.ordinal]
                    val len = (bass * bass * 0.7f + energy * 0.3f).coerceIn(0f, 1f) * (0.55f + 0.45f * width) + 0.02f
                    val snap = dir.sig[Signal.SNARE.ordinal]
                    for (j in 0 until v) {
                        val u = mapSpace(l.map, xAt(j))
                        if (u > len) continue
                        val rel = u / len
                        var value = (0.3f + 0.7f * rel) * level
                        if (rel > 0.94f) value = min(1.2f, value + 0.5f + snap)
                        paint(l, g, j, hue, value, u * 0.7f)
                    }
                }
                Source.COMETS, Source.SPARKS, Source.RAIN -> {
                    val hit = fired(s, l, g)
                    if (hit > 0f) {
                        val t = hue + rnd.nextFloat() * 0.35f
                        when (l.source) {
                            Source.COMETS -> {
                                val k = 1 + (density * 2.5f).toInt()
                                val vel = (0.45f + speed * 0.6f)
                                for (q in 0 until k) {
                                    val vv = vel * (0.75f + rnd.nextFloat() * 0.5f)
                                    val tail = 0.05f + width * 0.22f
                                    when (l.map) {
                                        SpaceMap.LINEAR -> spawn(s, if (reverse) 1f else 0f, if (reverse) -vv else vv, 0f, tail, t, hit)
                                        SpaceMap.CENTRE -> { spawn(s, 0.5f, vv, 0f, tail, t, hit); spawn(s, 0.5f, -vv, 0f, tail, t, hit) }
                                        SpaceMap.EDGES -> { spawn(s, 0f, vv, 0f, tail, t, hit); spawn(s, 1f, -vv, 0f, tail, t, hit) }
                                    }
                                }
                            }
                            Source.SPARKS -> {
                                val k = 2 + (density * 10f).toInt()
                                for (q in 0 until k) {
                                    val pos = when (l.map) {
                                        SpaceMap.CENTRE -> 0.5f + (rnd.nextFloat() - 0.5f) * (0.25f + width * 0.6f)
                                        else -> rnd.nextFloat()
                                    }
                                    spawn(s, pos, 0f, 1f / (0.06f + width * 0.3f), 0.006f + width * 0.012f, t + rnd.nextFloat() * 0.2f, hit * (0.6f + rnd.nextFloat() * 0.4f))
                                }
                            }
                            else -> {
                                val k = 1 + (density * 3f).toInt()
                                for (q in 0 until k) {
                                    val vv = (0.5f + speed * 0.5f) * (0.7f + rnd.nextFloat() * 0.6f)
                                    val start = if (reverse) 0f else 1f
                                    spawn(s, start + (rnd.nextFloat() - 0.5f) * 0.1f, if (reverse) vv else -vv, 0.8f, 0.03f + width * 0.06f, t, hit)
                                }
                            }
                        }
                    }
                    drawParticles(l, g, s, dt, v, level)
                }
                Source.WAVES -> {
                    val k = 1f + density * 5f
                    val ph = (dir.beatTime * 0.5 * (0.4f + speed * 0.6f)).toFloat()
                    for (j in 0 until v) {
                        val u = mapSpace(l.map, xAt(j))
                        val a = 0.5f + 0.5f * sin(6.2831855f * (k * u - ph))
                        val b = 0.5f + 0.5f * sin(6.2831855f * (k * 0.62f * u + ph * 0.7f + 0.3f))
                        var value = a * (0.4f + 0.6f * b)
                        if (width > 0.5f) value *= value
                        paint(l, g, j, hue + ph * 0.05f, value * level * (0.35f + 0.65f * energy), u)
                    }
                }
                Source.NOISE -> {
                    val sc = 2f + density * 8f
                    for (j in 0 until v) {
                        val u = mapSpace(l.map, xAt(j))
                        var value = noise(u * sc + s.ph) * 0.65f + noise(u * sc * 2.1f - s.ph * 1.3f + 37f) * 0.35f
                        value = value * value * (1.4f - width * 0.4f)
                        val t = hue + noise(u * 2.3f + s.ph * 0.25f + 91f) * 0.45f
                        paint(l, g, j, t, value * level * (0.4f + 0.6f * energy), u)
                    }
                }
                Source.BLOCKS -> {
                    val nb = 2 + (density * 6f).toInt()
                    val hit = fired(s, l, g)
                    if (hit > 0f) {
                        val b = if (l.map == SpaceMap.LINEAR) { s.blockNext = (s.blockNext + 1) % nb; s.blockNext } else rnd.nextInt(nb)
                        s.blocks[b.coerceIn(0, 15)] = hit
                    }
                    val k = exp(-dt / (0.07f + width * 0.3f))
                    for (b in 0 until 16) s.blocks[b] *= k
                    for (j in 0 until v) {
                        val x = xAt(j)
                        val bf = x * nb
                        val b = bf.toInt().coerceIn(0, nb - 1)
                        val edge = bf - b
                        val e = if (edge < 0.06f || edge > 0.94f) 0.3f else 1f
                        paint(l, g, j, hue + b.toFloat() / nb * 0.5f, s.blocks[b] * level * e, x)
                    }
                }
                Source.SWEEP -> {
                    val rate = if (speed < 0.6f) 4.0 else if (speed < 1.2f) 2.0 else 1.0
                    var pos = ((dir.beatTime / rate) - floor(dir.beatTime / rate)).toFloat()
                    if (l.map != SpaceMap.LINEAR) pos = 1f - abs(2f * pos - 1f)
                    val w = 0.04f + width * 0.15f
                    for (j in 0 until v) {
                        val x = xAt(j)
                        val d = 1f - abs(x - pos) / w
                        if (d > 0f) paint(l, g, j, hue, d * d * level * (0.5f + 0.5f * energy), x)
                    }
                }
                Source.STROBE -> {
                    val hit = fired(s, l, g)
                    if (hit > 0f) s.env = hit
                    s.env *= exp(-dt / 0.05f)
                    if (s.env > 0.01f) for (j in 0 until v) paint(l, g, j, hue, s.env * level, j * inv)
                }
                Source.WASH -> {
                    val bass = dir.sig[Signal.BASS.ordinal]
                    val value = (0.3f + 0.7f * bass) * level
                    for (j in 0 until v) {
                        val u = mapSpace(l.map, xAt(j))
                        paint(l, g, j, hue + u * 0.35f + s.ph * 0.05f, value, u)
                    }
                }
            }
        }

        private fun drawParticles(l: Layer, g: Genome, s: LayerState, dt: Float, v: Int, level: Float) {
            val scale = (v - 1).toFloat()
            for (i in 0 until LayerState.MAX_P) {
                var life = s.pLife[i]
                if (life <= 0.01f) continue
                var pos = s.pPos[i]
                val vel = s.pVel[i]
                if (l.source == Source.RAIN) s.pVel[i] = vel * (1f + dt * 1.5f)       // gravity
                pos += vel * dt
                s.pPos[i] = pos
                if (s.pDecay[i] > 0f) life *= exp(-dt * s.pDecay[i])
                if (pos < -0.3f || pos > 1.3f) life = 0f
                s.pLife[i] = life
                if (life <= 0.01f) continue
                val tail = s.pTail[i]
                val t = s.pT[i]
                if (vel == 0f) {
                    // A spark: a tiny glow.
                    val c = pos * scale
                    val r = max(0.6f, tail * scale)
                    val j0 = max(0, (c - r).toInt()); val j1 = min(v - 1, ceil(c + r).toInt())
                    for (j in j0..j1) {
                        val d = 1f - abs(j - c) / (r + 0.5f)
                        if (d > 0f) paint(l, g, j, t, d * life * level, pos)
                    }
                } else {
                    // A comet or raindrop: bright head, tail behind it.
                    val dir = if (vel > 0f) 1f else -1f
                    val head = pos * scale
                    val len = max(1f, tail * scale)
                    val a = if (dir > 0) head - len else head
                    val b = if (dir > 0) head + 1f else head + len
                    for (j in max(0, floor(a).toInt())..min(v - 1, ceil(b).toInt())) {
                        val back = (head - j) * dir                     // 0 at the head, len at the end of the tail
                        val value = when {
                            back < -1f -> 0f
                            back < 0f -> 1f + back
                            back <= len -> (1f - back / len).let { it * it }
                            else -> 0f
                        }
                        if (value > 0f) paint(l, g, j, t + back / max(1f, scale) * 0.3f, value * life * level, pos)
                    }
                }
            }
        }
    }
}
