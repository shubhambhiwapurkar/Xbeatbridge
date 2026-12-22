package app.beatbridge.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.beatbridge.Brain
import app.beatbridge.BrainEvent
import app.beatbridge.BrainFeed
import app.beatbridge.BrainGfx
import app.beatbridge.BrainScope
import app.beatbridge.BrainStyle
import app.beatbridge.OutputMode
import app.beatbridge.SceneWatcher
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.PaintMode
import org.jetbrains.skia.PaintStrokeCap
import org.jetbrains.skia.PaintStrokeJoin
import org.jetbrains.skia.Path
import org.jetbrains.skia.RRect
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Typeface

/** [BrainGfx] on a Skia canvas (what Compose Desktop draws with). */
class SkiaBrainGfx : BrainGfx {
    lateinit var c: org.jetbrains.skia.Canvas
    private val fill = Paint().apply { isAntiAlias = true }
    private val stroke = Paint().apply {
        isAntiAlias = true; mode = PaintMode.STROKE; strokeCap = PaintStrokeCap.ROUND; strokeJoin = PaintStrokeJoin.ROUND
    }
    private val path = Path()
    private val fonts = HashMap<Long, Font>()
    private var bytes = ByteArray(0)

    private fun face(bold: Boolean): Typeface? {
        val style = if (bold) FontStyle.BOLD else FontStyle.NORMAL
        val mgr = FontMgr.default
        return listOf("Segoe UI", "Inter", "Helvetica Neue", "DejaVu Sans", null).firstNotNullOfOrNull { runCatching { mgr.matchFamilyStyle(it, style) }.getOrNull() }
    }
    private val regularFace by lazy { face(false) }
    private val boldFace by lazy { face(true) }

    private fun font(size: Float, bold: Boolean): Font {
        val key = (size * 10).toLong() * 2 + if (bold) 1 else 0
        return fonts.getOrPut(key) { Font(if (bold) boldFace else regularFace, size) }
    }

    override fun rect(x: Float, y: Float, w: Float, h: Float, argb: Int) { fill.color = argb; c.drawRect(Rect.makeXYWH(x, y, w, h), fill) }
    override fun roundRect(x: Float, y: Float, w: Float, h: Float, r: Float, argb: Int) {
        fill.color = argb; c.drawRRect(RRect.makeXYWH(x, y, w, h, r), fill)
    }
    override fun circle(cx: Float, cy: Float, r: Float, argb: Int) { fill.color = argb; c.drawCircle(cx, cy, r, fill) }
    override fun ring(cx: Float, cy: Float, r: Float, width: Float, argb: Int) {
        stroke.color = argb; stroke.strokeWidth = width; c.drawCircle(cx, cy, r, stroke)
    }
    override fun sector(cx: Float, cy: Float, r0: Float, r1: Float, startDeg: Float, sweepDeg: Float, argb: Int) {
        val a = startDeg - 90f
        path.reset()
        path.arcTo(Rect.makeLTRB(cx - r1, cy - r1, cx + r1, cy + r1), a, sweepDeg, true)
        path.arcTo(Rect.makeLTRB(cx - r0, cy - r0, cx + r0, cy + r0), a + sweepDeg, -sweepDeg, false)
        path.closePath()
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
        path.lineTo(xs[n - 1], baseY); path.closePath()
        fill.color = argb; c.drawPath(path, fill)
    }
    override fun text(s: String, x: Float, y: Float, size: Float, argb: Int, bold: Boolean, align: Int) {
        val f = font(size, bold)
        val w = if (align == 0) 0f else f.measureTextWidth(s)
        fill.color = argb
        c.drawString(s, x - if (align == 1) w / 2 else if (align == 2) w else 0f, y, f, fill)
    }
    override fun measure(s: String, size: Float, bold: Boolean): Float = font(size, bold).measureTextWidth(s)
    override fun clipRound(x: Float, y: Float, w: Float, h: Float, r: Float) { c.save(); c.clipRRect(RRect.makeXYWH(x, y, w, h, r), true) }
    override fun unclip() { c.restore() }
    override fun image(px: IntArray, pw: Int, ph: Int, x: Float, y: Float, w: Float, h: Float, radius: Float) {
        val n = pw * ph
        if (bytes.size != n * 4) bytes = ByteArray(n * 4)
        for (i in 0 until n) {
            val v = px[i]
            bytes[i * 4] = v.toByte(); bytes[i * 4 + 1] = (v shr 8).toByte(); bytes[i * 4 + 2] = (v shr 16).toByte(); bytes[i * 4 + 3] = (v ushr 24).toByte()
        }
        val img = Image.makeRaster(ImageInfo(pw, ph, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), bytes, pw * 4)
        c.save()
        c.clipRRect(RRect.makeXYWH(x, y, w, h, radius), true)
        c.drawImageRect(img, Rect.makeWH(pw.toFloat(), ph.toFloat()), Rect.makeXYWH(x, y, w, h), SamplingMode.LINEAR, null, true)
        c.restore()
        img.close()
    }
}

/** The PC's Brain history, kept across recompositions (updated while the Live screen shows). */
object DesktopBrain {
    val feed = BrainFeed()
    val watcher = SceneWatcher()
}

/** The Brain card on the Live screen: follows the running show by itself. */
@Composable
fun BrainCard() {
    var tick by remember { mutableIntStateOf(0) }
    var scene by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        DesktopShow.live.collect { l ->
            val feed = DesktopBrain.feed
            if (l == null) { feed.clear(); scene = ""; tick++; return@collect }
            val runner = DesktopShow.runner
            val cfg = DesktopConfig
            val section = if (cfg.autoShow && cfg.outputMode == OutputMode.DDP) runner?.director?.section?.label.orEmpty() else ""
            feed.push(l.frame, runner?.brain?.snapshot, section)
            DesktopBrain.watcher.observe(runner?.brain, l.scene)
            scene = l.scene
            tick++
        }
    }
    BrainContent(DesktopBrain.feed, DesktopShow.runner?.brain, scene, tick)
}

/** Everything in the Brain card, from a [feed] and a [brain]. Stateless apart from "show all", so tests can render it. */
@Composable
fun BrainContent(feed: BrainFeed, brain: Brain?, scene: String, tick: Int, nowMs: Long = System.currentTimeMillis()) {
    var all by remember { mutableStateOf(false) }
    val gfx = remember { SkiaBrainGfx() }
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Brain", color = C.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text("What the show hears, what it does and why", color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val hDp = BrainScope.preferredHeightDp(maxWidth.value)
            Canvas(Modifier.fillMaxWidth().height(hDp.dp)) {
                @Suppress("UNUSED_EXPRESSION") tick
                drawIntoCanvas { cv ->
                    gfx.c = cv.nativeCanvas
                    BrainScope.draw(gfx, size.width, size.height, feed, density)
                }
            }
        }
        val s = feed.snapshot
        Spacer(Modifier.height(16.dp))
        Label("WHAT THE LIGHTS ARE DOING")
        Text(s.look.ifEmpty { scene.ifEmpty { "Waiting for music" } }, color = C.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 4.dp))
        for (l in s.layers) Text("•  $l", color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 3.dp))
        if (s.modulations.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Label("WHAT DRIVES WHAT")
            val rows = minOf(6, s.modulations.size)
            Canvas(Modifier.fillMaxWidth().padding(top = 4.dp).height(BrainScope.modsHeightDp(rows).dp)) {
                @Suppress("UNUSED_EXPRESSION") tick
                drawIntoCanvas { cv -> gfx.c = cv.nativeCanvas; BrainScope.drawMods(gfx, size.width, s.modulations, density, rows) }
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Label("DECISIONS") }
            val events = brain?.events(40).orEmpty()
            if (events.size > 8) Text(if (all) "Show fewer" else "Show all ${events.size}", color = C.accentB, fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { all = !all }.padding(horizontal = 8.dp, vertical = 4.dp))
        }
        val events = brain?.events(if (all) 40 else 8).orEmpty()
        if (events.isEmpty()) Text("Start the show: every move the show makes appears here, with the reason.", color = C.dim, fontSize = 13.sp,
            modifier = Modifier.padding(top = 6.dp))
        val tickSeconds = tick / 15   // "time ago" updates without rebuilding every frame
        @Suppress("UNUSED_EXPRESSION") tickSeconds
        for ((i, e) in events.asReversed().withIndex()) EventRow(e, newest = i == 0, nowMs = nowMs)
    }
}

@Composable
private fun Label(t: String) = Text(t, color = C.dim, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)

@Composable
private fun EventRow(e: BrainEvent, newest: Boolean, nowMs: Long) {
    val color = Color(BrainStyle.color(e.kind))
    val shape = RoundedCornerShape(14.dp)
    var m = Modifier.padding(top = 6.dp).fillMaxWidth().clip(shape).background(if (newest) C.surface2 else C.bg)
    if (newest) m = m.border(1.dp, color.copy(alpha = 0.4f), shape)
    Row(m.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.size(26.dp).clip(RoundedCornerShape(12.dp)).background(color.copy(alpha = 0.33f)), contentAlignment = Alignment.Center) {
            Text(BrainStyle.icon(e.kind), color = Color.White, fontSize = 13.sp)
        }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Row {
                Text(BrainStyle.label(e.kind).uppercase(), color = color, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp,
                    modifier = Modifier.weight(1f))
                Text(BrainStyle.ago(e.timeMs, nowMs), color = C.dim, fontSize = 11.sp)
            }
            Text(e.text, color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 2.dp))
            if (e.reason.isNotBlank()) Text(e.reason, color = C.dim, fontSize = 12.5.sp, maxLines = 3, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp))
        }
    }
}
