package app.beatbridge

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** [BrainGfx] on an Android [Canvas]. One per view; paints are reused between frames. */
private class AndroidBrainGfx : BrainGfx {
    lateinit var c: Canvas
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val textP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpP = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val bold = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)
    private val r = RectF()
    private val path = Path()
    private val src = Rect()
    private var bmp: Bitmap? = null

    override fun rect(x: Float, y: Float, w: Float, h: Float, argb: Int) { fill.color = argb; c.drawRect(x, y, x + w, y + h, fill) }
    override fun roundRect(x: Float, y: Float, w: Float, h: Float, r: Float, argb: Int) {
        fill.color = argb; this.r.set(x, y, x + w, y + h); c.drawRoundRect(this.r, r, r, fill)
    }
    override fun circle(cx: Float, cy: Float, r: Float, argb: Int) { fill.color = argb; c.drawCircle(cx, cy, r, fill) }
    override fun ring(cx: Float, cy: Float, r: Float, width: Float, argb: Int) {
        stroke.color = argb; stroke.strokeWidth = width; c.drawCircle(cx, cy, r, stroke)
    }
    override fun sector(cx: Float, cy: Float, r0: Float, r1: Float, startDeg: Float, sweepDeg: Float, argb: Int) {
        // Android angles start at 3 o'clock; ours at 12.
        val a = startDeg - 90f
        path.reset()
        r.set(cx - r1, cy - r1, cx + r1, cy + r1)
        path.arcTo(r, a, sweepDeg, true)
        r.set(cx - r0, cy - r0, cx + r0, cy + r0)
        path.arcTo(r, a + sweepDeg, -sweepDeg)
        path.close()
        fill.color = argb; c.drawPath(path, fill)
    }
    override fun polyline(xs: FloatArray, ys: FloatArray, n: Int, width: Float, argb: Int) {
        if (n < 2) return
        path.reset(); path.moveTo(xs[0], ys[0])
        for (i in 1 until n) path.lineTo(xs[i], ys[i])
        stroke.color = argb; stroke.strokeWidth = width; c.drawPath(path, stroke)
    }
    override fun area(xs: FloatArray, ys: FloatArray, n: Int, baseY: Float, argb: Int) {
        if (n < 2) return
        path.reset(); path.moveTo(xs[0], baseY)
        for (i in 0 until n) path.lineTo(xs[i], ys[i])
        path.lineTo(xs[n - 1], baseY); path.close()
        fill.color = argb; c.drawPath(path, fill)
    }
    override fun text(s: String, x: Float, y: Float, size: Float, argb: Int, bold: Boolean, align: Int) {
        textP.color = argb; textP.textSize = size; textP.typeface = if (bold) this.bold else regular
        textP.textAlign = when (align) { 1 -> Paint.Align.CENTER; 2 -> Paint.Align.RIGHT; else -> Paint.Align.LEFT }
        c.drawText(s, x, y, textP)
    }
    override fun measure(s: String, size: Float, bold: Boolean): Float {
        textP.textSize = size; textP.typeface = if (bold) this.bold else regular
        return textP.measureText(s)
    }
    override fun clipRound(x: Float, y: Float, w: Float, h: Float, r: Float) {
        c.save(); path.reset(); this.r.set(x, y, x + w, y + h); path.addRoundRect(this.r, r, r, Path.Direction.CW); c.clipPath(path)
    }
    override fun unclip() { c.restore() }
    override fun image(px: IntArray, pw: Int, ph: Int, x: Float, y: Float, w: Float, h: Float, radius: Float) {
        val b = bmp?.takeIf { it.width == pw && it.height == ph } ?: Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).also { bmp = it }
        b.setPixels(px, 0, pw, 0, 0, pw, ph)
        c.save()
        path.reset(); r.set(x, y, x + w, y + h); path.addRoundRect(r, radius, radius, Path.Direction.CW)
        c.clipPath(path)
        src.set(0, 0, pw, ph)
        c.drawBitmap(b, src, r, bmpP)
        c.restore()
    }
}

/** The live graphics: spectrogram, energy, note wheel, drums, bar. Redraws when [refresh]ed. */
class BrainScopeView(ctx: Context, private val feed: BrainFeed, private val fixedHeightDp: Float? = null) : View(ctx) {
    private val gfx = AndroidBrainGfx()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val d = resources.displayMetrics.density
        val hDp = fixedHeightDp ?: BrainScope.preferredHeightDp(w / d)
        setMeasuredDimension(w, (hDp * d).toInt())
    }

    override fun onDraw(c: Canvas) {
        gfx.c = c
        BrainScope.draw(gfx, width.toFloat(), height.toFloat(), feed, resources.displayMetrics.density)
    }
}

/** Live modulation routes as labelled bars. */
class BrainModsView(ctx: Context, private val feed: BrainFeed, private val maxRows: Int) : View(ctx) {
    private val gfx = AndroidBrainGfx()
    private var rows = 0

    fun refresh() {
        val n = minOf(maxRows, feed.snapshot.modulations.size)
        if (n != rows) { rows = n; requestLayout() }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val d = resources.displayMetrics.density
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (BrainScope.modsHeightDp(rows) * d).toInt())
    }

    override fun onDraw(c: Canvas) {
        gfx.c = c
        BrainScope.drawMods(gfx, width.toFloat(), feed.snapshot.modulations, resources.displayMetrics.density, maxRows)
    }
}

/**
 * The Brain panel: what the show hears, what the lights are doing and why, and every decision
 * it makes. [full] is the full-screen version (bigger, longer feed). All panels share one
 * [BrainFeed]; call [refresh] after each frame (cheap when the panel isn't on screen).
 */
class BrainPanel(ctx: Context, private val feed: BrainFeed, private val full: Boolean, onExpand: (() -> Unit)? = null) : LinearLayout(ctx) {
    private val scope = BrainScopeView(ctx, feed, if (full) 300f else null)
    private val lookText: TextView
    private val layersText: TextView
    private val mods = BrainModsView(ctx, feed, if (full) 8 else 4)
    private val modsLabel: TextView
    private val feedBox = LinearLayout(ctx).apply { orientation = VERTICAL }
    private val emptyText: TextView
    private var lastTextsMs = 0L
    private var shownKey = ""
    private val maxEvents = if (full) 40 else 6
    var brain: Brain? = null

    init {
        orientation = VERTICAL
        if (!full) {
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(16))
            background = ctx.rounded(UiColors.surface, 20)
        }
        val head = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val titles = LinearLayout(ctx).apply { orientation = VERTICAL }
        titles.addView(ctx.text("Brain", if (full) 26f else 17f, bold = true))
        titles.addView(ctx.text("What the show hears, what it does and why", 12.5f, UiColors.dim))
        head.addView(titles, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (onExpand != null) head.addView(ctx.text("Full screen  ⤢", 12.5f, UiColors.accentB, bold = true).apply {
            setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(12), ctx.dp(6))
            background = ctx.rounded(UiColors.surface2, 16)
            setOnClickListener { onExpand() }
        })
        addView(head)
        addView(scope, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(12) })
        if (onExpand != null) scope.setOnClickListener { onExpand() }

        addView(label(ctx, "WHAT THE LIGHTS ARE DOING"), LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(16) })
        lookText = ctx.text("", if (full) 18f else 16f, bold = true).apply { setPadding(0, ctx.dp(4), 0, 0) }
        addView(lookText)
        layersText = ctx.text("", 13f, UiColors.dim).apply { setPadding(0, ctx.dp(4), 0, 0) }
        addView(layersText)
        modsLabel = label(ctx, "WHAT DRIVES WHAT")
        addView(modsLabel, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(12) })
        addView(mods, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) })

        addView(label(ctx, "DECISIONS"), LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(16) })
        emptyText = ctx.text("Start the show: every move the show makes appears here, with the reason.", 13f, UiColors.dim).apply { setPadding(0, ctx.dp(6), 0, 0) }
        addView(emptyText)
        addView(feedBox)
        refreshTexts(force = true)
    }

    private fun label(ctx: Context, t: String) = ctx.text(t, 11f, UiColors.dim, bold = true).apply { letterSpacing = 0.08f }

    /** After every frame: redraws the graphics; texts and the feed at most ~3 times a second. */
    fun refresh(scene: String = "") {
        if (!isShown) return
        scope.invalidate()
        mods.refresh()
        val now = System.currentTimeMillis()
        if (now - lastTextsMs > 330) refreshTexts(scene = scene)
    }

    fun clear() { scope.invalidate(); mods.refresh(); refreshTexts(force = true) }

    private fun refreshTexts(force: Boolean = false, scene: String = "") {
        lastTextsMs = System.currentTimeMillis()
        val s = feed.snapshot
        lookText.text = s.look.ifEmpty { scene.ifEmpty { "Waiting for music" } }
        layersText.text = s.layers.joinToString("\n") { "•  $it" }
        layersText.visibility = if (s.layers.isEmpty()) GONE else VISIBLE
        val hasMods = s.modulations.isNotEmpty()
        modsLabel.visibility = if (hasMods) VISIBLE else GONE
        mods.visibility = if (hasMods) VISIBLE else GONE

        val events = brain?.events(maxEvents).orEmpty()
        emptyText.visibility = if (events.isEmpty()) VISIBLE else GONE
        // Rebuild the rows when the feed changed, else just update "time ago" (every ~3 s).
        val key = "${events.size}:${events.lastOrNull()?.timeMs}:${lastTextsMs / 3000}"
        if (!force && key == shownKey) return
        shownKey = key
        feedBox.removeAllViews()
        val now = System.currentTimeMillis()
        for ((i, e) in events.asReversed().withIndex()) feedBox.addView(row(e, now, newest = i == 0))
    }

    private fun row(e: BrainEvent, now: Long, newest: Boolean): View {
        val ctx = context
        val color = BrainStyle.color(e.kind)
        val r = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
            background = ctx.rounded(if (newest) UiColors.surface2 else UiColors.bg, 14, if (newest) color and 0x66FFFFFF else null)
        }
        val badge = TextView(ctx).apply {
            text = BrainStyle.icon(e.kind); textSize = 13f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = ctx.rounded(color and 0x55FFFFFF, 12)
        }
        r.addView(badge, LayoutParams(ctx.dp(26), ctx.dp(26)))
        val body = LinearLayout(ctx).apply { orientation = VERTICAL; setPadding(ctx.dp(10), 0, ctx.dp(8), 0) }
        val top = LinearLayout(ctx).apply { orientation = HORIZONTAL }
        top.addView(ctx.text(BrainStyle.label(e.kind).uppercase(), 10.5f, color, bold = true).apply { letterSpacing = 0.06f },
            LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(ctx.text(BrainStyle.ago(e.timeMs, now), 11f, UiColors.dim))
        body.addView(top)
        body.addView(ctx.text(e.text, 14f, bold = true).apply { setPadding(0, ctx.dp(2), 0, 0) })
        if (e.reason.isNotBlank()) body.addView(ctx.text(e.reason, 12.5f, UiColors.dim).apply {
            setPadding(0, ctx.dp(2), 0, 0)
            if (!full) { maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END }
        })
        r.addView(body, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return r.also {
            it.layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(6) }
        }
    }

    companion object {
        /** Opens the full-screen Brain. Returns the dialog's panel so the caller can refresh it; null when closed. */
        fun showFullScreen(ctx: Context, feed: BrainFeed, brain: () -> Brain?, onClosed: () -> Unit): BrainPanel {
            val dlg = Dialog(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            val panel = BrainPanel(ctx, feed, full = true).apply { this.brain = brain() }
            val page = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(16), ctx.dp(18), ctx.dp(16), ctx.dp(28))
                addView(panel)
            }
            val frame = FrameLayout(ctx).apply { setBackgroundColor(UiColors.bg) }
            frame.addView(ScrollView(ctx).apply { isFillViewport = true; addView(page) })
            frame.addView(ctx.text("✕", 20f, bold = true).apply {
                gravity = Gravity.CENTER
                background = ctx.rounded(UiColors.surface2, 20)
                setOnClickListener { dlg.dismiss() }
            }, FrameLayout.LayoutParams(ctx.dp(40), ctx.dp(40), Gravity.END or Gravity.TOP).apply { topMargin = ctx.dp(14); rightMargin = ctx.dp(14) })
            dlg.setContentView(frame)
            dlg.setOnDismissListener { onClosed() }
            dlg.show()
            return panel
        }
    }
}
