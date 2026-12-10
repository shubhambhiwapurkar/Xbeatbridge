package app.beatbridge.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.unit.dp
import javafx.application.Platform
import javafx.embed.swing.JFXPanel
import javafx.scene.Scene
import javafx.scene.web.WebEngine
import javafx.scene.web.WebView
import java.awt.Desktop
import java.net.URI

/**
 * WLED's own web app (and its settings pages) shown inside BeatBridge, through JavaFX's
 * WebView embedded in the Compose window. If JavaFX can't start on this PC, [WledWeb] falls
 * back to a button that opens the page in the browser.
 */
object EmbeddedWeb {
    @Volatile private var ok: Boolean? = null

    /** Starts the JavaFX toolkit once; false if it isn't usable here. */
    fun available(): Boolean {
        ok?.let { return it }
        val r = runCatching {
            JFXPanel()                        // initialises the JavaFX runtime
            Platform.setImplicitExit(false)   // keep it alive when a web view is closed
            true
        }.getOrElse { System.err.println("JavaFX unavailable: $it"); false }
        ok = r
        return r
    }
}

/**
 * `BeatBridge.exe --selftest-web`: proves the packaged app can render a page with the embedded
 * browser (used by CI). Writes "WEBVIEW OK" or the failure to %APPDATA%\BeatBridge\selftest.txt.
 */
fun webSelfTest(): Nothing {
    val out = java.io.File(DesktopConfig.dir, "selftest.txt")
    fun finish(msg: String, code: Int): Nothing { out.writeText(msg); println(msg); kotlin.system.exitProcess(code) }
    try {
        if (!EmbeddedWeb.available()) finish("WEBVIEW FAIL: JavaFX did not start", 2)
        val done = java.util.concurrent.CountDownLatch(1)
        var result = "WEBVIEW FAIL: timeout"
        Platform.runLater {
            val view = WebView()
            view.engine.loadWorker.stateProperty().addListener { _, _, st ->
                if (st == javafx.concurrent.Worker.State.SUCCEEDED) {
                    val v = view.engine.executeScript("document.getElementById('x').textContent + ':' + (typeof Promise)")
                    result = "WEBVIEW OK ($v, ${view.engine.userAgent})"; done.countDown()
                } else if (st == javafx.concurrent.Worker.State.FAILED) { result = "WEBVIEW FAIL: load failed"; done.countDown() }
            }
            view.engine.loadContent("<html><body><p id='x'>rendered</p></body></html>")
        }
        done.await(30, java.util.concurrent.TimeUnit.SECONDS)
        finish(result, if (result.startsWith("WEBVIEW OK")) 0 else 3)
    } catch (t: Throwable) { finish("WEBVIEW FAIL: $t", 4) }
}

/** One embedded browser. Created on the Swing thread; JavaFX work runs on the FX thread. */
class WebHolder {
    val panel = JFXPanel()
    @Volatile private var engine: WebEngine? = null
    @Volatile private var pending: String? = null

    init {
        Platform.runLater {
            val view = WebView()
            view.isContextMenuEnabled = false
            engine = view.engine.apply {
                // Phone-sized pages look odd on a desktop: present as a tablet so WLED uses its wide layout.
                userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/605.1.15 (KHTML, like Gecko) BeatBridge/3"
            }
            panel.scene = Scene(view)
            pending?.let { engine?.load(it) }
        }
    }

    fun load(url: String) {
        pending = url
        Platform.runLater { engine?.load(url) }
    }

    fun back() = Platform.runLater { engine?.history?.let { if (it.currentIndex > 0) it.go(-1) } }
    fun reload() = Platform.runLater { engine?.reload() }
    fun dispose() = Platform.runLater { engine?.load("about:blank") }
}

@Composable
fun WledWeb(url: String, modifier: Modifier = Modifier, holderOut: ((WebHolder) -> Unit)? = null) {
    if (!remember { EmbeddedWeb.available() }) {
        Column(modifier) {
            SmallText("The built-in browser isn't available on this PC, so WLED's page opens in your browser instead.")
            Spacer(Modifier.height(10.dp))
            PillButton("Open $url", primary = true) { runCatching { Desktop.getDesktop().browse(URI(url)) } }
        }
        return
    }
    val holder = remember { WebHolder() }
    LaunchedEffect(url) { holder.load(url); holderOut?.invoke(holder) }
    DisposableEffect(Unit) { onDispose { holder.dispose() } }
    SwingPanel(factory = { holder.panel }, modifier = modifier)
}
