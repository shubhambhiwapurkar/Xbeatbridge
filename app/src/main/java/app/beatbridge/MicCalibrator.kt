package app.beatbridge

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process

/**
 * Auto-calibration on the phone: plays [Calibration.testSignal] through the current output while
 * the microphone records, and measures how long the sound took to come out. Also records a
 * stretch of the room for [Calibration.tuneSensitivity]. Everything here blocks: call it from a
 * background thread.
 */
object MicCalibrator {
    private const val RATE = 48000

    class Timing(
        /** Playback start → heard at the microphone, ms; null if the clicks weren't heard. */
        val latencyMs: Int?,
        /** What Android reports for this output, ms (less exact, but works for earphones); null if unknown. */
        val reportedMs: Int?,
        val located: Calibration.Located?,
        /** Where the sound went: "phone speaker", "Bluetooth", "wired headphones"… */
        val route: String,
        /** True when the output is earphones or headphones, which the microphone can't hear. */
        val earphones: Boolean,
        val error: String? = null,
    )

    /** A recording with the System.nanoTime at which each of its samples was captured. */
    private class Take(val samples: FloatArray, val count: Int, private val t0: Long, private val sampleRate: Int) {
        fun timeOf(frame: Int): Long = t0 + frame * 1_000_000_000L / sampleRate
        val startNanos get() = t0
    }

    @SuppressLint("MissingPermission")    // the caller checks RECORD_AUDIO
    private fun openMic(): AudioRecord? {
        val sources = buildList {
            // Unprocessed and voice-recognition input skip noise suppression, which eats clicks.
            add(MediaRecorder.AudioSource.UNPROCESSED)
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            add(MediaRecorder.AudioSource.MIC)
        }
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(src, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 16384) * 2)
            }.getOrNull() ?: continue
            if (rec.state == AudioRecord.STATE_INITIALIZED) return rec
            rec.release()
        }
        return null
    }

    /**
     * Records [ms] of microphone audio. [during] runs on the calling thread's helper once the
     * microphone has started and returns at once. Stamps every sample with its capture time:
     * from [AudioRecord.getTimestamp] when the phone supports it, else from when each read returned.
     */
    private fun record(ms: Int, during: (() -> Unit)? = null): Take? {
        val rec = openMic() ?: return null
        val total = ms * RATE / 1000
        val buf = FloatArray(total)
        val shorts = ShortArray(960)
        var got = 0
        var bestStart = Long.MAX_VALUE          // tightest "frame 0 was captured at" from read times
        var tsStart: Long? = null
        val ts = AudioTimestamp()
        val prio = Process.getThreadPriority(Process.myTid())
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) return null
            var started = false
            while (got < total) {
                val n = rec.read(shorts, 0, minOf(shorts.size, total - got))
                if (n < 0) return null
                if (n == 0) continue
                val now = System.nanoTime()
                for (i in 0 until n) buf[got + i] = shorts[i] / 32768f
                got += n
                bestStart = minOf(bestStart, now - got * 1_000_000_000L / RATE)
                if (tsStart == null && got > RATE / 10 &&
                    rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS && ts.framePosition > 0) {
                    tsStart = ts.nanoTime - ts.framePosition * 1_000_000_000L / RATE
                }
                // Give the microphone (and any auto-gain) 400 ms before playing anything.
                if (!started && got >= RATE * 4 / 10) { started = true; during?.invoke() }
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
            Process.setThreadPriority(prio)
        }
        // The hardware timestamp is better, as long as it agrees roughly with the read times.
        val start = tsStart?.takeIf { kotlin.math.abs(it - bestStart) < 150_000_000L } ?: bestStart
        return Take(buf, got, start, RATE)
    }

    private fun routeName(type: Int?): Pair<String, Boolean> = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "phone speaker" to false
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth" to true
        26 /* TYPE_BLE_HEADSET */ -> "Bluetooth earphones" to true
        27 /* TYPE_BLE_SPEAKER */ -> "Bluetooth speaker" to false
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headphones" to true
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset" to true
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB audio" to false
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI" to false
        else -> "speaker" to false
    }

    /** Plays the test clicks and listens for them. */
    fun measure(context: Context): Timing {
        val sig = Calibration.testSignal(RATE)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(sig.samples.size * 4)
                .build()
        }.getOrNull() ?: return Timing(null, null, null, "speaker", false, "Couldn't play the test sound")
        try {
            if (track.write(sig.samples, 0, sig.samples.size, AudioTrack.WRITE_BLOCKING) != sig.samples.size) {
                return Timing(null, null, null, "speaker", false, "Couldn't play the test sound")
            }
            // Make sure the clicks are audible even if media volume is very low.
            val am = context.getSystemService(AudioManager::class.java)
            val vol = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
            val maxVol = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
            val raised = am != null && maxVol > 0 && vol < maxVol / 2
            if (raised) runCatching { am!!.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol * 6 / 10, 0) }

            var playNanos = 0L
            val tsPlay = java.util.concurrent.atomic.AtomicLong(0L)
            val take = try {
                record(sig.recordMs + 400) {
                    playNanos = System.nanoTime()
                    track.play()
                    // What Android itself thinks: when frame 0 is presented, from the track's timestamp.
                    Thread {
                        val ts = AudioTimestamp()
                        repeat(20) {
                            Thread.sleep(50)
                            if (runCatching { track.getTimestamp(ts) }.getOrDefault(false) && ts.framePosition > RATE / 20) {
                                tsPlay.set(ts.nanoTime - ts.framePosition * 1_000_000_000L / RATE); return@Thread
                            }
                        }
                    }.apply { isDaemon = true; start() }
                }
            } finally {
                if (raised) runCatching { am!!.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0) }
            }
            val (route, earphones) = routeName(track.routedDevice?.type)
            // Reported latency: the track's own timestamp, else the hidden AudioTrack.getLatency().
            val hidden = runCatching { AudioTrack::class.java.getMethod("getLatency").invoke(track) as Int }.getOrNull()
            val reported = tsPlay.get().takeIf { it != 0L }?.let { ((it - playNanos) / 1_000_000L).toInt() }?.takeIf { it in 1..1500 }
                ?: hidden?.takeIf { it in 1..1500 }
            if (take == null) return Timing(null, reported, null, route, earphones, "Couldn't use the microphone. Stop the show and try again.")
            val rec = if (take.count == take.samples.size) take.samples else take.samples.copyOf(take.count)
            val minMs = ((playNanos - take.startNanos) / 1_000_000L).toInt() - 30
            val located = Calibration.locate(rec, sig, minMs.coerceAtLeast(0))
            val latency = located?.takeIf { it.reliable }?.let { ((take.timeOf(it.offsetSamples) - playNanos) / 1_000_000L).toInt() }
            return Timing(latency?.coerceAtLeast(0), reported, located, route, earphones)
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    /**
     * Records [seconds] of whatever the microphone hears (the user's music or game) and picks a
     * sensitivity for it. When the show is already listening to the microphone, borrows its audio
     * instead of opening the microphone a second time.
     */
    fun tune(seconds: Int = 10): Calibration.Tuning {
        val total = seconds * RATE
        if (AudioService.running) {
            val buf = FloatArray(total)
            var got = 0
            var rate = RATE
            val lock = Object()
            AudioService.tap = { data, n, r ->
                synchronized(lock) {
                    rate = r
                    val c = minOf(n, total - got)
                    if (c > 0) { System.arraycopy(data, 0, buf, got, c); got += c }
                    if (got >= total) lock.notifyAll()
                }
            }
            try {
                synchronized(lock) {
                    val deadline = System.currentTimeMillis() + seconds * 1000L + 4000
                    while (got < total && System.currentTimeMillis() < deadline) lock.wait(250)
                }
            } finally { AudioService.tap = null }
            val samples = synchronized(lock) { buf.copyOf(got) }
            return Calibration.tuneSensitivity(samples, rate)
        }
        val take = record(seconds * 1000 + 400)
            ?: return Calibration.Tuning(Settings.sensitivity, -120f, 0f, 0f, "Couldn't use the microphone")
        return Calibration.tuneSensitivity(take.samples.copyOfRange(RATE * 4 / 10, take.count), RATE)
    }
}
