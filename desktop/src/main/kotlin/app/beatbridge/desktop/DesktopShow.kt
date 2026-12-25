package app.beatbridge.desktop

import app.beatbridge.AudioAnalyzer
import app.beatbridge.AudioFrame
import app.beatbridge.ShowRunner
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.DatagramSocket
import java.util.ArrayDeque
import java.util.concurrent.locks.LockSupport

/** What the UI and the remote show live. */
class LiveState(val frame: AudioFrame, val rgb: ByteArray?, val scene: String)

/**
 * Runs the show on the desktop: audio capture → analysis → latency delay → [ShowRunner].
 * Same pipeline as the phone's AudioService, minus Android.
 */
object DesktopShow {
    val live = MutableStateFlow<LiveState?>(null)
    val status = MutableStateFlow("Ready")
    val running = MutableStateFlow(false)
    @Volatile var runner: ShowRunner? = null
        private set
    /** Gets a copy of every block of samples the show analyses (data, count, sample rate), for auto-calibration. */
    @Volatile var tap: ((FloatArray, Int, Int) -> Unit)? = null

    private var capture: AudioCapture? = null
    private var sender: Thread? = null
    private val queue = ArrayDeque<AudioFrame>()
    @Volatile private var stopRequested = false
    private var analyzer: AudioAnalyzer? = null
    private var silentSince = 0L
    private var warned = false

    @Synchronized fun start() {
        if (running.value) return
        val cfg = DesktopConfig
        stopRequested = false
        silentSince = System.nanoTime(); warned = false
        val cap = AudioCapture.create(cfg.audioInput)
        capture = cap
        cap.start({ buf, n, rate -> onSamples(buf, n, rate) }, { err -> status.value = err })
        sender = Thread(::senderLoop, "bb-show").apply { isDaemon = true; start() }
        running.value = true
        status.value = "Listening to ${cap.description.lowercase().replaceFirstChar { it }}"
    }

    @Synchronized fun stop() {
        if (!running.value) return
        stopRequested = true
        capture?.stop(); capture = null
        sender?.let { LockSupport.unpark(it); it.join(1000) }
        sender = null
        analyzer = null
        synchronized(queue) { queue.clear() }
        running.value = false
        live.value = null
        status.value = "Stopped"
    }

    fun restart() { stop(); start() }

    private fun onSamples(buf: FloatArray, n: Int, rate: Int) {
        var a = analyzer
        if (a == null || a.sampleRate != rate) { a = AudioAnalyzer(rate, hopSize = 512); analyzer = a }
        a.sensitivity = DesktopConfig.sensitivity
        tap?.invoke(buf, n, rate)
        a.process(buf, 0, n, System.nanoTime()) { frame ->
            synchronized(queue) {
                queue.addLast(frame)
                while (queue.size > 400) queue.removeFirst()
            }
            sender?.let { LockSupport.unpark(it) }
            if (frame.volumeRaw > 0f) {
                silentSince = frame.timeNanos
                if (warned) { warned = false; status.value = "Listening" }
            } else if (!warned && frame.timeNanos - silentSince > 8_000_000_000L) {
                warned = true
                status.value = "No sound yet. Play some music on this PC."
            }
        }
    }

    private fun senderLoop() {
        val socket = DatagramSocket().apply { broadcast = true }
        val show = ShowRunner(DesktopConfig, socket) { err -> if (err != null) status.value = err }
        runner = show
        var last = 0L
        var lastUi = 0L
        while (!stopRequested) {
            val delay = DesktopConfig.delayMs * 1_000_000L
            val frame = synchronized(queue) {
                val h = queue.peekFirst()
                if (h != null && System.nanoTime() >= h.timeNanos + delay) queue.removeFirst() else null
            }
            if (frame == null) {
                val h = synchronized(queue) { queue.peekFirst() }
                LockSupport.parkNanos(if (h == null) 20_000_000L else (h.timeNanos + delay - System.nanoTime()).coerceIn(0L, 20_000_000L))
                continue
            }
            val dt = if (last == 0L) 0.02f else ((frame.timeNanos - last) / 1e9f).coerceIn(0.001f, 0.1f)
            last = frame.timeNanos
            show.process(frame, dt)
            val now = System.nanoTime()
            if (now - lastUi > 33_000_000L || frame.beat) {
                lastUi = now
                live.value = LiveState(frame, show.previewRgb, show.scene)
            }
        }
        show.close()
        runner = null
        socket.close()
    }
}
