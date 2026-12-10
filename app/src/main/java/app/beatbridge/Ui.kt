package app.beatbridge

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

object UiColors {
    val bg = Color.parseColor("#0B0D12")
    val surface = Color.parseColor("#151922")
    val surface2 = Color.parseColor("#1F2430")
    val stroke = Color.parseColor("#2A3040")
    val text = Color.parseColor("#F1F3F8")
    val dim = Color.parseColor("#8E95A5")
    val accentA = Color.parseColor("#FF3D7F")
    val accentB = Color.parseColor("#FF8A3D")
    val good = Color.parseColor("#3DDC97")
    val calm = Color.parseColor("#5AB8FF")
    val groove = Color.parseColor("#B57BFF")
    val peak = Color.parseColor("#FF5C7A")
}

fun Context.dp(v: Number): Int = (v.toFloat() * resources.displayMetrics.density + 0.5f).toInt()

fun Context.rounded(color: Int, radiusDp: Int = 16, strokeColor: Int? = null, strokeDp: Int = 1) =
    GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat(); setColor(color)
        if (strokeColor != null) setStroke(dp(strokeDp), strokeColor)
    }

fun Context.accentGradient(radiusDp: Int = 30) =
    GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(UiColors.accentA, UiColors.accentB)).apply {
        cornerRadius = dp(radiusDp).toFloat()
    }

fun Context.text(t: String, sizeSp: Float = 15f, color: Int = UiColors.text, bold: Boolean = false) = TextView(this).apply {
    text = t; textSize = sizeSp; setTextColor(color)
    if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    setLineSpacing(0f, 1.15f)
}

fun Context.card(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(16), dp(14), dp(16), dp(16))
    background = rounded(UiColors.surface, 20)
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(12) }
}

fun Context.cardTitle(t: String, sub: String? = null): View = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    addView(text(t, 17f, bold = true))
    if (sub != null) addView(text(sub, 13f, UiColors.dim).apply { setPadding(0, dp(2), 0, 0) })
    setPadding(0, 0, 0, dp(10))
}

fun Context.pillButton(t: String, primary: Boolean, onClick: () -> Unit) = TextView(this).apply {
    text = t; textSize = 15f; gravity = Gravity.CENTER
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    setTextColor(if (primary) Color.WHITE else UiColors.text)
    background = if (primary) accentGradient(24) else rounded(UiColors.surface2, 24)
    setPadding(dp(18), dp(11), dp(18), dp(11))
    isClickable = true
    setOnClickListener { onClick() }
}

/** iOS-style segmented control. */
class Segmented(ctx: Context, options: List<String>, selected: Int, private val onChange: (Int) -> Unit) : LinearLayout(ctx) {
    private val items = ArrayList<TextView>()
    var selected = selected
        private set

    init {
        orientation = HORIZONTAL
        background = ctx.rounded(UiColors.surface2, 14)
        setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4))
        options.forEachIndexed { i, o ->
            val tv = ctx.text(o, 14f, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(ctx.dp(6), ctx.dp(9), ctx.dp(6), ctx.dp(9))
                setOnClickListener { select(i, true) }
            }
            items += tv
            addView(tv, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        select(selected, false)
    }

    fun select(i: Int, notify: Boolean) {
        selected = i
        items.forEachIndexed { k, tv ->
            tv.background = if (k == i) context.accentGradient(11) else null
            tv.setTextColor(if (k == i) Color.WHITE else UiColors.dim)
        }
        if (notify) onChange(i)
    }
}

fun Context.toggleRow(title: String, sub: String?, checked: Boolean, onChange: (Boolean) -> Unit): View {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(8), 0, dp(8))
    }
    val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    texts.addView(text(title, 15f))
    if (sub != null) texts.addView(text(sub, 12.5f, UiColors.dim))
    row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    val sw = Switch(this).apply {
        isChecked = checked
        thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Color.WHITE, Color.parseColor("#C9CED8")),
        )
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(UiColors.accentB, UiColors.stroke),
        )
        setOnCheckedChangeListener { _, c -> onChange(c) }
    }
    row.addView(sw)
    row.setOnClickListener { sw.toggle() }
    return row
}

fun Context.sliderRow(
    title: String, max: Int, value: Int, fmt: (Int) -> String,
    onRelease: ((Int) -> Unit)? = null, onChange: (Int) -> Unit,
): View {
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, dp(2)) }
    val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    head.addView(text(title, 15f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    val v = text(fmt(value), 14f, UiColors.accentB, bold = true)
    head.addView(v)
    box.addView(head)
    box.addView(SeekBar(this).apply {
        this.max = max; progress = value
        progressTintList = ColorStateList.valueOf(UiColors.accentB)
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
        progressBackgroundTintList = ColorStateList.valueOf(UiColors.stroke)
        setPadding(dp(4), dp(10), dp(4), dp(6))
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { v.text = fmt(p); if (fromUser) onChange(p) }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) { onRelease?.invoke(progress) }
        })
    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    return box
}

fun Context.chip(t: String, selected: Boolean, onClick: () -> Unit) = text(t, 14f, if (selected) Color.WHITE else UiColors.text, bold = true).apply {
    background = if (selected) accentGradient(18) else rounded(UiColors.surface2, 18, UiColors.stroke)
    setPadding(dp(14), dp(8), dp(14), dp(8))
    setOnClickListener { onClick() }
}

/** Lays children out left to right, wrapping onto new lines. */
class FlowLayout(ctx: Context, private val gapDp: Int = 8) : ViewGroup(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val gap = context.dp(gapDp)
        var x = 0; var y = 0; var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            measureChild(c, MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), heightMeasureSpec)
            if (x > 0 && x + c.measuredWidth > maxW) { x = 0; y += rowH + gap; rowH = 0 }
            x += c.measuredWidth + gap
            rowH = max(rowH, c.measuredHeight)
        }
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), y + rowH + paddingTop + paddingBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l - paddingLeft - paddingRight
        val gap = context.dp(gapDp)
        var x = 0; var y = 0; var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (x > 0 && x + c.measuredWidth > maxW) { x = 0; y += rowH + gap; rowH = 0 }
            c.layout(paddingLeft + x, paddingTop + y, paddingLeft + x + c.measuredWidth, paddingTop + y + c.measuredHeight)
            x += c.measuredWidth + gap
            rowH = max(rowH, c.measuredHeight)
        }
    }
}

/** A rounded bar showing a palette's gradient. */
class PaletteBar(ctx: Context, private val palette: Palette) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val colors = IntArray(palette.argb.size + 1) { palette.argb[it % palette.argb.size] }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        paint.shader = LinearGradient(0f, 0f, w.toFloat(), 0f, colors, null, Shader.TileMode.CLAMP)
    }
    override fun onDraw(c: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        val r = height / 2f
        c.drawRoundRect(rect, r, r, paint)
    }
}

/** Shows what the LED strip is showing, as glowing dots. */
class LedStripView(ctx: Context) : View(ctx) {
    private var rgb: ByteArray? = null
    private var count = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bg = Paint().apply { color = UiColors.surface2 }
    private val rect = RectF()

    fun update(data: ByteArray?, pixels: Int) { rgb = data; count = pixels; invalidate() }
    fun clear() { rgb = null; invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        c.drawRoundRect(rect, h / 2, h / 2, bg)
        val data = rgb
        val cells = 48
        val pad = h * 0.3f
        val step = (w - 2 * pad) / cells
        val rad = min(step * 0.42f, h * 0.22f)
        for (k in 0 until cells) {
            var r = 30; var g = 34; var b = 44
            if (data != null && count > 0) {
                // average the LEDs that fall in this cell
                val a = k * count / cells; val z = max(a + 1, (k + 1) * count / cells)
                var sr = 0; var sg = 0; var sb = 0
                for (i in a until min(z, count)) {
                    sr += data[i * 3].toInt() and 0xFF; sg += data[i * 3 + 1].toInt() and 0xFF; sb += data[i * 3 + 2].toInt() and 0xFF
                }
                val nn = max(1, min(z, count) - a)
                // undo LED gamma a little so dim colours stay visible on screen
                r = boost(sr / nn); g = boost(sg / nn); b = boost(sb / nn)
            }
            val cx = pad + step * (k + 0.5f); val cy = h / 2
            paint.color = Color.argb(70, r, g, b)
            c.drawCircle(cx, cy, rad * 2.1f, paint)
            paint.color = Color.rgb(max(r, 30), max(g, 34), max(b, 44))
            c.drawCircle(cx, cy, rad, paint)
        }
    }

    private fun boost(v: Int) = (Math.sqrt(v / 255.0) * 255).toInt()
}

/** 16-band meter plus a beat light, drawn from the same (delayed) frames the LEDs get. */
class SpectrumView(ctx: Context) : View(ctx) {
    private val bands = FloatArray(AudioAnalyzer.NUM_BANDS)
    private var beatGlow = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    var palette: Palette = Palettes.byName("Sunset")

    fun update(f: AudioFrame) {
        for (i in bands.indices) bands[i] = f.bands[i] / 254f
        beatGlow = if (f.beat) 1f else beatGlow * 0.8f
        invalidate()
    }

    fun clear() { bands.fill(0f); beatGlow = 0f; invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val d = resources.displayMetrics.density
        val n = bands.size
        val gap = 5f * d
        val bw = (w - gap * (n - 1)) / n
        for (i in 0 until n) {
            val x = i * (bw + gap)
            val bh = max(bw * 0.6f, h * bands[i])
            paint.color = palette.colorAt(i / (n - 1f) * 0.85f)
            paint.alpha = 255
            rect.set(x, h - bh, x + bw, h)
            c.drawRoundRect(rect, bw / 2, bw / 2, paint)
        }
        if (beatGlow > 0.05f) {
            paint.color = Color.WHITE
            paint.alpha = (beatGlow * 40).toInt()
            rect.set(0f, 0f, w, h)
            c.drawRoundRect(rect, 12 * d, 12 * d, paint)
        }
    }
}
