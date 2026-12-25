package app.beatbridge.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.beatbridge.BeatTracker
import app.beatbridge.Device
import app.beatbridge.Effect
import app.beatbridge.Energy
import app.beatbridge.OutputMode
import app.beatbridge.Palettes
import app.beatbridge.ShowStyle
import app.beatbridge.ZoneLayout
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.awt.image.BufferedImage
import kotlin.math.roundToInt

/** Scrollable page with a centred, max-width column. */
@Composable
fun Page(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 860.dp).fillMaxWidth().padding(28.dp), verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
    }
}

/** Save, tell the screens to re-read and (for show-shaping changes) refresh the remote. */
private fun changed(bump: () -> Unit) { DesktopConfig.save(); RemoteServer.changes.value++; bump() }

// ---------------------------------------------------------------- Live

@Composable
fun LiveScreen(version: Int, bump: () -> Unit) {
    val live by DesktopShow.live.collectAsState()
    val running by DesktopShow.running.collectAsState()
    val cfg = DesktopConfig
    @Suppress("UNUSED_EXPRESSION") version
    Page {
        H1("Live", if (cfg.devices.isEmpty()) "Looking for WLED lights on your network…" else
            "${cfg.devices.count { it.enabled }} of ${cfg.devices.size} lights in the show")

        Card {
            Text(
                if (running) live?.scene?.ifEmpty { "Listening…" } ?: "Listening…" else "Show stopped",
                color = C.text, fontSize = 22.sp, fontWeight = FontWeight.Bold,
            )
            val tempo = if (cfg.gameMode && running) DesktopShow.runner?.gameLabel?.let { if (it.isEmpty()) "Game mode · listening…" else "Game · $it" }.orEmpty()
            else live?.frame?.takeIf { running }?.let { f ->
                val bpm = if (f.tempoConfidence >= BeatTracker.CONFIDENT && f.bpm > 0f) "${f.bpm.roundToInt()} BPM" else ""
                val section = if (cfg.autoShow && cfg.outputMode == OutputMode.DDP) DesktopShow.runner?.director?.section?.label.orEmpty() else ""
                listOf(bpm, section).filter { it.isNotEmpty() }.joinToString(" · ")
            }.orEmpty()
            if (tempo.isNotEmpty()) SmallText(tempo, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(14.dp))
            LedStrip(live?.rgb)
            Spacer(Modifier.height(16.dp))
            Spectrum(live?.frame?.bands, live?.frame?.beat == true, cfg.palette)
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PillButton(if (running) "Stop show" else "Start show", primary = !running) {
                    if (running) DesktopShow.stop() else DesktopShow.start()
                }
                PillButton("Next scene") { DesktopShow.runner?.requestNextScene() }
                PillButton("Flash") { DesktopShow.runner?.requestFlash() }
                PillButton("Shuffle") { DesktopShow.runner?.shuffle(); cfg.autoShow = false; changed(bump) }
            }
        }

        Card(title = "Show", subtitle = "Auto Show directs the lights like a concert: it changes scenes on phrases and hits the drops.") {
            Segmented(listOf("Auto Show", "Manual"), if (cfg.autoShow) 0 else 1) { cfg.autoShow = it == 0; changed(bump) }
            if (cfg.autoShow) {
                Spacer(Modifier.height(12.dp))
                Chips(ShowStyle.entries.map { it.label }, cfg.showStyle.ordinal) { cfg.showStyle = ShowStyle.entries[it]; changed(bump) }
                SmallText(cfg.showStyle.blurb, modifier = Modifier.padding(top = 8.dp))
                ToggleRow("Strobes and flashes", "Turn off if strobing bothers anyone in the room", cfg.allowStrobe) { cfg.allowStrobe = it; changed(bump) }
                ToggleRow("Live engine", "On: new looks built live from the music, never the same twice. Off: Classic, picks from the effect list", cfg.liveEngine) {
                    cfg.liveEngine = it; changed(bump)
                }
                if (!cfg.liveEngine) ToggleRow("Split long strips into zones", "Runs two effects at once on different parts of the strip, and joins them back up on the drop", cfg.autoZones) {
                    cfg.autoZones = it; changed(bump)
                }
            }
        }

        Card(
            title = "Game mode (experimental)",
            subtitle = "The lights react to the game: gunshots flash, explosions burst, engines drive a speed bar, sirens bring police lights, and in-game music gets the music show.",
        ) {
            ToggleRow("Game mode", "BeatBridge works out what's happening from the game's sound, on the fly", cfg.gameMode) {
                cfg.gameMode = it; changed(bump)
            }
            if (cfg.gameMode) {
                SmallText(
                    "PC games: nothing to set up, BeatBridge hears what the PC plays. Console (PS5, Xbox, Switch): " +
                        "pick a microphone under Settings → Listen to and put it near the TV or speakers.",
                    modifier = Modifier.padding(top = 6.dp),
                )
                if (cfg.outputMode != OutputMode.DDP) SmallText(
                    "Game mode needs \"BeatBridge effects (DDP)\" below: WLED's own effects can't show gunshots or a speed bar.",
                    color = C.peak, modifier = Modifier.padding(top = 6.dp),
                )
            }
        }

        Card(title = "Lights by") {
            Segmented(listOf("BeatBridge effects (DDP)", "WLED's own sound effects"), if (cfg.outputMode == OutputMode.DDP) 0 else 1) {
                cfg.outputMode = if (it == 0) OutputMode.DDP else OutputMode.SOUND_SYNC; changed(bump)
            }
            SmallText(
                if (cfg.outputMode == OutputMode.DDP) "BeatBridge draws every pixel. Works on any WLED, all effects in this app."
                else "Sends the music to WLED's Audio Reactive effects (needs the Audio Reactive usermod).",
                modifier = Modifier.padding(top = 8.dp),
            )
            Spacer(Modifier.height(6.dp))
            SliderRow("Brightness", cfg.brightness, format = { "${(it * 100).toInt()}%" }) { cfg.brightness = it; RemoteServer.changes.value++ }
            SliderRow("Sensitivity", cfg.sensitivity, format = { "${(it * 100).toInt()}%" }) { cfg.sensitivity = it }
            SliderRow("Delay", cfg.delayMs.toFloat(), 0f..600f, format = { "${it.toInt()} ms" }) { cfg.delayMs = it.toInt() }
            SmallText("Delay holds the lights back to match speakers that lag (Bluetooth speakers ≈ 150–250 ms).")
            val cal by DesktopCalibrator.state.collectAsState()
            LaunchedEffect(cal.version) { if (cal.version > 0 && !cal.busy) bump() }
            Spacer(Modifier.height(8.dp))
            if (cal.busy) {
                SmallText(cal.text ?: "Working…", color = C.accentB)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton("Auto-calibrate with the microphone", primary = true) { DesktopCalibrator.autoCalibrate() }
                    PillButton("Tune sensitivity to what's playing") { DesktopCalibrator.tune() }
                }
                cal.text?.let { SmallText(it, modifier = Modifier.padding(top = 6.dp)) }
            }
        }
    }
}

// ---------------------------------------------------------------- Effects

@Composable
fun EffectsScreen(version: Int, bump: () -> Unit) {
    val cfg = DesktopConfig
    @Suppress("UNUSED_EXPRESSION") version
    Page {
        H1("Effects", if (cfg.autoShow) "Auto Show is choosing effects. Picking one switches to Manual." else "Pick what the lights do")
        Card(title = "Modifiers") {
            ToggleRow("Mirror", "Effects grow out from the middle", cfg.mirror) { cfg.mirror = it; changed(bump) }
            ToggleRow("Flip", "Run the strip the other way", cfg.flip) { cfg.flip = it; changed(bump) }
            SliderRow("Speed", cfg.speed, format = { String.format(java.util.Locale.US, "%.2f×", 0.25f + it * it * 2.25f) }) { cfg.speed = it }
        }
        ZonesCard(version, bump)
        for (energy in Energy.entries) {
            GroupLabel(when (energy) { Energy.CALM -> "CHILL"; Energy.GROOVE -> "GROOVE"; Energy.PEAK -> "HIGH ENERGY" },
                when (energy) { Energy.CALM -> C.calm; Energy.GROOVE -> C.groove; Energy.PEAK -> C.peak })
            Grid(Effect.entries.filter { it.energy == energy }, columns = 3) { fx ->
                Tile(fx.label, fx.blurb, selected = !cfg.autoShow && cfg.effect == fx) {
                    cfg.effect = fx; cfg.autoShow = false; changed(bump)
                }
            }
        }
    }
}

/** Manual zones: split long strips into parts that run two effects at once. */
@Composable
private fun ZonesCard(version: Int, bump: () -> Unit) {
    val cfg = DesktopConfig
    @Suppress("UNUSED_EXPRESSION") version   // recompose when settings change (also from the phone remote)
    Card(title = "Zones", subtitle = "Got a long strip? Split it into zones that run two effects at once.") {
        Chips(ZoneLayout.entries.map { it.label }, cfg.zoneLayout.ordinal) {
            cfg.zoneLayout = ZoneLayout.entries[it]; cfg.autoShow = false; changed(bump)
        }
        val z = cfg.zoneLayout
        val shortest = cfg.devices.filter { it.enabled }.minOfOrNull { it.leds }
        val note = if (shortest != null && shortest < z.minLeds) " Lights with fewer than ${z.minLeds} LEDs use a simpler split." else ""
        SmallText(z.blurb + "." + note, color = C.accentB, modifier = Modifier.padding(top = 8.dp))
        if (z.split) {
            Spacer(Modifier.height(10.dp))
            GroupLabel("SECOND EFFECT", C.dim)
            val choices = Effect.entries.filter { it != cfg.effect }
            val sel = cfg.effect2?.let { e -> choices.indexOf(e).takeIf { it >= 0 }?.plus(1) } ?: 0
            Chips(listOf("Auto match") + choices.map { it.label }, sel) {
                cfg.effect2 = if (it == 0) null else choices[it - 1]; cfg.autoShow = false; changed(bump)
            }
        }
    }
}

// ---------------------------------------------------------------- Colours

@Composable
fun ColoursScreen(version: Int, bump: () -> Unit) {
    val cfg = DesktopConfig
    @Suppress("UNUSED_EXPRESSION") version
    Page {
        H1("Colours", "Palettes and how colours blend")
        Card(title = "Blend") {
            SliderRow("Soft blend", cfg.blur, format = { "${(it * 100).toInt()}%" }) { cfg.blur = it }
            SliderRow("Trails", cfg.trails, format = { "${(it * 100).toInt()}%" }) { cfg.trails = it }
            SliderRow("Colour shift", cfg.paletteShift, format = { "${(it * 100).toInt()}%" }) { cfg.paletteShift = it }
            ToggleRow("Rich colours", "Deeper, more saturated colours (gamma-correct)", cfg.richColors) { cfg.richColors = it; changed(bump) }
        }
        Grid(Palettes.all, columns = 3) { p ->
            val sel = cfg.palette.name == p.name && !cfg.autoShow
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(C.surface)
                    .then(if (sel) Modifier.border(2.dp, C.accentB, RoundedCornerShape(16.dp)) else Modifier)
                    .clickable { cfg.palette = p; cfg.autoShow = false; changed(bump) }.padding(14.dp),
            ) {
                PaletteBar(p, Modifier.fillMaxWidth().height(26.dp))
                Spacer(Modifier.height(8.dp))
                Text(p.name, color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

// ---------------------------------------------------------------- Devices

@Composable
fun DevicesScreen(version: Int, bump: () -> Unit, onControl: (Device) -> Unit = {}) {
    val cfg = DesktopConfig
    val scanning by Network.scanning.collectAsState()
    @Suppress("UNUSED_EXPRESSION") version
    var manual by remember { mutableStateOf("") }
    var manualMsg by remember { mutableStateOf<String?>(null) }
    Page {
        H1("Lights", "WLED lights are found automatically. Every enabled light joins the show.")
        if (cfg.devices.isEmpty()) {
            Card {
                Text(if (scanning) "Searching your network…" else "No WLED found yet", color = C.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                SmallText("Make sure the WLED is powered and on the same Wi-Fi as this PC. You can also type its IP address below.",
                    modifier = Modifier.padding(top = 6.dp))
            }
        }
        for (d in cfg.devices) DeviceCard(d, bump, onControl)
        Card(title = "Add a light by IP address") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(
                    manual, { manual = it.trim() }, singleLine = true,
                    textStyle = TextStyle(color = C.text, fontSize = 15.sp), cursorBrush = SolidColor(C.accentB),
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(C.surface2).padding(12.dp),
                    decorationBox = { inner -> if (manual.isEmpty()) Text("e.g. 192.168.1.50", color = C.dim, fontSize = 15.sp); inner() },
                )
                Spacer(Modifier.width(10.dp))
                PillButton("Add", primary = true) {
                    if (manual.isNotEmpty()) {
                        manualMsg = "Connecting…"
                        Network.addManual(manual) { err -> manualMsg = err ?: "Added"; if (err == null) manual = ""; bump() }
                    }
                }
                Spacer(Modifier.width(10.dp))
                PillButton(if (scanning) "Scanning…" else "Scan again") { Network.rescan() }
            }
            manualMsg?.let { SmallText(it, modifier = Modifier.padding(top = 8.dp)) }
        }
    }
}

@Composable
private fun DeviceCard(d: Device, bump: () -> Unit, onControl: (Device) -> Unit) {
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(d.online)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(d.name, color = C.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                SmallText("${d.host} · ${d.leds} LEDs · " + (if (d.online) "online" else "not answering") +
                    if (d.hasAudioReactive) " · Audio Reactive" else "")
            }
            PillButton("Control", primary = true) { onControl(d) }
            Spacer(Modifier.width(8.dp))
            PillButton("Remove") { DesktopConfig.devices.remove(d); changed(bump); Network.devicesVersion.value++ }
            Spacer(Modifier.width(8.dp))
            androidx.compose.material3.Switch(d.enabled, { d.enabled = it; changed(bump); Network.devicesVersion.value++ },
                colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = C.accentB, uncheckedTrackColor = C.stroke))
        }
    }
}

// ---------------------------------------------------------------- Remote

@Composable
fun RemoteScreen() {
    val url = remember { RemoteServer.url() }
    Page {
        H1("Phone remote", "Control the show from any phone on your Wi-Fi. Nothing to install.")
        Card {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (url != null) {
                    val img = remember(url) { qr(url, 220) }
                    Box(Modifier.clip(RoundedCornerShape(16.dp)).background(Color.White).padding(10.dp)) {
                        Image(img, "QR code", Modifier.size(220.dp))
                    }
                    Spacer(Modifier.width(24.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text("1. Open the camera on your phone", color = C.text, fontSize = 15.sp)
                    Text("2. Point it at the code", color = C.text, fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))
                    Text("3. Tap the link. Add it to your home screen for one-tap access.", color = C.text, fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))
                    Spacer(Modifier.height(14.dp))
                    Text(url ?: "No network connection found", color = C.accentB, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    SmallText("The BeatBridge Android app also finds this PC by itself.", modifier = Modifier.padding(top = 6.dp))
                    if (url != null) {
                        Spacer(Modifier.height(12.dp))
                        PillButton("Open on this PC") { runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI(url)) } }
                    }
                }
            }
        }
        Card(title = "If the phone can't connect") {
            SmallText("• The phone must be on the same Wi-Fi as this PC (not mobile data, not a guest network).\n" +
                "• When Windows asks whether to allow BeatBridge on private networks, choose Allow.\n" +
                "• Network set to Public in Windows? Settings → Network → your Wi-Fi → Private network.")
        }
    }
}

private fun qr(text: String, px: Int): androidx.compose.ui.graphics.ImageBitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, px, px, mapOf(EncodeHintType.MARGIN to 0))
    val img = BufferedImage(m.width, m.height, BufferedImage.TYPE_INT_RGB)
    for (y in 0 until m.height) for (x in 0 until m.width) img.setRGB(x, y, if (m[x, y]) 0x000000 else 0xFFFFFF)
    return img.toComposeImageBitmap()
}

// ---------------------------------------------------------------- Settings

@Composable
fun SettingsScreen(version: Int, bump: () -> Unit) {
    val cfg = DesktopConfig
    @Suppress("UNUSED_EXPRESSION") version
    val inputs = remember { AudioCapture.inputs() }
    Page {
        H1("Settings")
        Card(title = "Listen to", subtitle = "Normally leave this on what the PC is playing: Spotify, YouTube, games, anything.") {
            Chips(inputs.map { it.second }, inputs.indexOfFirst { it.first == cfg.audioInput }.takeIf { it >= 0 } ?: 0) {
                cfg.audioInput = inputs[it].first; changed(bump)
                if (DesktopShow.running.value) DesktopShow.restart()
            }
        }
        Card(title = "Startup") {
            ToggleRow("Start with Windows", "Opens quietly in the tray when you sign in", cfg.startWithWindows) {
                val ok = Autostart.apply(it)
                cfg.startWithWindows = it && ok; changed(bump)
            }
            ToggleRow("Start the show when BeatBridge opens", null, cfg.autoStartShow) { cfg.autoStartShow = it; changed(bump) }
            ToggleRow("Closing the window keeps it running in the tray", null, cfg.minimizeToTray) { cfg.minimizeToTray = it; changed(bump) }
        }
        Card(title = "Sound Sync", subtitle = "Only used when lights are driven by WLED's own sound effects.") {
            ToggleRow("Multicast", "Send to every WLED at once (off = send to each light directly)", cfg.multicast) { cfg.multicast = it; changed(bump) }
        }
        Card(title = "About") {
            SmallText("BeatBridge 3.0 · settings are saved in ${cfg.dir.absolutePath}\nPhone remote port: ${RemoteServer.port}")
        }
    }
}

// ---------------------------------------------------------------- helpers

@Composable
fun <T> Grid(items: List<T>, columns: Int, cell: @Composable (T) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (row in items.chunked(columns)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (it in row) Box(Modifier.weight(1f)) { cell(it) }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
fun Tile(title: String, sub: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().heightIn(min = 92.dp).clip(RoundedCornerShape(16.dp)).background(C.surface)
            .then(if (selected) Modifier.border(2.dp, C.accentB, RoundedCornerShape(16.dp)) else Modifier)
            .clickable(onClick = onClick).padding(14.dp),
    ) {
        Text(title, color = C.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        SmallText(sub, modifier = Modifier.padding(top = 4.dp))
    }
}

// ---------------------------------------------------------------- AI DJ

@Composable
fun DjScreen(version: Int, bump: () -> Unit) {
    val cfg = DesktopConfig
    val track by DesktopDj.track.collectAsState()
    val decision by DesktopDj.decision.collectAsState()
    val reply by DesktopDj.reply.collectAsState()
    val available by DesktopDj.available.collectAsState()
    val liveLine by DesktopDj.liveLine.collectAsState()
    @Suppress("UNUSED_EXPRESSION") version
    var cmd by remember { mutableStateOf("") }
    Page {
        H1("AI DJ", "Experimental: matches the lights to every song and takes your requests")
        Card {
            ToggleRow("AI DJ", "Picks the show style and colours for each new song (Auto Show keeps directing the beats)", cfg.aiDj) {
                DesktopDj.setEnabled(it); bump()
            }
            ToggleRow("Follow every song", "Re-pick the look whenever the song changes", cfg.djFollowsSongs) { cfg.djFollowsSongs = it; changed(bump) }
        }
        Card(title = "Now playing") {
            when {
                track != null -> {
                    Text(track!!.title, color = C.text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    SmallText(listOf(track!!.artist, track!!.app).filter { it.isNotBlank() }.joinToString(" · "))
                }
                available == false -> SmallText("Windows isn't sharing what's playing on this PC. Commands below still work.")
                else -> SmallText("Nothing yet. Play a song in Spotify, a browser or any media app.")
            }
            decision?.let { d ->
                Spacer(Modifier.height(12.dp))
                Text("${d.style.label} · ${d.palettes.joinToString(" / ")}", color = C.accentB, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                SmallText(d.reason)
                if (liveLine.isNotEmpty()) Text(liveLine, color = C.text, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    d.palettes.take(4).forEach { PaletteBar(Palettes.byName(it), Modifier.width(90.dp).height(10.dp)) }
                }
            }
            if (track != null) {
                Spacer(Modifier.height(12.dp))
                PillButton("Re-pick for this song") { DesktopDj.retune() }
            }
        }
        Card(title = "Tell the DJ", subtitle = "\"more energy\", \"calm it down\", \"make it purple\", \"no strobes\", \"meteors\", \"skip\", \"play Daft Punk\"") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val send = { if (cmd.isNotBlank()) { DesktopDj.command(cmd); cmd = ""; bump() } }
                BasicTextField(
                    cmd, { cmd = it.replace("\n", "") }, singleLine = true,
                    textStyle = TextStyle(color = C.text, fontSize = 15.sp), cursorBrush = SolidColor(C.accentB),
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(C.surface2).padding(12.dp)
                        .onPreviewKeyEvent { e -> if (e.key == androidx.compose.ui.input.key.Key.Enter && e.type == androidx.compose.ui.input.key.KeyEventType.KeyUp) { send(); true } else false },
                    decorationBox = { inner -> if (cmd.isEmpty()) Text("Type a request…", color = C.dim, fontSize = 15.sp); inner() },
                )
                Spacer(Modifier.width(10.dp))
                PillButton("Send", primary = true) { send() }
            }
            if (reply.isNotBlank()) Text(reply, color = C.accentB, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp))
            SmallText("The phone remote has the same box. On Android, the DJ also uses the phone's built-in AI (Gemini Nano) and voice.",
                modifier = Modifier.padding(top = 10.dp))
        }
    }
}
