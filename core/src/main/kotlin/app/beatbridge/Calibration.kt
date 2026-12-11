package app.beatbridge

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Automatic calibration with the microphone.
 *
 * **Timing.** The app plays [testSignal], a few short clicks at irregular gaps, through whatever
 * the phone or PC is playing on, and records the microphone at the same time. [locate] finds
 * the clicks in the recording; the time between playing and hearing them is the output delay
 * the lights have to wait for. The gaps are irregular so the click pattern only lines up with
 * itself at one offset, which rules out locking on to the wrong click.
 *
 * **Sensitivity.** [tuneSensitivity] runs the real [AudioAnalyzer] over a few seconds of what
 * the microphone hears (the user's music or game) at several sensitivities and picks the one
 * whose volume uses the light's range best: dark between hits, bright on them, rarely pinned.
 */
object Calibration {

    /** Click start times in ms, after [LEAD_MS]. Irregular gaps: any shift but 0 matches at most 2 clicks. */
    val CLICKS_MS = intArrayOf(0, 410, 950, 1330, 1960, 2440, 3070, 3480)
    /** Quiet before the first click, so the detector knows the room's background level. */
    const val LEAD_MS = 300
    /** Longest output delay we look for. Bluetooth speakers are rarely above 500 ms. */
    const val MAX_DELAY_MS = 1000
    private const val CLICK_MS = 10
    private const val TAIL_MS = 200

    class TestSignal(val samples: FloatArray, val sampleRate: Int) {
        /** How long to record after playback starts so the last click can arrive late. */
        val recordMs: Int get() = (samples.size * 1000L / sampleRate).toInt() + MAX_DELAY_MS
    }

    /**
     * The clicks: 10 ms of noise, high-passed so small phone speakers play it loudly, with a
     * 0.5 ms attack and a 2.5 ms decay. Deterministic (fixed LCG seed).
     */
    fun testSignal(sampleRate: Int = 48000): TestSignal {
        val total = (LEAD_MS + CLICKS_MS.last() + CLICK_MS + TAIL_MS) * sampleRate / 1000
        val out = FloatArray(total)
        var seed = 0x2545F491L
        val len = CLICK_MS * sampleRate / 1000
        val attack = sampleRate / 2000
        for (c in CLICKS_MS) {
            val start = (LEAD_MS + c) * sampleRate / 1000
            var prev = 0f
            for (i in 0 until len) {
                seed = (seed * 6364136223846793005L + 1442695040888963407L)
                val white = ((seed ushr 40).toInt() and 0xFFFF) / 32768f - 1f
                val hp = white - prev; prev = white
                val t = i.toFloat() / sampleRate
                val env = (if (i < attack) i.toFloat() / attack else 1f) * exp(-t / 0.0025f)
                out[start + i] = hp * env
            }
        }
        var peak = 0f
        for (s in out) peak = max(peak, abs(s))
        if (peak > 0f) for (i in out.indices) out[i] *= 0.9f / peak
        return TestSignal(out, sampleRate)
    }

    /**
     * Where the test signal starts in a recording.
     * @property offsetSamples recording sample at which the signal's first sample arrived.
     * @property matched clicks heard clearly at that offset, out of [total].
     * @property clarity best score / best score at any other offset; 1 = ambiguous.
     */
    class Located(val offsetSamples: Int, val matched: Int, val total: Int, val clarity: Float) {
        val reliable: Boolean get() = matched >= total - 2 && clarity >= 1.5f
    }

    /**
     * Find [signal] in [recording] (same sample rate, mono, -1..1), searching arrivals from
     * [minOffsetMs] to [minOffsetMs] + [MAX_DELAY_MS] after the recording starts.
     * Returns null when the clicks can't be told apart from the background.
     */
    fun locate(recording: FloatArray, signal: TestSignal, minOffsetMs: Int = 0): Located? {
        val sr = signal.sampleRate
        val frame = max(1, sr / 1000)               // 1 ms frames
        val n = recording.size / frame
        if (n < 50) return null
        // Energy per ms of the first difference: emphasises the clicks over hum and rumble.
        val e = DoubleArray(n)
        var prev = 0f
        for (k in 0 until n) {
            var s = 0.0
            for (i in k * frame until (k + 1) * frame) {
                val d = recording[i] - prev; prev = recording[i]
                s += (d * d).toDouble()
            }
            e[k] = s
        }
        // Onset strength: log ratio of this ms to the 10 ms that ended 3 ms earlier.
        var floor = e.sorted()[n / 5]
        if (floor <= 0.0) floor = 1e-12
        val eps = floor * 0.5 + 1e-15
        val onset = FloatArray(n)
        for (k in 13 until n) {
            var bg = 0.0
            for (j in k - 12..k - 3) bg += e[j]
            bg /= 10.0
            onset[k] = max(0.0, ln((e[k] + eps) / (bg + eps))).toFloat()
        }
        val clicks = IntArray(CLICKS_MS.size) { LEAD_MS + CLICKS_MS[it] }
        val maxLag = minOf(minOffsetMs + MAX_DELAY_MS, n - clicks.last() - 2)
        if (maxLag < minOffsetMs) return null
        val scores = FloatArray(maxLag + 1)
        for (lag in minOffsetMs..maxLag) {
            var s = 0f
            for (c in clicks) {
                val k = c + lag
                s += max(onset[k], max(onset[k - 1], onset[k + 1])).coerceAtMost(6f)
            }
            scores[lag] = s
        }
        var best = minOffsetMs
        for (lag in minOffsetMs..maxLag) if (scores[lag] > scores[best]) best = lag
        // Echoes arrive after the direct sound and can score as well: take the earliest strong
        // match up to 80 ms before the best one.
        val peak = scores[best]
        for (lag in maxOf(minOffsetMs, best - 80) until best - 3) {
            if (scores[lag] >= 0.7f * peak && scores[lag] >= scores[lag - 1].coerceAtLeast(0f) && scores[lag] >= scores[lag + 1]) {
                best = lag; break
            }
        }
        var second = 0f
        for (lag in minOffsetMs..maxLag) if (lag < best - 25 || lag > best + 100) second = max(second, scores[lag])
        // Exact onset: the ms within ±1 where the clicks rise the most, summed over the clicks.
        var fine = best; var fineScore = -1f
        for (lag in best - 1..best + 1) {
            if (lag < minOffsetMs || lag > maxLag) continue
            var s = 0f
            for (c in clicks) s += onset[c + lag]
            if (s > fineScore) { fineScore = s; fine = lag }
        }
        val matched = clicks.count { c -> (c + fine - 1..c + fine + 1).any { onset[it] >= 1.6f } }
        if (matched < 3) return null
        return Located(fine * frame, matched, clicks.size, if (second > 0f) scores[best] / second else 9f)
    }

    /**
     * The result of [tuneSensitivity].
     * @property levelDb median loudness the microphone heard, dBFS.
     * @property problem plain-English reason the result can't be trusted, or null.
     */
    class Tuning(val sensitivity: Float, val levelDb: Float, val bpm: Float, val contrast: Float, val problem: String?)

    /** Sensitivities tried by [tuneSensitivity]. */
    val SENSITIVITY_STEPS = floatArrayOf(0.15f, 0.25f, 0.35f, 0.45f, 0.55f, 0.65f, 0.75f, 0.85f, 0.95f)

    /**
     * Pick the sensitivity for a few seconds (5–15) of what the microphone hears. Each step runs
     * a fresh [AudioAnalyzer]; the first 1.5 s of every run are skipped while its auto-gain settles.
     * The score rewards contrast (90th minus 10th percentile of the volume), punishes a light that
     * is pinned at full or never gets bright, and, when the tempo tracker is sure, beat counts
     * far from the tempo.
     */
    fun tuneSensitivity(recording: FloatArray, sampleRate: Int): Tuning {
        val level = levelDb(recording, sampleRate)
        if (recording.size < sampleRate * 4) return Tuning(0.5f, level, 0f, 0f, "Not enough sound recorded")
        if (level < -62f) return Tuning(0.5f, level, 0f, 0f, "Too quiet: turn the music up or move the phone closer to the speaker")
        val settle = (1.5f * sampleRate).toLong()
        var bestS = 0.5f; var bestScore = -1e9f; var bestContrast = 0f; var bpm = 0f
        for (s in SENSITIVITY_STEPS) {
            val a = AudioAnalyzer(sampleRate)
            a.sensitivity = s
            val vols = ArrayList<Float>()
            var beats = 0
            var last: AudioFrame? = null
            var pos = 0
            val block = 1024
            while (pos < recording.size) {
                val count = minOf(block, recording.size - pos)
                val t = (pos + count).toLong() * 1_000_000_000L / sampleRate
                a.process(recording, pos, count, t) { f ->
                    if (f.timeNanos * sampleRate / 1_000_000_000L >= settle) {
                        vols += f.volumeRaw / 255f
                        if (f.beat) beats++
                    }
                    last = f
                }
                pos += count
            }
            if (vols.size < 20) continue
            vols.sort()
            val p10 = vols[vols.size / 10]
            val p50 = vols[vols.size / 2]
            val p90 = vols[vols.size * 9 / 10]
            val pinned = vols.count { it >= 0.98f }.toFloat() / vols.size
            var score = (p90 - p10)
            score -= 2f * max(0f, pinned - 0.15f)            // full on too often: no headroom for hits
            score -= 1.5f * max(0f, 0.55f - p90)              // never gets bright
            score -= 0.5f * max(0f, p10 - 0.25f)              // never gets dark
            score -= 0.3f * abs(p50 - 0.4f)
            val f = last
            if (f != null && f.tempoConfidence >= BeatTracker.CONFIDENT && f.bpm > 0f) {
                bpm = f.bpm
                val seconds = vols.size.toFloat() * a.hopSize / sampleRate
                val expected = f.bpm / 60f * seconds
                score -= 0.4f * (abs(beats - expected) / expected).coerceAtMost(1f)
            }
            score -= 0.05f * abs(s - 0.5f)                    // ties go to the middle
            if (score > bestScore) { bestScore = score; bestS = s; bestContrast = p90 - p10 }
        }
        val problem = if (bestContrast < 0.25f) "The sound is very even (steady noise?), so the lights may look flat. Try a song with a clear beat." else null
        return Tuning(bestS, level, bpm, bestContrast, problem)
    }

    /** Median loudness over 50 ms blocks, dBFS. */
    fun levelDb(x: FloatArray, sampleRate: Int = 48000): Float {
        val block = max(1, sampleRate / 20)
        val levels = ArrayList<Float>()
        var i = 0
        while (i + block <= x.size) {
            var s = 0.0
            for (j in i until i + block) s += (x[j] * x[j]).toDouble()
            levels += (20 * log10(sqrt(s / block) + 1e-9)).toFloat()
            i += block
        }
        if (levels.isEmpty()) return -120f
        levels.sort()
        return levels[levels.size / 2]
    }

    /**
     * Delay setting for a measured output latency (ms from starting playback to the microphone
     * hearing it). The capture path and Wi-Fi to the lights each add some time of their own, so a
     * little less than the full latency lines the lights up with the sound.
     */
    fun delayFor(latencyMs: Int): Int = (latencyMs - PIPELINE_MS).coerceIn(0, 600)
    const val PIPELINE_MS = 15
}
