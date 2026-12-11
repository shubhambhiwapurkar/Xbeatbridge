package app.beatbridge

/**
 * Draws a [Look] onto the virtual strip: one or two effects laid out in zones. Zones are
 * mirrored copies where the layout is symmetric (the sides of CENTRE, the outer zones of
 * THIRDS and QUARTERS), so a long strip stays balanced: one effect instance draws both
 * sides and the copy is flipped.
 */
class ZoneRenderer(val look: Look, flashes: Boolean = true) {
    private class Part(val main: Boolean) {
        var fx: Fx? = null
        var buf = FloatArray(0)
        var len = 0
    }

    /** A span of the strip [start, end) showing [part]'s buffer, optionally flipped. */
    private class Span(val start: Int, val end: Int, val part: Int, val flip: Boolean)

    private val second: Effect = look.second ?: look.main.complement(java.util.Random(look.main.ordinal * 31L), flashes)
    private val parts = arrayOf(Part(true), Part(false))
    private var spans: List<Span> = emptyList()
    private var builtFor = -1
    private var builtLayout = ZoneLayout.WHOLE
    private var tmp = FloatArray(0)

    /** The layout actually used on the last render (after falling back for short strips). */
    val layout: ZoneLayout get() = builtLayout

    private fun build(m: Int) {
        val layout = look.layout.fit(m)
        builtFor = m
        builtLayout = layout
        fun at(f: Float) = Math.round(f * m).coerceIn(0, m)
        spans = when (layout) {
            ZoneLayout.WHOLE, ZoneLayout.LAYERED -> listOf(Span(0, m, 0, false))
            ZoneLayout.HALVES -> listOf(Span(0, at(0.5f), 0, true), Span(at(0.5f), m, 1, false))
            ZoneLayout.CENTRE -> listOf(Span(0, at(0.3f), 1, true), Span(at(0.3f), at(0.7f), 0, false), Span(at(0.7f), m, 1, false))
            ZoneLayout.THIRDS -> listOf(Span(0, at(1 / 3f), 0, false), Span(at(1 / 3f), at(2 / 3f), 1, false), Span(at(2 / 3f), m, 0, true))
            ZoneLayout.QUARTERS -> listOf(
                Span(0, at(0.25f), 0, false), Span(at(0.25f), at(0.5f), 1, false),
                Span(at(0.5f), at(0.75f), 1, true), Span(at(0.75f), m, 0, true),
            )
        }
        for ((i, p) in parts.withIndex()) {
            // Each part renders at the length of its first span (copies resample).
            val len = when {
                layout == ZoneLayout.LAYERED -> m
                else -> spans.firstOrNull { it.part == i }?.let { it.end - it.start } ?: 0
            }
            if (len != p.len || p.fx == null) {
                p.len = len
                p.buf = FloatArray(len * 3)
                if (p.fx == null) p.fx = (if (p.main) look.main else second).make()
            }
        }
    }

    fun render(c: FxContext, out: FloatArray, m: Int) {
        if (m != builtFor || look.layout.fit(m) != builtLayout) build(m)
        val savedPalette = c.palette
        val usesSecond = builtLayout.split
        for ((i, p) in parts.withIndex()) {
            if (i == 1 && !usesSecond) continue
            if (p.len <= 0) continue
            p.buf.fill(0f)
            c.palette = if (p.main) look.palette else look.palette2
            p.fx!!.render(c, p.buf, p.len)
        }
        c.palette = savedPalette

        if (builtLayout == ZoneLayout.LAYERED) {
            val a = parts[0].buf; val b = parts[1].buf
            for (k in 0 until m * 3) {
                val x = a[k].coerceIn(0f, 1f); val y = (b[k] * 0.75f).coerceIn(0f, 1f)
                out[k] = 1f - (1f - x) * (1f - y)
            }
            return
        }
        for (s in spans) {
            val p = parts[s.part]
            val len = s.end - s.start
            if (len <= 0 || p.len <= 0) continue
            for (j in 0 until len) {
                var src = if (len == p.len) j else ((j.toLong() * p.len) / len).toInt().coerceIn(0, p.len - 1)
                if (s.flip) src = p.len - 1 - src
                val d = (s.start + j) * 3
                out[d] = p.buf[src * 3]; out[d + 1] = p.buf[src * 3 + 1]; out[d + 2] = p.buf[src * 3 + 2]
            }
        }
    }

    /** Index ranges of the zones on the last render, for overlays such as chop. */
    fun zoneCount(): Int = spans.size
    fun zoneStart(i: Int) = spans[i].start
    fun zoneEnd(i: Int) = spans[i].end
}
