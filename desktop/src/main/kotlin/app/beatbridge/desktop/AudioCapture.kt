package app.beatbridge.desktop

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.TargetDataLine

/** A source of mono float samples (-1..1). [onSamples] gets (buffer, count, sampleRate). */
interface AudioCapture {
    fun start(onSamples: (FloatArray, Int, Int) -> Unit, onError: (String) -> Unit)
    fun stop()
    val description: String

    companion object {
        val isWindows = System.getProperty("os.name").lowercase().contains("win")

        /** Inputs the user can choose: "system" plus every Java Sound capture device. */
        fun inputs(): List<Pair<String, String>> {
            val list = mutableListOf("system" to if (isWindows) "What the PC is playing (recommended)" else "System audio (monitor / default input)")
            runCatching {
                for (info in AudioSystem.getMixerInfo()) {
                    val mixer = AudioSystem.getMixer(info)
                    if (mixer.targetLineInfo.any { it.lineClass == TargetDataLine::class.java }) list += info.name to info.name
                }
            }
            return list
        }

        fun create(input: String): AudioCapture =
            if (input == "system" && isWindows) WindowsLoopbackCapture() else JavaSoundCapture(if (input == "system") null else input)
    }
}

/**
 * Captures what Windows is playing through bb-loopback.exe (WASAPI loopback, see
 * desktop/native). The helper writes "BBLOOP 1 <rate> 1\n" then float32 mono samples.
 * Exit code 3 means the output device changed sample rate: we simply start it again.
 */
class WindowsLoopbackCapture : AudioCapture {
    @Volatile private var process: Process? = null
    @Volatile private var stopped = false
    private var thread: Thread? = null
    override val description = "What the PC is playing"

    override fun start(onSamples: (FloatArray, Int, Int) -> Unit, onError: (String) -> Unit) {
        stopped = false
        thread = Thread({
            var failures = 0
            while (!stopped) {
                val started = System.nanoTime()
                val ok = runOnce(onSamples, onError)
                if (stopped) break
                if (!ok) failures++ else failures = 0
                if (failures > 5) { onError("Windows audio capture keeps failing. Pick another input in Settings."); break }
                // brief pause before restarting, longer if it died immediately
                Thread.sleep(if (System.nanoTime() - started < 2_000_000_000L) 1500 else 300)
            }
        }, "bb-loopback").apply { isDaemon = true; start() }
    }

    private fun runOnce(onSamples: (FloatArray, Int, Int) -> Unit, onError: (String) -> Unit): Boolean {
        val exe = extractHelper() ?: run { onError("Audio helper missing from the app"); return false }
        val p = try {
            ProcessBuilder(exe.absolutePath).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        } catch (e: Exception) { onError("Couldn't start audio capture: ${e.message}"); return false }
        process = p
        // Keep p.outputStream open: the helper exits when its stdin closes (our crash guard).
        return try {
            val input = DataInputStream(p.inputStream.buffered(16384))
            val header = readLine(input)
            val parts = header.split(' ')
            if (parts.size < 3 || parts[0] != "BBLOOP") { onError("Unexpected audio helper output"); return false }
            val rate = parts[2].toInt()
            val bytes = ByteArray(512 * 4)
            val floats = FloatArray(512)
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            while (!stopped) {
                input.readFully(bytes)
                bb.rewind()
                for (i in 0 until 512) floats[i] = bb.getFloat()
                onSamples(floats, 512, rate)
            }
            true
        } catch (e: Exception) {
            // EOF: the helper exited (device change → code 3, or an error); the loop restarts it
            p.waitFor()
            p.exitValue() == 3
        } finally {
            runCatching { p.destroy() }
        }
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) return sb.toString().trim()
            sb.append(c.toChar())
            if (sb.length > 200) return sb.toString()
        }
    }

    /** Copies the helper out of the app's resources (once per version). */
    private fun extractHelper(): File? {
        val res = javaClass.getResourceAsStream("/native/windows-x64/bb-loopback.exe") ?: return null
        val data = res.use { it.readBytes() }
        val target = File(DesktopConfig.dir, "bin/bb-loopback-${data.size}.exe")
        if (!target.exists() || target.length() != data.size.toLong()) {
            target.parentFile.mkdirs()
            target.writeBytes(data)
        }
        return target
    }

    override fun stop() {
        stopped = true
        process?.destroy()
        thread?.join(1000)
    }
}

/** Any Java Sound capture device (microphone, line-in, "Stereo Mix", PulseAudio monitor…). */
class JavaSoundCapture(private val mixerName: String?) : AudioCapture {
    @Volatile private var stopped = false
    private var line: TargetDataLine? = null
    private var thread: Thread? = null
    override val description = mixerName ?: "Default input"

    override fun start(onSamples: (FloatArray, Int, Int) -> Unit, onError: (String) -> Unit) {
        stopped = false
        val rate = 48000
        val format = AudioFormat(rate.toFloat(), 16, 1, true, false)
        val l = try {
            val info = DataLine.Info(TargetDataLine::class.java, format)
            val mixer = mixerName?.let { n -> AudioSystem.getMixerInfo().firstOrNull { it.name == n } }
            (if (mixer != null) AudioSystem.getMixer(mixer).getLine(info) else AudioSystem.getLine(info)) as TargetDataLine
        } catch (e: Exception) { onError("Couldn't open audio input: ${e.message}"); return }
        try { l.open(format, 8192); l.start() } catch (e: Exception) { onError("Couldn't open audio input: ${e.message}"); return }
        line = l
        thread = Thread({
            val bytes = ByteArray(1024)
            val floats = FloatArray(512)
            while (!stopped) {
                val n = l.read(bytes, 0, bytes.size)
                if (n <= 0) continue
                val count = n / 2
                for (i in 0 until count) floats[i] = ((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xFF)).toShort() / 32768f
                onSamples(floats, count, rate)
            }
        }, "bb-javasound").apply { isDaemon = true; start() }
    }

    override fun stop() {
        stopped = true
        runCatching { line?.stop(); line?.close() }
        thread?.join(1000)
    }
}
