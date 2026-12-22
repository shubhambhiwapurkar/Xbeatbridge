package app.beatbridge.devices

/**
 * A [LightOutput] that does all its I/O on its own thread, so [send] never blocks the show.
 *
 * [send] only copies the newest frame. The worker [open]s the connection, then writes frames no
 * faster than [maxFps] (older frames are simply skipped), calls [keepAlive] when nothing new
 * came for [keepAliveMs], and on any exception reports it in [status], waits (1 s, then up to
 * 5 s) and opens again. [shutdown] runs on the worker when the output closes or fails.
 */
abstract class WorkerOutput(private val threadName: String, @Volatile var maxFps: Int, private val keepAliveMs: Long = 0) : LightOutput {
    @Volatile override var status: String = "Connecting…"
        protected set
    @Volatile override var online: Boolean = false
        protected set

    private val lock = Object()
    private var frame = ByteArray(0)
    private var framePixels = 0
    private var fresh = false
    @Volatile private var closed = false
    @Volatile private var thread: Thread? = null

    /** Frames actually written (for tests and the UI). */
    @Volatile var framesWritten = 0L
        private set

    protected abstract fun open()
    protected abstract fun write(rgb: ByteArray, pixels: Int)
    protected open fun keepAlive() {}
    protected open fun shutdown() {}
    /** Called every loop turn (≤ 250 ms apart) after [open]: read replies, update [online]. */
    protected open fun poll() {}

    override fun send(rgb: ByteArray, pixels: Int) {
        if (closed) return
        synchronized(lock) {
            val n = pixels * 3
            if (frame.size != n) frame = ByteArray(n)
            System.arraycopy(rgb, 0, frame, 0, minOf(n, rgb.size))
            framePixels = pixels
            fresh = true
            lock.notifyAll()
        }
        if (thread == null) synchronized(this) {
            if (thread == null && !closed) thread = Thread(::loop, "bb-$threadName").apply { isDaemon = true; start() }
        }
    }

    override fun close() {
        closed = true
        synchronized(lock) { lock.notifyAll() }
        if (thread == null) runCatching { shutdown() }
    }

    private fun loop() {
        var backoff = 1000L
        var buf = ByteArray(0)
        while (!closed) {
            try {
                status = "Connecting…"
                open()
                status = ""
                online = true
                backoff = 1000L
                var lastWrite = 0L
                var lastActivity = System.nanoTime()
                while (!closed) {
                    var pixels = -1
                    synchronized(lock) {
                        val minGap = 1_000_000_000L / maxFps.coerceAtLeast(1)
                        val now = System.nanoTime()
                        val waitNs = if (fresh) (lastWrite + minGap - now) else 250_000_000L
                        if (waitNs > 0) lock.wait((waitNs / 1_000_000L).coerceAtLeast(1))
                        val t = System.nanoTime()
                        if (fresh && t - lastWrite >= minGap) {
                            if (buf.size != frame.size) buf = ByteArray(frame.size)
                            System.arraycopy(frame, 0, buf, 0, frame.size)
                            pixels = framePixels
                            fresh = false
                        }
                    }
                    if (closed) break
                    val t = System.nanoTime()
                    if (pixels >= 0) {
                        write(buf, pixels)
                        framesWritten++
                        lastWrite = t; lastActivity = t
                    } else if (keepAliveMs > 0 && t - lastActivity > keepAliveMs * 1_000_000L) {
                        keepAlive(); lastActivity = t
                    }
                    poll()
                }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                online = false
                status = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                runCatching { shutdown() }
                val until = System.currentTimeMillis() + backoff
                while (!closed && System.currentTimeMillis() < until) synchronized(lock) { lock.wait(100) }
                backoff = (backoff * 2).coerceAtMost(5000L)
                continue
            }
        }
        runCatching { shutdown() }
        online = false
    }
}
