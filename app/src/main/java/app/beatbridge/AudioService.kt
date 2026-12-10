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
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.ArrayDeque
import java.util.concurrent.locks.LockSupport

/**
 * Foreground service: captures audio (other apps' playback, or the microphone), analyses it,
 * holds each frame back by the Bluetooth delay, then sends it to WLED.
 */
class AudioService : Service() {

    interface Listener {
        fun onFrame(frame: AudioFrame)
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
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var captureThread: Thread? = null
    private var senderThread: Thread? = null
    private val queue = ArrayDeque<AudioFrame>()
    @Volatile private var stopRequested = false
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown("Stopped")
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        val usePhoneAudio = Settings.source == AudioSource.PHONE_AUDIO
        try {
            when {
                usePhoneAudio -> startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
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
        try {
            record = if (usePhoneAudio) {
                val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
                @Suppress("DEPRECATION")
                val data: Intent? = intent?.getParcelableExtra(EXTRA_RESULT_DATA)
                if (data == null) throw IllegalStateException("Screen-capture permission missing")
                val mpm = getSystemService(MediaProjectionManager::class.java)
                val mp = mpm.getMediaProjection(code, data)
                    ?: throw IllegalStateException("Android refused the audio capture")
                mp.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() { main.post { shutdown("Audio capture ended") } }
                }, main)
                projection = mp
                buildPlaybackRecord(mp)
            } else {
                buildMicRecord()
            }
        } catch (e: SecurityException) {
            shutdown("Permission denied: ${e.message}")
            return START_NOT_STICKY
        } catch (e: Exception) {
            shutdown("Could not open audio: ${e.message}")
            return START_NOT_STICKY
        }

        val rec = record!!
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            shutdown("Audio capture could not be initialised")
            return START_NOT_STICKY
        }

        acquireWifiLock()
        stopRequested = false
        running = true
        rec.startRecording()
        captureThread = Thread({ captureLoop(rec) }, "bb-capture").also { it.start() }
        senderThread = Thread({ senderLoop() }, "bb-sender").also { it.start() }
        status(if (usePhoneAudio) "Listening to phone audio" else "Listening to microphone", true)
        return START_NOT_STICKY
    }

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

    // ---- capture + analysis ------------------------------------------------------------------

    private fun captureLoop(rec: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val analyzer = AudioAnalyzer(rec.sampleRate)
        val shorts = ShortArray(512)
        val floats = FloatArray(512)
        var silentSince = System.nanoTime()
        var warned = false
        while (!stopRequested) {
            analyzer.sensitivity = Settings.sensitivity
            val n = rec.read(shorts, 0, shorts.size)
            if (n <= 0) {
                if (n < 0) { main.post { shutdown("Audio read error $n") }; return }
                continue
            }
            val now = System.nanoTime()
            for (i in 0 until n) floats[i] = shorts[i] / 32768f
            analyzer.process(floats, 0, n, now) { frame ->
                synchronized(queue) {
                    queue.addLast(frame)
                    while (queue.size > 400) queue.removeFirst()   // ~8 s; never grow unbounded
                }
                LockSupport.unpark(senderThread)
                if (frame.volumeRaw > 0f) {
                    silentSince = frame.timeNanos
                    if (warned) { warned = false; status(runningText(), true) }
                } else if (!warned && frame.timeNanos - silentSince > 6_000_000_000L) {
                    warned = true
                    status(
                        if (Settings.source == AudioSource.PHONE_AUDIO)
                            "No sound captured. Is music playing? Some apps block capture; try another player or Microphone mode."
                        else "No sound from the microphone", true,
                    )
                }
            }
        }
    }

    private fun runningText() =
        if (Settings.source == AudioSource.PHONE_AUDIO) "Listening to phone audio" else "Listening to microphone"

    // ---- delayed sending --------------------------------------------------------------------

    private fun senderLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        val socket = try { DatagramSocket() } catch (e: Exception) {
            main.post { shutdown("Network error: ${e.message}") }; return
        }
        bindToWifi(socket)
        socket.broadcast = true
        val syncBuf = ByteArray(WledProtocol.SYNC_PACKET_SIZE)
        val renderer = EffectRenderer(Settings.ledCount)
        var resolvedIp = ""
        var target: InetAddress? = null
        val multicastAddr = InetAddress.getByName(WledProtocol.SYNC_MULTICAST)
        var lastFrameTime = 0L
        var seq = 1
        var lastUiPush = 0L
        var errorShown = false

        while (!stopRequested) {
            val frame: AudioFrame? = synchronized(queue) {
                val head = queue.peekFirst()
                if (head != null && System.nanoTime() >= head.timeNanos + Settings.delayMs * 1_000_000L) queue.removeFirst() else null
            }
            if (frame == null) {
                val head = synchronized(queue) { queue.peekFirst() }
                val wait = if (head == null) 20_000_000L
                           else (head.timeNanos + Settings.delayMs * 1_000_000L - System.nanoTime()).coerceIn(0L, 20_000_000L)
                LockSupport.parkNanos(wait)
                continue
            }

            // (Re)resolve the WLED address when it changes.
            val ip = Settings.wledIp.trim()
            if (ip != resolvedIp) {
                resolvedIp = ip
                target = if (ip.isEmpty()) null else runCatching { InetAddress.getByName(ip) }.getOrNull()
                if (ip.isNotEmpty() && target == null) status("Can't find WLED at \"$ip\"", true)
            }

            try {
                when (Settings.outputMode) {
                    OutputMode.SOUND_SYNC -> {
                        WledProtocol.syncPacket(frame, frame.beat, syncBuf)
                        val dest = if (Settings.multicast || target == null) multicastAddr else target
                        socket.send(DatagramPacket(syncBuf, syncBuf.size, dest, WledProtocol.SYNC_PORT))
                    }
                    OutputMode.DDP -> {
                        val t = target
                        if (t != null) {
                            renderer.pixelCount = Settings.ledCount.coerceIn(1, 4096)
                            renderer.effect = Settings.effect
                            renderer.mirror = Settings.mirror
                            renderer.brightness = Settings.brightness
                            renderer.hueShift = Settings.hueShift
                            val dt = if (lastFrameTime == 0L) 0.02f
                                     else ((frame.timeNanos - lastFrameTime) / 1e9f).coerceIn(0.001f, 0.1f)
                            val rgb = renderer.render(frame, dt)
                            for (p in WledProtocol.ddpPackets(rgb, renderer.pixelCount, seq)) {
                                socket.send(DatagramPacket(p, p.size, t, WledProtocol.DDP_PORT))
                            }
                            seq = if (seq >= 15) 1 else seq + 1
                        }
                    }
                }
                if (errorShown) { errorShown = false; status(runningText(), true) }
            } catch (e: Exception) {
                if (!errorShown) { errorShown = true; status("Send failed: ${e.message}. On Wi-Fi?", true) }
            }
            lastFrameTime = frame.timeNanos

            // The on-screen meter shows the delayed frame, i.e. exactly what the lights show.
            val now = System.nanoTime()
            if (now - lastUiPush > 30_000_000L || frame.beat) {
                lastUiPush = now
                listener?.let { l -> main.post { l.onFrame(frame) } }
            }
        }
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
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Light sync", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AudioService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("BeatBridge is syncing your lights")
            .setContentText("Tap to open")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }
}
