package app.beatbridge.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.beatbridge.AudioAnalyzer
import app.beatbridge.Palette
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

object C {
    val bg = Color(0xFF0B0D12)
    val surface = Color(0xFF151922)
    val surface2 = Color(0xFF1F2430)
    val stroke = Color(0xFF2A3040)
    val text = Color(0xFFF1F3F8)
    val dim = Color(0xFF8E95A5)
    val accentA = Color(0xFFFF3D7F)
    val accentB = Color(0xFFFF8A3D)
    val good = Color(0xFF3DDC97)
    val calm = Color(0xFF5AB8FF)
    val groove = Color(0xFFB57BFF)
    val peak = Color(0xFFFF5C7A)
    val accent = Brush.horizontalGradient(listOf(accentA, accentB))
}

val beatBridgeColors = darkColorScheme(
    primary = C.accentB, secondary = C.accentA, background = C.bg, surface = C.surface,
    onPrimary = Color.White, onBackground = C.text, onSurface = C.text,
)

@Composable
fun Card(modifier: Modifier = Modifier, title: String? = null, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(C.surface).padding(18.dp),
    ) {
        if (title != null) {
            Text(title, color = C.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) Text(subtitle, color = C.dim, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
            Spacer(Modifier.height(12.dp))
        }
        content()
    }
}

@Composable
fun H1(text: String, sub: String? = null) {
    Column(Modifier.padding(bottom = 6.dp)) {
        Text(text, color = C.text, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        if (sub != null) Text(sub, color = C.dim, fontSize = 14.sp)
    }
}

@Composable
fun GroupLabel(text: String, color: Color) {
    Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp,
        modifier = Modifier.padding(top = 18.dp, bottom = 8.dp, start = 4.dp))
}

@Composable
fun PillButton(text: String, primary: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Box(
        modifier.clip(shape)
            .then(if (primary) Modifier.background(C.accent) else Modifier.background(C.surface2))
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = if (primary) Color.White else C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.surface2).padding(4.dp)) {
        options.forEachIndexed { i, o ->
            val sel = i == selected
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(11.dp))
                    .then(if (sel) Modifier.background(C.accent) else Modifier)
                    .clickable { onSelect(i) }.padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) { Text(o, color = if (sel) Color.White else C.dim, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Chips(options: List<String>, selected: Int?, onSelect: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEachIndexed { i, o ->
            val sel = i == selected
            Box(
                Modifier.clip(RoundedCornerShape(18.dp))
                    .then(if (sel) Modifier.background(C.accent) else Modifier.background(C.surface2).border(1.dp, C.stroke, RoundedCornerShape(18.dp)))
                    .clickable { onSelect(i) }.padding(horizontal = 14.dp, vertical = 8.dp),
            ) { Text(o, color = if (sel) Color.White else C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

@Composable
fun ToggleRow(title: String, sub: String? = null, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = C.text, fontSize = 15.sp)
            if (sub != null) Text(sub, color = C.dim, fontSize = 12.5.sp)
        }
        Switch(checked, onChange, colors = SwitchDefaults.colors(
            checkedTrackColor = C.accentB, checkedThumbColor = Color.White,
            uncheckedTrackColor = C.stroke, uncheckedThumbColor = Color(0xFFC9CED8), uncheckedBorderColor = C.stroke,
        ))
    }
}

/** A slider that reports while dragging and saves on release. */
@Composable
fun SliderRow(title: String, value: Float, range: ClosedFloatingPointRange<Float> = 0f..1f, format: (Float) -> String, onChange: (Float) -> Unit) {
    var v by remember(value) { mutableFloatStateOf(value) }
    Column(Modifier.padding(vertical = 4.dp)) {
        Row {
            Text(title, color = C.text, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Text(format(v), color = C.accentB, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            v, onValueChange = { v = it; onChange(it) }, valueRange = range,
            onValueChangeFinished = { DesktopConfig.save() },
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = C.accentB, inactiveTrackColor = C.stroke),
        )
    }
}

@Composable
fun PaletteBar(p: Palette, modifier: Modifier = Modifier) {
    val colors = (p.argb.toList() + p.argb[0]).map { Color(it) }
    Box(modifier.clip(RoundedCornerShape(50)).background(Brush.horizontalGradient(colors)))
}

/** The LED strip as glowing dots (48 cells). */
@Composable
fun LedStrip(rgb: ByteArray?, modifier: Modifier = Modifier) {
    Canvas(modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(20.dp)).background(C.surface2)) {
        val cells = 48
        val pad = size.height * 0.3f
        val step = (size.width - 2 * pad) / cells
        val rad = min(step * 0.42f, size.height * 0.22f)
        val n = (rgb?.size ?: 0) / 3
        for (k in 0 until cells) {
            var r = 30f; var g = 34f; var b = 44f
            if (rgb != null && n > 0) {
                val a = k * n / cells; val z = max(a + 1, (k + 1) * n / cells)
                var sr = 0; var sg = 0; var sb = 0
                for (i in a until min(z, n)) { sr += rgb[i * 3].toInt() and 0xFF; sg += rgb[i * 3 + 1].toInt() and 0xFF; sb += rgb[i * 3 + 2].toInt() and 0xFF }
                val c = max(1, min(z, n) - a)
                r = boost(sr / c); g = boost(sg / c); b = boost(sb / c)
            }
            val center = Offset(pad + step * (k + 0.5f), size.height / 2)
            drawCircle(Color(r / 255f, g / 255f, b / 255f, 0.28f), rad * 2.2f, center)
            drawCircle(Color(max(r, 30f) / 255f, max(g, 34f) / 255f, max(b, 44f) / 255f), rad, center)
        }
    }
}

private fun boost(v: Int) = (sqrt(v / 255.0) * 255).toFloat()

/** 16 GEQ bands coloured by [palette], with a white wash on each beat. */
@Composable
fun Spectrum(bands: IntArray?, beat: Boolean, palette: Palette, modifier: Modifier = Modifier) {
    var glow by remember { mutableStateOf(0f) }
    glow = if (beat) 1f else glow * 0.8f
    Canvas(modifier.fillMaxWidth().height(110.dp)) {
        val n = AudioAnalyzer.NUM_BANDS
        val gap = 6.dp.toPx()
        val bw = (size.width - gap * (n - 1)) / n
        for (i in 0 until n) {
            val v = (bands?.get(i) ?: 0) / 254f
            val h = max(bw * 0.6f, size.height * v)
            drawRoundRect(Color(palette.colorAt(i / (n - 1f) * 0.85f)), Offset(i * (bw + gap), size.height - h), Size(bw, h), CornerRadius(bw / 2))
        }
        if (glow > 0.05f) drawRoundRect(Color.White.copy(alpha = glow * 0.15f), Offset.Zero, size, CornerRadius(14.dp.toPx()))
    }
}

@Composable
fun StatusDot(online: Boolean) {
    val c by animateColorAsState(if (online) C.good else C.dim)
    Box(Modifier.width(10.dp).height(10.dp).clip(RoundedCornerShape(5.dp)).background(c))
}

@Composable
fun SmallText(text: String, color: Color = C.dim, modifier: Modifier = Modifier) =
    Text(text, color = color, fontSize = 13.sp, lineHeight = 18.sp, modifier = modifier)
