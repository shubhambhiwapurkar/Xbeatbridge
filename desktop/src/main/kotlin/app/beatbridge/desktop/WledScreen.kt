package app.beatbridge.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.beatbridge.WledControl
import app.beatbridge.WledPreset
import app.beatbridge.WledSnapshot
import app.beatbridge.WledState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executors

/** Talks to one WLED for the control screen: polls its state and runs changes in order. */
class WledRemote(val host: String) {
    val snap = MutableStateFlow<WledSnapshot?>(null)
    val presets = MutableStateFlow<List<WledPreset>>(emptyList())
    val error = MutableStateFlow<String?>(null)
    private val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "bb-wled-$host").apply { isDaemon = true } }

    fun refresh(lists: Boolean = false) = ex.execute {
        runCatching { WledControl.snapshot(host) }
            .onSuccess { s -> snap.value = s; error.value = null }
            .onFailure { error.value = "Can't reach the WLED at $host. Is it powered and on this Wi-Fi?" }
        if (lists) runCatching { WledControl.presets(host) }.onSuccess { presets.value = it }
    }

    /** Runs a change; WLED answers with its new state, which updates the screen at once. */
    fun act(block: (String) -> WledState) = ex.execute {
        runCatching { block(host) }
            .onSuccess { st -> snap.value = snap.value?.let { WledSnapshot(st, it.info, it.effects, it.palettes) } }
            .onFailure { error.value = "WLED didn't accept that: ${it.message}" }
    }

    fun close() = ex.shutdownNow()
}

private enum class WledTab(val label: String) { CONTROLS("Controls"), SEGMENTS("Segments"), PRESETS("Presets"), APP("WLED app"), SETTINGS("Settings"), INFO("Info") }

/** The full WLED controller for one light, inside BeatBridge. */
@Composable
fun WledScreen(host: String, name: String, onBack: () -> Unit) {
    val remote = remember(host) { WledRemote(host) }
    DisposableEffect(host) { onDispose { remote.close() } }
    LaunchedEffect(host) {
        remote.refresh(lists = true)
        while (true) { delay(3000); remote.refresh() }
    }
    val snap by remote.snap.collectAsState()
    val error by remote.error.collectAsState()
    val running by DesktopShow.running.collectAsState()
    var tab by remember { mutableStateOf(System.getenv("BB_WLED_TAB")?.let { n -> WledTab.entries.firstOrNull { it.name == n } } ?: WledTab.CONTROLS) }
    var webUrl by remember(host) { mutableStateOf("http://$host/") }

    Column(Modifier.fillMaxSize().padding(start = 28.dp, end = 28.dp, top = 22.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PillButton("‹ Lights") { onBack() }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(snap?.info?.name ?: name, color = C.text, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                SmallText(snap?.let { "WLED ${it.info.version} · ${it.info.leds} LEDs · $host" } ?: host)
            }
            snap?.state?.let { st ->
                Text(if (st.on) "On" else "Off", color = C.dim, fontSize = 14.sp)
                Spacer(Modifier.width(8.dp))
                androidx.compose.material3.Switch(st.on, { on -> remote.act { WledControl.power(it, on) } },
                    colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = C.accentB, uncheckedTrackColor = C.stroke))
            }
        }
        Spacer(Modifier.height(12.dp))
        // BeatBridge's DDP stream puts WLED in "live" mode: its own effects are hidden until the stream stops.
        if (snap?.info?.live == true || (running && DesktopConfig.outputMode == app.beatbridge.OutputMode.DDP)) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0x33FF8A3D)).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallText(
                    "BeatBridge's music show is driving these lights, so WLED's own effects and colours won't show until it pauses.",
                    color = C.text, modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                if (running) PillButton("Pause the show", primary = true) { DesktopShow.stop() }
            }
            Spacer(Modifier.height(12.dp))
        }
        error?.let { SmallText(it, color = C.peak, modifier = Modifier.padding(bottom = 8.dp)) }
        Segmented(WledTab.entries.map { it.label }, tab.ordinal) { tab = WledTab.entries[it]; if (tab == WledTab.APP) webUrl = "http://$host/" }
        Spacer(Modifier.height(14.dp))

        val s = snap
        when {
            tab == WledTab.APP -> WebPane(webUrl, Modifier.weight(1f))
            tab == WledTab.SETTINGS -> SettingsPane(host, remote) { url -> webUrl = url; tab = WledTab.APP }
            s == null -> SmallText(if (error == null) "Connecting…" else "")
            else -> Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                when (tab) {
                    WledTab.CONTROLS -> ControlsPane(s, remote)
                    WledTab.SEGMENTS -> SegmentsPane(s, remote)
                    WledTab.PRESETS -> PresetsPane(s, remote)
                    WledTab.INFO -> InfoPane(s, host) { url -> webUrl = url; tab = WledTab.APP }
                    else -> {}
                }
            }
        }
    }
}

@Composable
private fun WebPane(url: String, modifier: Modifier) {
    var holder by remember { mutableStateOf<WebHolder?>(null) }
    Column(modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PillButton("‹ Back") { holder?.back() }
            PillButton("Reload") { holder?.reload() }
            PillButton("Open in browser") { runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI(url)) } }
            SmallText("WLED's own app: everything the WLED app can do", modifier = Modifier.padding(start = 6.dp))
        }
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)).background(Color(0xFF111111))) {
            WledWeb(url, Modifier.fillMaxSize()) { holder = it }
        }
    }
}

// ---------------------------------------------------------------- Controls

private val swatches = listOf(
    0xFF0000, 0xFF4000, 0xFF8000, 0xFFC000, 0xFFFF00, 0x80FF00, 0x00FF00, 0x00FF80, 0x00FFFF, 0x0080FF,
    0x0000FF, 0x8000FF, 0xFF00FF, 0xFF0080, 0xFFB070, 0xFFFFFF,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ControlsPane(s: WledSnapshot, remote: WledRemote) {
    val st = s.state
    val seg = st.mainSegment
    // Which segments a change applies to: all of them (default) or one.
    var target by remember { mutableIntStateOf(-1) }
    val ids = if (target >= 0) listOf(target) else st.segments.map { it.id }
    fun segPatch(patch: Map<String, Any?>) = remote.act { h -> WledControl.set(h, mapOf("on" to true, "seg" to ids.map { patch + ("id" to it) })) }

    Card(title = "Brightness") {
        WSlider(st.bri / 255f, { "${(it * 100).toInt()}%" }) { v -> remote.act { WledControl.brightness(it, (v * 255).toInt()) } }
    }
    if (st.segments.size > 1) Card(title = "Apply to") {
        Chips(listOf("All segments") + st.segments.map { it.label }, target + 1) { target = it - 1 }
    }
    Card(title = "Colour", subtitle = "Primary colour of the effect. Some effects also use colours 2 and 3.") {
        var slot by remember { mutableIntStateOf(0) }
        Segmented(listOf("Colour 1", "Colour 2", "Colour 3"), slot) { slot = it }
        Spacer(Modifier.height(12.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (c in swatches) {
                val cur = seg?.colors?.getOrNull(slot) == c
                Box(
                    Modifier.size(34.dp).clip(CircleShape).background(Color(0xFF000000 or c.toLong()))
                        .then(if (cur) Modifier.border(3.dp, Color.White, CircleShape) else Modifier.border(1.dp, C.stroke, CircleShape))
                        .clickable { setColour(remote, ids, slot, c) },
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        var hue by remember { mutableFloatStateOf(0f) }
        Text("Any colour", color = C.text, fontSize = 15.sp)
        Box(Modifier.fillMaxWidth().height(14.dp).padding(horizontal = 10.dp).clip(RoundedCornerShape(7.dp))
            .background(Brush.horizontalGradient((0..6).map { Color.hsv(it * 60f % 360f, 1f, 1f) })))
        Slider(hue, { hue = it }, valueRange = 0f..359f,
            onValueChangeFinished = { setColour(remote, ids, slot, java.awt.Color.HSBtoRGB(hue / 360f, 1f, 1f) and 0xFFFFFF) },
            colors = SliderDefaults.colors(thumbColor = Color.hsv(hue, 1f, 1f), activeTrackColor = Color.Transparent, inactiveTrackColor = Color.Transparent))
        var hex by remember { mutableStateOf("") }
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(hex, { hex = it.take(7) }, singleLine = true, textStyle = TextStyle(color = C.text, fontSize = 15.sp), cursorBrush = SolidColor(C.accentB),
                modifier = Modifier.width(140.dp).clip(RoundedCornerShape(12.dp)).background(C.surface2).padding(10.dp),
                decorationBox = { inner -> if (hex.isEmpty()) Text("#FF8800", color = C.dim, fontSize = 15.sp); inner() })
            Spacer(Modifier.width(8.dp))
            PillButton("Set hex") { hex.removePrefix("#").toIntOrNull(16)?.let { setColour(remote, ids, slot, it and 0xFFFFFF) } }
        }
    }
    Card(title = "Effect", subtitle = "WLED's built-in effects (♪ = sound reactive)") {
        if (seg != null) {
            WSlider(seg.speed / 255f, { "Speed ${(it * 100).toInt()}%" }) { v -> segPatch(mapOf("sx" to (v * 255).toInt())) }
            WSlider(seg.intensity / 255f, { "Intensity ${(it * 100).toInt()}%" }) { v -> segPatch(mapOf("ix" to (v * 255).toInt())) }
        }
        SearchChips(s.effects, seg?.fx ?: -1, "Search ${s.effects.size} effects") { i -> segPatch(mapOf("fx" to i)) }
    }
    Card(title = "Palette") {
        SearchChips(s.palettes, seg?.pal ?: -1, "Search ${s.palettes.size} palettes") { i -> segPatch(mapOf("pal" to i)) }
    }
    Card(title = "Extras") {
        ToggleRow("Nightlight", "Fades the lights out slowly (${st.nightlightMinutes} min)", st.nightlight) { on -> remote.act { WledControl.nightlight(it, on, st.nightlightMinutes) } }
        if (seg != null) {
            ToggleRow("Reverse", "Run effects the other way", seg.reverse) { v -> segPatch(mapOf("rev" to v)) }
            ToggleRow("Mirror", "Mirror effects from the middle", seg.mirror) { v -> segPatch(mapOf("mi" to v)) }
        }
        WSlider(st.transition / 100f, { String.format(java.util.Locale.US, "Fade between changes: %.1f s", it * 10) }) { v ->
            remote.act { WledControl.set(it, mapOf("transition" to (v * 100).toInt())) }
        }
    }
}

private fun setColour(remote: WledRemote, ids: List<Int>, slot: Int, rgb: Int) = remote.act { h ->
    val cols = MutableList<Any?>(slot + 1) { emptyList<Int>() }
    cols[slot] = listOf((rgb shr 16) and 255, (rgb shr 8) and 255, rgb and 255)
    WledControl.set(h, mapOf("on" to true, "seg" to ids.map { mapOf("id" to it, "col" to cols) }))
}

/** A slider that sends its value to WLED when released. */
@Composable
private fun WSlider(value: Float, label: (Float) -> String, onSet: (Float) -> Unit) {
    var v by remember(value) { mutableFloatStateOf(value.coerceIn(0f, 1f)) }
    Column {
        Text(label(v), color = C.text, fontSize = 14.sp)
        Slider(v, { v = it }, onValueChangeFinished = { onSet(v) },
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = C.accentB, inactiveTrackColor = C.stroke))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchChips(names: List<String>, selected: Int, hint: String, onPick: (Int) -> Unit) {
    var q by remember { mutableStateOf("") }
    BasicTextField(q, { q = it }, singleLine = true, textStyle = TextStyle(color = C.text, fontSize = 15.sp), cursorBrush = SolidColor(C.accentB),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.surface2).padding(10.dp),
        decorationBox = { inner -> if (q.isEmpty()) Text(hint, color = C.dim, fontSize = 15.sp); inner() })
    Spacer(Modifier.height(10.dp))
    // WLED marks reserved slots "RSVD"/"-"; the ♪/♫ markers live in fxdata, so show names as they are.
    val shown = names.withIndex().filter { (_, n) -> n.isNotBlank() && n != "RSVD" && n != "-" && (q.isBlank() || n.contains(q, true)) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((i, n) in shown.take(if (q.isBlank()) 400 else 120)) {
            val sel = i == selected
            Box(
                Modifier.clip(RoundedCornerShape(14.dp))
                    .then(if (sel) Modifier.background(C.accent) else Modifier.background(C.surface2))
                    .clickable { onPick(i) }.padding(horizontal = 11.dp, vertical = 7.dp),
            ) { Text(n, color = if (sel) Color.White else C.text, fontSize = 13.sp) }
        }
    }
}

// ---------------------------------------------------------------- Segments, presets, settings, info

@Composable
private fun SegmentsPane(s: WledSnapshot, remote: WledRemote) {
    if (s.state.segments.isEmpty()) SmallText("No segments reported.")
    for (seg in s.state.segments) {
        Card(title = seg.label, subtitle = "LEDs ${seg.start}–${seg.stop - 1} (${seg.length}) · ${s.effects.getOrNull(seg.fx) ?: "effect ${seg.fx}"} · ${s.palettes.getOrNull(seg.pal) ?: ""}") {
            ToggleRow("On", null, seg.on) { v -> remote.act { WledControl.segment(it, seg.id, mapOf("on" to v)) } }
            WSlider(seg.bri / 255f, { "Brightness ${(it * 100).toInt()}%" }) { v -> remote.act { WledControl.segment(it, seg.id, mapOf("bri" to (v * 255).toInt())) } }
            ToggleRow("Reverse", null, seg.reverse) { v -> remote.act { WledControl.segment(it, seg.id, mapOf("rev" to v)) } }
            ToggleRow("Mirror", null, seg.mirror) { v -> remote.act { WledControl.segment(it, seg.id, mapOf("mi" to v)) } }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                for (c in seg.colors.take(3)) Box(Modifier.size(22.dp).clip(CircleShape).background(Color(0xFF000000 or c.toLong())).border(1.dp, C.stroke, CircleShape))
            }
        }
    }
    SmallText("Add, split or resize segments in the WLED app tab (Segments).")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PresetsPane(s: WledSnapshot, remote: WledRemote) {
    val presets by remote.presets.collectAsState()
    Card(title = "Presets", subtitle = "Saved looks on this WLED. Create and edit them in the WLED app tab.") {
        if (presets.isEmpty()) SmallText("No presets saved on this WLED yet.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (p in presets) {
                val sel = p.id == s.state.preset
                Box(
                    Modifier.widthIn(min = 120.dp).clip(RoundedCornerShape(14.dp))
                        .then(if (sel) Modifier.background(C.accent) else Modifier.background(C.surface2))
                        .clickable { remote.act { WledControl.preset(it, p.id) } }.padding(horizontal = 16.dp, vertical = 12.dp),
                ) { Text((if (p.quickLabel.isNotBlank()) p.quickLabel + "  " else "") + p.name, color = if (sel) Color.White else C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
        Spacer(Modifier.height(10.dp))
        PillButton("Refresh") { remote.refresh(lists = true) }
    }
}

@Composable
private fun SettingsPane(host: String, remote: WledRemote, open: (String) -> Unit) {
    var confirmReboot by remember { mutableStateOf(false) }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Card(title = "WLED settings", subtitle = "WLED's own setting pages, opened here inside BeatBridge") {
            for ((label, path) in WledControl.settingsPages) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { open("http://$host$path") }.padding(vertical = 12.dp, horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, color = C.text, fontSize = 15.sp, modifier = Modifier.weight(1f))
                    Text("›", color = C.dim, fontSize = 18.sp)
                }
            }
        }
        Card(title = "Device") {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PillButton("Firmware update") { open("http://$host/update") }
                PillButton("Edit files") { open("http://$host/edit") }
                PillButton(if (confirmReboot) "Tap again to reboot" else "Reboot WLED") {
                    if (confirmReboot) { Thread { WledControl.reboot(host) }.start(); confirmReboot = false } else confirmReboot = true
                }
            }
        }
    }
}

@Composable
private fun InfoPane(s: WledSnapshot, host: String, open: (String) -> Unit) {
    val i = s.info
    Card(title = "About this WLED") {
        val up = i.uptimeSeconds
        listOf(
            "Name" to i.name, "Version" to i.version, "LEDs" to "${i.leds}", "Chip" to i.arch.ifBlank { "?" },
            "Wi-Fi signal" to "${i.wifiSignal}%", "IP address" to i.ip.ifBlank { host }, "MAC" to i.mac,
            "Uptime" to "${up / 86400}d ${up / 3600 % 24}h ${up / 60 % 60}m",
            "Showing" to if (i.live) "Realtime data (${i.liveSource.ifBlank { "stream" }})" else "Its own effects",
            "Effects / palettes" to "${s.effects.size} / ${s.palettes.size}",
        ).forEach { (k, v) ->
            Row(Modifier.padding(vertical = 5.dp)) {
                Text(k, color = C.dim, fontSize = 14.sp, modifier = Modifier.width(170.dp))
                Text(v, color = C.text, fontSize = 14.sp)
            }
        }
        Spacer(Modifier.height(10.dp))
        PillButton("Check for firmware updates") { open("http://$host/update") }
    }
}
