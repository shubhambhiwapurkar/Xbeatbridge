package app.beatbridge.desktop

import app.beatbridge.Calibration
import kotlinx.coroutines.flow.MutableStateFlow
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine

/**
 * Auto-calibration on the PC. Plays [Calibration.testSignal] through the default output and
 * listens with the microphone. On Windows it also records what the PC is playing (the same
 * loopback the show listens to), so the delay is measured exactly as the show sees it: from
 * the moment the show would hear the clicks to the moment they come out of the speakers.
 */
object DesktopCalibrator {
    class State(val busy: Boolean, val text: String?, val version: Int)
    val state = MutableStateFlow(State(false, null, 0))
    private fun say(busy: Boolean, text: String?) { state.value = State(busy, text, state.value.version + 1) }

    /** Collects a stream of sample blocks with the System.nanoTime each block arrived. */
    private class Recorder(private val maxSamples: Int) {
        @Volatile var rate = 48000
        private val buf = FloatArray(maxSamples)
        private val ends = ArrayList<Int>()     // cumulative samples after each block
        private val times = ArrayList<Long>()   // nanoTime the block arrived
        var count = 0; private set
        val full get() = count >= maxSamples

        @Synchronized fun add(data: FloatArray, n: Int, r: Int) {
            rate = r
            val c = minOf(n, maxSamples - count)
            if (c <= 0) return
            System.arraycopy(data, 0, buf, count, c)
            count += c
            ends += count; times += System.nanoTime()
        }

        @Synchronized fun samples(): FloatArray = buf.copyOf(count)

        /** Time of [frame] as the show stamps it: from the block that delivered it. */
        @Synchronized fun stampOf(frame: Int): Long? {
            val i = ends.indexOfFirst { it > frame }.takeIf { it >= 0 } ?: return null
            return times[i] - (ends[i] - 1 - frame).toLong() * 1_000_000_000L / rate
        }

        /** Earliest time [frame] can have been captured, from the blocks up to 300 ms later: when it was heard. */
        @Synchronized fun heardAt(frame: Int): Long? {
            var best: Long? = null
            val window = rate * 3 / 10
            for (i in ends.indices) {
                val e = ends[i]
                if (e <= frame) continue
                if (e > frame + window) break
                val t = times[i] - (e - 1 - frame).toLong() * 1_000_000_000L / rate
                if (best == null || t < best) best = t
            }
            return best
        }
    }

    private fun usesLoopback() = DesktopConfig.audioInput == "system" && AudioCapture.isWindows

    fun autoCalibrate() {
        if (state.value.busy) return
        say(true, "Playing test clicks… keep the room quiet for 5 seconds")
        Thread({ runCatching { measure() }.onFailure { say(false, "Calibration failed: ${it.message}") } }, "bb-autocal")
            .apply { isDaemon = true; start() }
    }

    private fun measure() {
        val sig = Calibration.testSignal(48000)
        val ms = sig.recordMs + 500
        val mic = Recorder(ms * 48)
        val loop = Recorder(ms * 48)
        val micInput = DesktopConfig.audioInput.takeIf { it != "system" }
        val showRunning = DesktopShow.running.value
        // The microphone: the show's own input when that is a microphone and it's running, else open one.
        var micCapture: AudioCapture? = null
        var loopCapture: AudioCapture? = null
        var error: String? = null
        if (micInput != null && showRunning) {
            DesktopShow.tap = { d, n, r -> mic.add(d, n, r) }
        } else {
            micCapture = JavaSoundCapture(micInput).also { c -> c.start({ d, n, r -> mic.add(d, n, r) }) { error = it } }
        }
        if (usesLoopback()) {
            if (showRunning) DesktopShow.tap = { d, n, r -> loop.add(d, n, r) }
            else loopCapture = WindowsLoopbackCapture().also { c -> c.start({ d, n, r -> loop.add(d, n, r) }) { } }
        }
        var playNanos = 0L
        try {
            Thread.sleep(600)
            if (error != null || mic.count == 0) {
                say(false, "Couldn't hear the microphone${error?.let { " ($it)" } ?: ""}. Plug in a microphone or webcam, or set one as the default recording device in Windows.")
                return
            }
            val line = AudioSystem.getSourceDataLine(AudioFormat(48000f, 16, 1, true, false)) as SourceDataLine
            val bytes = ByteArray(sig.samples.size * 2)
            for (i in sig.samples.indices) {
                val v = (sig.samples[i] * 32767f).toInt().coerceIn(-32768, 32767)
                bytes[2 * i] = v.toByte(); bytes[2 * i + 1] = (v shr 8).toByte()
            }
            line.open(line.format, 48000 / 10 * 2)
            line.start()
            playNanos = System.nanoTime()
            line.write(bytes, 0, bytes.size)
            line.drain(); line.close()
            val deadline = System.currentTimeMillis() + 3000
            while (!mic.full && System.currentTimeMillis() < deadline) Thread.sleep(50)
        } finally {
            DesktopShow.tap = null
            micCapture?.stop(); loopCapture?.stop()
        }

        val micSig = if (mic.rate == 48000) sig else Calibration.testSignal(mic.rate)
        val heard = Calibration.locate(mic.samples(), micSig)?.takeIf { it.reliable }
        val heardAt = heard?.let { mic.heardAt(it.offsetSamples) }
        if (heard == null || heardAt == null) {
            say(false, "Couldn't hear the clicks clearly. Turn the volume up, move the microphone closer to the speakers and try again. " +
                "Headphones can't be heard by the microphone: hold one ear cup against it.")
            return
        }
        if (micInput != null) {
            DesktopConfig.delayMs = 0; DesktopConfig.save()
            say(false, "The microphone hears the speakers fine. The show listens to that microphone, so it already hears the sound " +
                "when you do: delay set to 0 ms. Next: play something and tap Tune sensitivity.")
            return
        }
        // Reference: when the show itself would have heard the clicks (loopback), else when we started playing.
        val loopSig = if (loop.rate == 48000) sig else Calibration.testSignal(loop.rate)
        val ref = if (loop.count > 0) Calibration.locate(loop.samples(), loopSig)?.takeIf { it.matched >= it.total - 1 }
            ?.let { loop.stampOf(it.offsetSamples) } else null
        val latency = ((heardAt - (ref ?: playNanos)) / 1_000_000L).toInt()
        val delay = if (ref != null) latency.coerceIn(0, 600) else Calibration.delayFor(latency)
        DesktopConfig.delayMs = delay; DesktopConfig.save()
        RemoteServer.changes.value++
        say(false, "Heard ${heard.matched} of ${heard.total} clicks: the speakers play ${latency.coerceAtLeast(0)} ms after " +
            (if (ref != null) "the show hears the sound" else "the app plays it") + ". Delay set to $delay ms.")
    }

    fun tune() {
        if (state.value.busy) return
        if (!DesktopShow.running.value && DesktopConfig.audioInput == "system") {
            say(false, "Start the show and play something first."); return
        }
        say(true, "Listening for 10 seconds… play your music or game as loud as you normally would")
        Thread({
            val rec = Recorder(10 * 48000)
            var cap: AudioCapture? = null
            try {
                if (DesktopShow.running.value) DesktopShow.tap = { d, n, r -> rec.add(d, n, r) }
                else cap = JavaSoundCapture(DesktopConfig.audioInput).also { it.start({ d, n, r -> rec.add(d, n, r) }) { } }
                val deadline = System.currentTimeMillis() + 14_000
                while (!rec.full && System.currentTimeMillis() < deadline) Thread.sleep(100)
            } finally { DesktopShow.tap = null; cap?.stop() }
            val r = Calibration.tuneSensitivity(rec.samples(), rec.rate)
            if (r.problem != null && r.contrast <= 0f) { say(false, r.problem); return@Thread }
            DesktopConfig.sensitivity = r.sensitivity; DesktopConfig.save()
            RemoteServer.changes.value++
            say(false, "Sensitivity set to ${(r.sensitivity * 100).toInt()}%" +
                (if (r.bpm > 0f) " (heard about ${r.bpm.toInt()} BPM)" else "") + "." + (r.problem?.let { " $it" } ?: ""))
        }, "bb-autotune").apply { isDaemon = true; start() }
    }
}
