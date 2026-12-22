package app.beatbridge

import kotlin.math.max
import kotlin.math.min

/**
 * Draws the Brain panel's live graphics with any [BrainGfx]: the spectrogram with the energy
 * curve over it, the note wheel with the tempo in the middle, the drum hits and the bar. The
 * phone and the PC draw the same picture from the same code. [d] is pixels per dp.
 */
object BrainScope {
    private val xs = FloatArray(512)
    private val ys = FloatArray(512)
    private var px = IntArray(0)

    /** Height in dp that suits [widthDp]: side by side on wide screens, stacked on phones. */
    fun preferredHeightDp(widthDp: Float): Float = if (widthDp >= 520f) 230f else 290f

    fun draw(g: BrainGfx, w: Float, h: Float, f: BrainFeed, d: Float) {
        val wide = w / h > 2.2f
        if (wide) {
            val side = (w * 0.3f).coerceIn(150 * d, 240 * d)
            val gap = 14 * d
            spectrum(g, 0f, 0f, w - side - gap, h, f, d)
            sideColumn(g, w - side, 0f, side, h, f, d)
        } else {
            val top = h * 0.48f
            spectrum(g, 0f, 0f, w, top, f, d)
            sideRow(g, 0f, top + 12 * d, w, h - top - 12 * d, f, d)
        }
    }

    // ---- spectrogram + energy -------------------------------------------------------------

    private fun spectrum(g: BrainGfx, x: Float, y: Float, w: Float, h: Float, f: BrainFeed, d: Float) {
        val r = 14 * d
        g.roundRect(x, y, w, h, r, BrainStyle.SURFACE2)
        val cols = f.columns
        if (f.rows > 0) {
            if (px.size != cols * f.rows) px = IntArray(cols * f.rows)
            if (f.spectrogramPixels(px)) g.image(px, cols, f.rows, x, y, w, h, r)
        }
        // Energy curve over the spectrogram, newest on the right.
        g.clipRound(x, y, w, h, r)
        val n = min(f.filled, xs.size)
        if (n > 1) {
            val step = w / (cols - 1)
            val x0 = x + w - 8 * d - (n - 1) * step
            for (i in 0 until n) {
                xs[i] = x0 + i * step
                ys[i] = y + h - 6 * d - f.energyAt(f.filled - n + i) * (h - 30 * d)
            }
            g.area(xs, ys, n, y + h, BrainStyle.alpha(0xFFFFFF, 0.07f))
            g.polyline(xs, ys, n, 2f * d, BrainStyle.alpha(0xFFFFFF, 0.85f))
            g.circle(xs[n - 1], ys[n - 1], 3.5f * d + f.beatGlow * 3 * d, 0xFFFFFFFF.toInt())
        }
        g.unclip()
        // Labels, on dark pills so they read over bright sound.
        tag(g, "WHAT IT HEARS", x + 10 * d, y + 10 * d, d, bold = true, a = 0.9f)
        tag(g, "treble", x + w - 10 * d, y + 10 * d, d, right = true, a = 0.6f)
        tag(g, "bass", x + w - 10 * d, y + h - 28 * d, d, right = true, a = 0.6f)
        tag(g, "energy ${(f.energy * 100).toInt()}%", x + 10 * d, y + h - 28 * d, d, bold = true, a = 0.9f)
    }

    private fun tag(g: BrainGfx, s: String, x: Float, top: Float, d: Float, bold: Boolean = false, right: Boolean = false, a: Float) {
        val size = 10.5f * d
        val tw = g.measure(s, size, bold)
        val pw = tw + 14 * d
        val ph = 18 * d
        val px = if (right) x - pw else x
        g.roundRect(px, top, pw, ph, ph / 2, BrainStyle.alpha(BrainStyle.BG, 0.62f))
        g.text(s, px + 7 * d, top + 13 * d, size, BrainStyle.alpha(0xFFFFFF, a), bold)
    }

    // ---- wheel, drums, bar ----------------------------------------------------------------

    private fun sideColumn(g: BrainGfx, x: Float, y: Float, w: Float, h: Float, f: BrainFeed, d: Float) {
        val drumsH = 50 * d; val barH = 14 * d; val keyH = 20 * d; val gaps = 3 * 8 * d
        val dia = min(w, h - drumsH - barH - keyH - gaps)
        wheel(g, x + w / 2, y + dia / 2, dia / 2, f, d)
        var yy = y + dia + 8 * d
        keyLine(g, x + w / 2, yy + 13 * d, f, d, align = 1)
        yy += keyH + 8 * d
        drums(g, x, yy, w, drumsH, f, d)
        yy += drumsH + 8 * d
        bar(g, x, yy, w, barH, f, d)
    }

    private fun sideRow(g: BrainGfx, x: Float, y: Float, w: Float, h: Float, f: BrainFeed, d: Float) {
        val dia = min(h, w * 0.46f)
        wheel(g, x + dia / 2, y + h / 2, dia / 2, f, d)
        val rx = x + dia + 16 * d
        val rw = w - dia - 16 * d
        val drumsH = 50 * d; val barH = 14 * d
        val block = 22 * d + drumsH + 12 * d + barH
        var yy = y + (h - block) / 2
        keyLine(g, rx, yy + 14 * d, f, d, align = 0)
        yy += 22 * d
        drums(g, rx, yy, rw, drumsH, f, d)
        yy += drumsH + 12 * d
        bar(g, rx, yy, rw, barH, f, d)
    }

    private fun keyLine(g: BrainGfx, x: Float, y: Float, f: BrainFeed, d: Float, align: Int) {
        val key = f.snapshot.key.ifEmpty {
            if (!f.hasChroma) "" else {
                var best = 0
                for (i in 1 until 12) if (f.chroma[i] > f.chroma[best]) best = i
                if (f.chroma[best] > 0.15f) "${BrainStyle.NOTES[best]} strongest" else ""
            }
        }
        val section = f.section
        val s = listOf(section, key).filter { it.isNotEmpty() }.joinToString("  ·  ").ifEmpty { "Listening…" }
        g.text(s, x, y, 13f * d, BrainStyle.TEXT, bold = true, align = align)
    }

    private fun wheel(g: BrainGfx, cx: Float, cy: Float, r: Float, f: BrainFeed, d: Float) {
        var best = -1
        if (f.hasChroma) { best = 0; for (i in 1 until 12) if (f.chroma[i] > f.chroma[best]) best = i }
        val r0 = r * 0.64f
        for (i in 0 until 12) {
            val v = if (f.hasChroma) f.chroma[i] else 0f
            val col = if (f.hasChroma) BrainStyle.hsv(BrainStyle.noteHue(i), 0.78f, 0.22f + 0.78f * v) else BrainStyle.SURFACE2
            val outer = if (i == best) r else r - 4 * d
            g.sector(cx, cy, r0, outer, i * 30f + 1.5f, 27f, col)
        }
        // Beat pulse ring and the tempo.
        g.circle(cx, cy, r0 - 5 * d, BrainStyle.SURFACE)
        if (f.beatGlow > 0.05f) g.ring(cx, cy, r0 - 5 * d, 2.5f * d, BrainStyle.alpha(BrainStyle.ORANGE, f.beatGlow))
        val sure = f.tempoSure
        g.text(if (sure) "${f.bpm.toInt()}" else "—", cx, cy + 9 * d, 26f * d, BrainStyle.TEXT, bold = true, align = 1)
        g.text(if (sure) "BPM" else "finding tempo", cx, cy + 25 * d, 9.5f * d, BrainStyle.DIM, bold = true, align = 1)
        if (best >= 0 && f.chroma[best] > 0.15f) {
            // Name the strongest note on its segment.
            val a = Math.toRadians((best * 30.0 + 15.0))
            val rr = (r0 + r) / 2
            g.text(BrainStyle.NOTES[best], cx + (rr * Math.sin(a)).toFloat(), cy - (rr * Math.cos(a)).toFloat() + 4 * d, 11f * d, 0xFF0B0D12.toInt(), bold = true, align = 1)
        }
    }

    private fun drums(g: BrainGfx, x: Float, y: Float, w: Float, h: Float, f: BrainFeed, d: Float) {
        val items = arrayOf(Triple("KICK", f.kick, BrainStyle.PINK), Triple("SNARE", f.snare, BrainStyle.ORANGE), Triple("HATS", f.hat, BrainStyle.BLUE))
        val cw = w / items.size
        val rad = min(cw * 0.22f, h * 0.3f)
        for ((i, it) in items.withIndex()) {
            val (label, v, c) = it
            val cx = x + cw * (i + 0.5f)
            val cy = y + rad + 2 * d
            if (v > 0.05f) g.circle(cx, cy, rad * (1.2f + 0.9f * v), BrainStyle.alpha(c, 0.25f * v))
            g.circle(cx, cy, rad, BrainStyle.SURFACE2)
            if (v > 0.02f) g.circle(cx, cy, rad * (0.35f + 0.65f * v), BrainStyle.alpha(c, 0.35f + 0.65f * v))
            g.text(label, cx, y + h - 2 * d, 9.5f * d, if (v > 0.3f) BrainStyle.TEXT else BrainStyle.DIM, bold = true, align = 1)
        }
    }

    private fun bar(g: BrainGfx, x: Float, y: Float, w: Float, h: Float, f: BrainFeed, d: Float) {
        val gap = 6 * d
        val bw = (w - gap * 3) / 4
        val sure = f.tempoSure
        for (b in 0 until 4) {
            val bx = x + b * (bw + gap)
            g.roundRect(bx, y, bw, h, h / 2, BrainStyle.SURFACE2)
            if (!sure) continue
            val now = b == f.beatInBar
            val past = b < f.beatInBar
            val fill = when { past -> 1f; now -> f.beatPhase.coerceIn(0f, 1f); else -> 0f }
            if (fill > 0f) {
                val c = if (b == 0) BrainStyle.PINK else BrainStyle.ORANGE
                g.roundRect(bx, y, max(h, bw * fill), h, h / 2, BrainStyle.alpha(c, if (now) 1f else 0.45f))
            }
        }
    }

    // ---- modulation routes ----------------------------------------------------------------

    /** Height in dp for [rows] modulation rows. */
    fun modsHeightDp(rows: Int) = rows * 26f

    /** Live modulation routes as labelled bars ("kick → comet speed"), at most [maxRows]. */
    fun drawMods(g: BrainGfx, w: Float, mods: List<Pair<String, Float>>, d: Float, maxRows: Int = 6) {
        val rowH = 26 * d
        val labelW = min(w * 0.58f, 260 * d)
        for ((i, m) in mods.take(maxRows).withIndex()) {
            val y = i * rowH
            g.text(m.first, 0f, y + 17 * d, 12.5f * d, BrainStyle.TEXT)
            val bx = labelW + 8 * d
            val bw = w - bx
            val bh = 8 * d
            val by = y + (rowH - bh) / 2
            g.roundRect(bx, by, bw, bh, bh / 2, BrainStyle.SURFACE2)
            val v = m.second.coerceIn(0f, 1f)
            if (v > 0.01f) g.roundRect(bx, by, max(bh, bw * v), bh, bh / 2, BrainStyle.lerp(BrainStyle.ORANGE, BrainStyle.PINK, v))
        }
    }
}
