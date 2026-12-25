package app.beatbridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.Visualizer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import java.net.DatagramSocket
import java.util.ArrayDeque
import java.util.concurrent.locks.LockSupport

/**
 * Foreground service: gets audio (other apps' playback, the microphone, or the experimental
 * no-prompt Visualizer), analyses it, holds each frame back by the Bluetooth delay, then hands
 * it to the shared [ShowRunner], which renders and sends to every WLED.
 */
class AudioService : Service() {

    interface Listener {
        /** [rgb] is the LED output (phone effects mode only); [scene] describes what's showing. */
        fun onFrame(frame: AudioFrame, rgb: ByteArray?, scene: String)
        fun onStatus(text: String, running: Boolean)
    }

    companion object {
        const val ACTION_START = "app.beatbridge.START"
        const val ACTION_STOP = "app.beatbridge.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        private const val CHANNEL = "beatbridge"
        private const val NOTIF_ID = 1
        private const val SAMPLE_RATE = 48000

        @Volatile var listener: Listener? = null
        @Volatile var running = false
            private set
        @Volatile var lastStatus = "Stopped"
            private set
        /** The running show, for the Next scene / Flash buttons and the AI DJ. */
        @Volatile var runner: ShowRunner? = null
            private set
        /** Latest delayed frame, for the AI DJ (energy, tempo). */
        @Volatile var lastFrame: AudioFrame? = null
            private set

        /** Gets a copy of every block of samples the show analyses (data, count, sample rate), for auto-calibration. */
        @Volatile var tap: ((FloatArray, Int, Int) -> Unit)? = null

        // Capture times of recent detected beats (System.nanoTime), for tap calibration.
        private val beatTimes = LongArray(48)
        private var beatPos = 0
        fun recentBeats(): LongArray = synchronized(beatTimes) { beatTimes.filter { it != 0L }.sorted().toLongArray() }
        private fun recordBeat(t: Long) = synchronized(beatTimes) { beatTimes[beatPos] = t; beatPos = (beatPos + 1) % beatTimes.size }
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var visualizer: Visualizer? = null
    private var visThread: HandlerThread? = null
    private var captureThread: Thread? = null
    private var senderThread: Thread? = null
    private val queue = ArrayDeque<AudioFrame>()
    @Volatile private var stopRequested = false
    private var wifiLock: WifiManager.WifiLock? = null
    private var source = AudioSource.PHONE_AUDIO

    // silence watchdog
    private var silentSince = 0L
    private var warned = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown("Stopped")
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        source = Settings.source
        try {
            when {
                source == AudioSource.PHONE_AUDIO -> startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                // The microphone service type only exists from Android 11.
                Build.VERSION.SDK_INT >= 30 -> startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                else -> startForeground(NOTIF_ID, buildNotification())
            }
        } catch (e: Exception) {
            status("Could not start: ${e.message}", false)
            stopSelf()
            return START_NOT_STICKY
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            shutdown("Audio permission is needed to hear the music")
            return START_NOT_STICKY
        }

        stopRequested = false
        silentSince = System.nanoTime(); warned = false
        try {
            when (source) {
                AudioSource.PHONE_AUDIO -> {
                    val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
                    @Suppress("DEPRECATION")
                    val data: Intent = intent?.getParcelableExtra(EXTRA_RESULT_DATA)
                        ?: throw IllegalStateException("Audio capture permission missing")
                    val mpm = getSystemService(MediaProjectionManager::class.java)
                    val mp = mpm.getMediaProjection(code, data) ?: throw IllegalStateException("Android refused the audio capture")
                    mp.registerCallback(object : MediaProjection.Callback() {
                        override fun onStop() { main.post { shutdown("Audio capture ended") } }
                    }, main)
                    projection = mp
                    startRecord(buildPlaybackRecord(mp))
                }
                AudioSource.MICROPHONE -> startRecord(buildMicRecord())
                AudioSource.NO_PROMPT -> startVisualizer()
            }
        } catch (e: SecurityException) {
            shutdown("Permission denied: ${e.message}")
            return START_NOT_STICKY
        } catch (e: Exception) {
            shutdown(if (source == AudioSource.NO_PROMPT) "No-prompt mode isn't supported on this phone (${e.message}). Use Phone audio." else "Could not open audio: ${e.message}")
            return START_NOT_STICKY
        }

        if (!Settings.batterySaver) acquireWifiLock()
        running = true
        senderThread = Thread({ senderLoop() }, "bb-sender").also { it.start() }
        status(runningText(), true)
        return START_NOT_STICKY
    }

    private fun runningText() = when (source) {
        AudioSource.PHONE_AUDIO -> "Listening to phone audio"
        AudioSource.MICROPHONE -> "Listening to microphone"
        AudioSource.NO_PROMPT -> "Listening (no-prompt mode, experimental)"
    } + if (Settings.batterySaver) " · battery saver" else ""

    // ---- AudioRecord sources -------------------------------------------------------------

    @SuppressLint("MissingPermission")   // checked in onStartCommand
    private fun buildPlaybackRecord(mp: MediaProjection): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(min, 8192) * 2)
            .setAudioPlaybackCaptureConfig(config)
            .build()
    }

    @SuppressLint("MissingPermission")   // checked in onStartCommand
    private fun buildMicRecord(): AudioRecord {
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioRecord(
            MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 8192) * 2,
        )
    }

    private fun startRecord(rec: AudioRecord) {
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); throw IllegalStateException("audio capture could not be initialised") }
        record = rec
        rec.startRecording()
        captureThread = Thread({ captureLoop(rec) }, "bb-capture").also { it.start() }
    }

    private fun captureLoop(rec: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        // Battery saver: ~30 analyses per second instead of ~47.
        val hop = if (Settings.batterySaver) 1600 else 512     // 512: ~94 analyses a second, ~11 ms between frames
        val analyzer = AudioAnalyzer(rec.sampleRate, fftSize = 2048, hopSize = hop)
        val shorts = ShortArray(512)
        val floats = FloatArray(512)
        while (!stopRequested) {
            analyzer.sensitivity = Settings.sensitivity
            val n = rec.read(shorts, 0, shorts.size)
            if (n <= 0) {
                if (n < 0) { main.post { shutdown("Audio read error $n") }; return }
                continue
            }
            val now = System.nanoTime()
            for (i in 0 until n) floats[i] = shorts[i] / 32768f
            tap?.invoke(floats, n, rec.sampleRate)
            analyzer.process(floats, 0, n, now, ::onAnalysed)
        }
    }

    // ---- experimental no-prompt source ------------------------------------------------------

    /**
     * Android's Visualizer on audio session 0 (the global output mix). Deprecated, but on many
     * phones it still delivers the mixed output without the capture prompt. Snapshots arrive
     * ~20 times a second as 8-bit PCM; we feed each one to the analyser as one hop.
     */
    private fun startVisualizer() {
        val ht = HandlerThread("bb-visualizer", Process.THREAD_PRIORITY_URGENT_AUDIO).also { it.start() }
        visThread = ht
        val ready = java.util.concurrent.CountDownLatch(1)
        var error: Throwable? = null
        Handler(ht.looper).post {
            try {
                val v = Visualizer(0)
                val size = Visualizer.getCaptureSizeRange()[1].coerceAtMost(1024)
                v.captureSize = size
                v.scalingMode = Visualizer.SCALING_MODE_NORMALIZED
                val rate = v.samplingRate / 1000            // mHz → Hz
                val analyzer = AudioAnalyzer(if (rate > 0) rate else 48000, fftSize = size, hopSize = size)
                val floats = FloatArray(size)
                v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(vis: Visualizer, wave: ByteArray, samplingRate: Int) {
                        if (stopRequested) return
                        analyzer.sensitivity = Settings.sensitivity
                        val n = minOf(wave.size, floats.size)
                        for (i in 0 until n) floats[i] = ((wave[i].toInt() and 0xFF) - 128) / 128f
                        tap?.invoke(floats, n, analyzer.sampleRate)
                        analyzer.process(floats, 0, n, System.nanoTime(), ::onAnalysed)
                    }
                    override fun onFftDataCapture(vis: Visualizer, fft: ByteArray, samplingRate: Int) {}
                }, Visualizer.getMaxCaptureRate(), true, false)
                v.enabled = true
                visualizer = v
            } catch (t: Throwable) {
                error = t
            }
            ready.countDown()
        }
        ready.await()
        error?.let { ht.quitSafely(); visThread = null; throw (it as? Exception ?: RuntimeException(it)) }
    }

    // ---- analysed frames → delay queue ------------------------------------------------------

    private fun onAnalysed(frame: AudioFrame) {
        if (frame.beat) recordBeat(frame.timeNanos)
        synchronized(queue) {
            queue.addLast(frame)
            while (queue.size > 400) queue.removeFirst()   // ~8 s; never grow unbounded
        }
        senderThread?.let { LockSupport.unpark(it) }
        if (frame.volumeRaw > 0f) {
            silentSince = frame.timeNanos
            if (warned) { warned = false; status(runningText(), true) }
        } else if (!warned && frame.timeNanos - silentSince > 6_000_000_000L) {
            warned = true
            status(
                when (source) {
                    AudioSource.PHONE_AUDIO -> "No sound captured. Is music playing? Some apps block capture; try another player or Microphone."
                    AudioSource.NO_PROMPT -> "No sound in no-prompt mode. This phone may not support it; switch to Phone audio in Setup."
                    AudioSource.MICROPHONE -> "No sound from the microphone"
                }, true,
            )
        }
    }

    private fun senderLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        val socket = try { DatagramSocket() } catch (e: Exception) {
            main.post { shutdown("Network error: ${e.message}") }; return
        }
        bindToWifi(socket)
        socket.broadcast = true
        var errorShown = false
        val show = ShowRunner(Settings, socket) { err ->
            if (err != null && !errorShown) { errorShown = true; status("$err. On Wi-Fi?", true) }
            if (err == null && errorShown) { errorShown = false; status(runningText(), true) }
        }
        runner = show
        var lastFrameTime = 0L
        var lastUiPush = 0L

        while (!stopRequested) {
            val delayNanos = Settings.delayMs * 1_000_000L
            val frame: AudioFrame? = synchronized(queue) {
                val head = queue.peekFirst()
                if (head != null && System.nanoTime() >= head.timeNanos + delayNanos) queue.removeFirst() else null
            }
            if (frame == null) {
                val head = synchronized(queue) { queue.peekFirst() }
                val wait = if (head == null) 20_000_000L
                           else (head.timeNanos + delayNanos - System.nanoTime()).coerceIn(0L, 20_000_000L)
                LockSupport.parkNanos(wait)
                continue
            }
            val dt = if (lastFrameTime == 0L) 0.02f else ((frame.timeNanos - lastFrameTime) / 1e9f).coerceIn(0.001f, 0.1f)
            lastFrameTime = frame.timeNanos
            show.process(frame, dt)
            lastFrame = frame

            // The on-screen meter shows the delayed frame, i.e. exactly what the lights show.
            val l = listener ?: continue
            val now = System.nanoTime()
            val uiInterval = if (Settings.batterySaver) 66_000_000L else 33_000_000L
            if (now - lastUiPush > uiInterval || frame.beat) {
                lastUiPush = now
                val rgb = show.previewRgb
                val scene = show.scene
                main.post { l.onFrame(frame, rgb, scene) }
            }
        }
        show.close()
        runner = null
        socket.close()
    }

    /** Send over Wi-Fi even if mobile data is the default route. */
    private fun bindToWifi(socket: DatagramSocket) {
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION")
            val wifi = cm.allNetworks.firstOrNull {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            wifi?.bindSocket(socket)
        }
    }

    private fun acquireWifiLock() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "beatbridge").apply {
                setReferenceCounted(false); acquire()
            }
        }
    }

    // ---- lifecycle ---------------------------------------------------------------------------

    private fun shutdown(reason: String) {
        stopRequested = true
        senderThread?.let { LockSupport.unpark(it) }
        runCatching { record?.stop() }
        runCatching { visualizer?.enabled = false; visualizer?.release() }
        visualizer = null
        visThread?.quitSafely(); visThread = null
        captureThread?.join(500)
        senderThread?.join(500)
        runCatching { record?.release() }
        record = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { wifiLock?.release() }
        wifiLock = null
        synchronized(queue) { queue.clear() }
        running = false
        status(reason, false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) shutdown("Stopped")
        super.onDestroy()
    }

    private fun status(text: String, isRunning: Boolean) {
        lastStatus = text
        listener?.let { l -> main.post { l.onStatus(text, isRunning) } }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Light show", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AudioService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("BeatBridge light show is running")
            .setContentText("Tap to open")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }
}
