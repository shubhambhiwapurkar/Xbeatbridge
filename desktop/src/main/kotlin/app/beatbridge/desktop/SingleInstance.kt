package app.beatbridge.desktop

import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.nio.channels.FileLock

/**
 * Only one BeatBridge may drive the lights: two copies would both stream to every WLED.
 * The first copy holds a lock file; a second one asks it to show its window, then exits.
 */
object SingleInstance {
    private var lock: FileLock? = null

    /** True if this is the only copy running. Never blocks startup if locking itself fails. */
    fun acquire(): Boolean {
        val f = File(DesktopConfig.dir, "instance.lock")
        val channel = runCatching { RandomAccessFile(f, "rw").channel }.getOrNull() ?: return true
        return try {
            lock = channel.tryLock()       // null: another process holds it
            lock != null
        } catch (e: java.nio.channels.OverlappingFileLockException) {
            false
        } catch (e: java.io.IOException) {
            true                           // locking unsupported here: let it run
        }
    }

    fun showOther() {
        val base = DesktopConfig.remotePort
        for (port in base..base + 2) {
            val ok = runCatching {
                val c = URI("http://127.0.0.1:$port/api/action").toURL().openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 800; c.readTimeout = 1500
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write("""{"action":"show"}""".toByteArray()) }
                c.responseCode == 200
            }.getOrDefault(false)
            if (ok) return
        }
    }
}
