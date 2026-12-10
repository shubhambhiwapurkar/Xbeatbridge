package app.beatbridge.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.flow.merge

/**
 * BeatBridge for Windows: turns whatever the PC is playing into a light show on every WLED
 * on the network. Opens straight into a running show (if a WLED is found), hides in the tray,
 * and serves a phone remote on the LAN.
 *
 * Command line: `--tray` starts hidden in the tray (used by "Start with Windows").
 */
fun main(args: Array<String>) {
    if ("--selftest-web" in args) webSelfTest()
    DesktopConfig.load()
    if (!SingleInstance.acquire()) {
        // Already running (e.g. started with Windows): bring that window forward and quit.
        SingleInstance.showOther()
        return
    }
    RemoteServer.start()
    Network.start()
    DesktopDj.start()
    if (DesktopConfig.autoStartShow) DesktopShow.start()
    Runtime.getRuntime().addShutdownHook(Thread { DesktopDj.stop(); DesktopShow.stop(); Network.stop(); RemoteServer.stop(); DesktopConfig.save() })

    val startHidden = "--tray" in args
    application {
        var visible by remember { mutableStateOf(!startHidden) }
        LaunchedEffect(Unit) { RemoteServer.showRequests.collect { if (it > 0) visible = true } }
        val running by DesktopShow.running.collectAsState()
        val quit = { DesktopShow.stop(); Network.stop(); RemoteServer.stop(); DesktopConfig.save(); exitApplication() }

        if (androidx.compose.ui.window.isTraySupported) Tray(
            icon = painterResource("tray.png"),
            tooltip = "BeatBridge" + if (running) " – show running" else "",
            onAction = { visible = true },
            menu = {
                Item("Open BeatBridge", onClick = { visible = true })
                Item(if (running) "Stop show" else "Start show", onClick = { if (running) DesktopShow.stop() else DesktopShow.start() })
                Item("Next scene", enabled = running, onClick = { DesktopShow.runner?.requestNextScene() })
                Item("Flash", enabled = running, onClick = { DesktopShow.runner?.requestFlash() })
                Separator()
                Item("Quit", onClick = quit)
            },
        )

        Window(
            onCloseRequest = { if (DesktopConfig.minimizeToTray && androidx.compose.ui.window.isTraySupported) visible = false else quit() },
            visible = visible,
            title = "BeatBridge",
            icon = painterResource("icon.png"),
            state = rememberWindowState(size = DpSize(1100.dp, 760.dp)),
        ) {
            window.minimumSize = java.awt.Dimension(860, 600)
            MaterialTheme(colorScheme = beatBridgeColors) { App() }
        }
    }
}

enum class Screen(val label: String, val glyph: String) {
    LIVE("Live", "◉"), EFFECTS("Effects", "✦"), COLOURS("Colours", "◐"), DJ("AI DJ", "♫"),
    DEVICES("Lights", "◈"), REMOTE("Phone remote", "▣"), SETTINGS("Settings", "⚙")
}

/** Bumped whenever settings change outside Compose (web remote, tray, discovery) so screens re-read them. */
@Composable
fun rememberConfigVersion(): Int {
    var v by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { merge(RemoteServer.changes, Network.devicesVersion).collect { v++ } }
    return v
}

@Composable
fun App() {
    // BB_SCREEN picks the first screen (used for screenshots in CI/dev).
    var screen by remember { mutableStateOf(System.getenv("BB_SCREEN")?.let { n -> Screen.entries.firstOrNull { it.name == n } } ?: Screen.LIVE) }
    var local by remember { mutableIntStateOf(0) }
    // The WLED being controlled on the Lights screen (BB_WLED=host opens one directly, for screenshots).
    var wled by remember { mutableStateOf(System.getenv("BB_WLED")?.let { app.beatbridge.Device("WLED", it) }) }
    val version = rememberConfigVersion() + local
    val bump: () -> Unit = { local++ }
    Surface(Modifier.fillMaxSize(), color = C.bg) {
        Row(Modifier.fillMaxSize()) {
            Sidebar(screen) { screen = it; wled = null }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                when (screen) {
                    Screen.LIVE -> LiveScreen(version, bump)
                    Screen.EFFECTS -> EffectsScreen(version, bump)
                    Screen.COLOURS -> ColoursScreen(version, bump)
                    Screen.DJ -> DjScreen(version, bump)
                    Screen.DEVICES -> wled?.let { d -> WledScreen(d.host, d.name) { wled = null } }
                        ?: DevicesScreen(version, bump) { wled = it }
                    Screen.REMOTE -> RemoteScreen()
                    Screen.SETTINGS -> SettingsScreen(version, bump)
                }
            }
        }
    }
}

@Composable
fun Sidebar(selected: Screen, onSelect: (Screen) -> Unit) {
    val running by DesktopShow.running.collectAsState()
    val status by DesktopShow.status.collectAsState()
    Column(Modifier.width(230.dp).fillMaxHeight().background(Color(0xFF0F1218)).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 22.dp, start = 6.dp, top = 6.dp)) {
            Box(Modifier.width(30.dp).height(30.dp).clip(RoundedCornerShape(9.dp)).background(C.accent))
            Spacer(Modifier.width(10.dp))
            Text("BeatBridge", color = C.text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Screen.entries.forEach { s ->
            val sel = s == selected
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .then(if (sel) Modifier.background(C.surface2) else Modifier)
                    .clickable { onSelect(s) }.padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(s.glyph, color = if (sel) C.accentB else C.dim, fontSize = 16.sp, modifier = Modifier.width(26.dp))
                Text(s.label, color = if (sel) C.text else C.dim, fontSize = 15.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
        Spacer(Modifier.weight(1f))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.surface).padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(running)
                Spacer(Modifier.width(8.dp))
                Text(if (running) "Show running" else "Stopped", color = C.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
            SmallText(status, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(10.dp))
            PillButton(if (running) "Stop" else "Start show", primary = !running, modifier = Modifier.fillMaxWidth()) {
                if (running) DesktopShow.stop() else DesktopShow.start()
            }
        }
    }
}
