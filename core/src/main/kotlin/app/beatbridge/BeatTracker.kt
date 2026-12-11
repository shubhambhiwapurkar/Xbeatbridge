package app.beatbridge

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Finds the song's tempo and keeps a steady beat clock locked to it, the way a lighting
 * operator taps along: lights hit on the beat even when a kick is quiet or missing, and
 * don't fire on every stray hi-hat.
 *
 *  - Tempo: autocorrelation of the onset envelope over the last ~8 s, evaluated on a
 *    0.5 BPM grid from 60 to 190 BPM with a comb (period and double period) and a prior
 *    that prefers ~120 BPM, so a four-on-the-floor song reads 128 and not 64 or 256.
 *  - Phase: the offset where kick onsets line up best on that grid; a slow phase-locked
 *    loop pulls the beat clock towards it.
 *  - Bars: beats are counted in fours. The downbeat is the beat that most often carries a
 *    kick without a snare (snares sit on 2 and 4 in most pop, rock, hip hop and EDM), plus
 *    crashes and other broadband hits.
 *
 * Call [push] once per analysis frame with that frame's onset strengths.
 */
class BeatTracker(private val fps: Float) {
    companion object {
        const val MIN_BPM = 60f
        const val MAX_BPM = 190f
        /** Below this the tempo is a guess: callers should use raw onsets instead. */
        const val CONFIDENT = 0.18f
    }

    private val len = (fps * 8f).toInt().coerceAtLeast(64)
    private val onset = FloatArray(len)
    private val low = FloatArray(len)
    private val snare = FloatArray(len)
    private val high = FloatArray(len)
    private val bass = FloatArray(len)
    private var head = 0
    private var count = 0

    private var onsetPeak = 1e-6f
    private var lowPeak = 1e-6f
    private var snarePeak = 1e-6f
    private var highPeak = 1e-6f
    private var bassPeak = 1e-6f

    /** Current tempo estimate. */
    var bpm = 120f; private set
    /** 0..1: how clearly periodic the music is. */
    var confidence = 0f; private set
    /** 0..1: fraction of the current beat that has passed (0 = on the beat). */
    var phase = 0f; private set
    /** 0..3: position of the current beat in its bar (0 = downbeat). */
    var beatInBar = 0; private set

    val confident get() = confidence > CONFIDENT && quietFrames < fps

    private var candidate = 0f
    private var candidateHits = 0
    private var sinceTempo = 0
    private var sincePhase = 0
    private var framesSinceFire = 1e4f
    private var beatCount = 0
    private val barAcc = FloatArray(4)
    private var downIdx = 0
    private var quietFrames = 0

    /**
     * Adds one frame. [all] is broadband onset strength, [lowOnset] the kick range and
     * [snareOnset] the snare range, [highOnset] cymbals and [bassOnset] linear (uncompressed)
     * bass flux, which also jumps when a new bass note starts (all ≥ 0, any scale).
     * [active] is false during silence. Returns true when the beat clock ticks on this frame.
     */
    fun push(all: Float, lowOnset: Float, snareOnset: Float, highOnset: Float = 0f, bassOnset: Float = 0f, active: Boolean = true): Boolean {
        highPeak = max(highPeak * 0.9995f, highOnset)
        bassPeak = max(bassPeak * 0.9995f, bassOnset)
        high[head] = highOnset / highPeak
        bass[head] = bassOnset / bassPeak
        onsetPeak = max(onsetPeak * 0.9995f, all)
        lowPeak = max(lowPeak * 0.9995f, lowOnset)
        snarePeak = max(snarePeak * 0.9995f, snareOnset)
        onset[head] = all / onsetPeak
        low[head] = lowOnset / lowPeak
        snare[head] = snareOnset / snarePeak
        head = (head + 1) % len
        if (count < len) count++
        quietFrames = if (active) 0 else quietFrames + 1

        if (++sinceTempo >= max(1, (fps * 0.5f).toInt()) && count > fps * 3) { sinceTempo = 0; estimateTempo() }
        val period = 60f * fps / bpm
        if (++sincePhase >= 2 && count > fps * 2) { sincePhase = 0; correctPhase(period) }

        phase += 1f / period
        framesSinceFire++
        var fire = false
        if (phase >= 1f) {
            phase -= 1f
            if (framesSinceFire > 0.5f * period) { fire = true; framesSinceFire = 0f }
        }
        if (quietFrames > fps) confidence *= 0.97f
        if (fire) onBeat()
        // Score the beat for the bar counter a few frames later, once its hits have arrived.
        if (pendingScore > 0 && --pendingScore == 0) scoreBeat()
        return fire
    }

    // Value [back] frames ago (fractional; 0 = newest).
    private fun at(a: FloatArray, back: Float): Float {
        if (back < 0f || back > count - 2) return 0f
        val i0 = floor(back).toInt()
        val t = back - i0
        val v0 = a[idx(i0)]
        val v1 = a[idx(i0 + 1)]
        return v0 + (v1 - v0) * t
    }

    private fun idx(back: Int) = ((head - 1 - back) % len + len) % len

    private fun estimateTempo() {
        val w = count
        val o = FloatArray(w) { onset[idx(w - 1 - it)] }   // oldest first
        var mean = 0f
        for (v in o) mean += v
        mean /= w
        var e0 = 0f
        for (i in o.indices) { o[i] -= mean; e0 += o[i] * o[i] }
        e0 /= w
        if (e0 < 1e-9f) { confidence *= 0.8f; return }

        fun acf(lag: Float): Float {
            if (lag >= w - 4) return 0f
            var s = 0f
            var n = 0
            var t = ceil(lag).toInt()
            while (t < w) {
                val x = t - lag
                val i0 = floor(x).toInt()
                val fr = x - i0
                val v = o[i0] + (o[min(i0 + 1, w - 1)] - o[i0]) * fr
                s += o[t] * v
                t++; n++
            }
            return if (n == 0) 0f else s / n
        }

        val steps = ((MAX_BPM - MIN_BPM) / 0.5f).toInt() + 1
        val score = FloatArray(steps)
        var best = 0
        var sum = 0f
        for (i in 0 until steps) {
            val b = MIN_BPM + i * 0.5f
            val lag = 60f * fps / b
            val raw = acf(lag) + 0.5f * acf(2f * lag)
            // Log-normal tempo prior around 120 BPM (Moelants & McKinney 2004: most songs are
            // felt between 100 and 140 BPM).
            val oct = ln(b / 120f) / ln(2f)
            val prior = exp(-0.5f * (oct / 0.65f) * (oct / 0.65f))
            score[i] = raw / e0 * prior
            sum += score[i]
            if (score[i] > score[best]) best = i
        }
        // Parabolic refinement between grid points.
        var bBest = MIN_BPM + best * 0.5f
        if (best in 1 until steps - 1) {
            val a = score[best - 1]; val bb = score[best]; val c = score[best + 1]
            val d = a - 2 * bb + c
            if (d < 0f) bBest += 0.5f * (0.5f * (a - c) / d).coerceIn(-0.5f, 0.5f)
        }
        val conf = ((score[best] - sum / steps) / 1.5f).coerceIn(0f, 1f)

        when {
            confidence < 0.08f || abs(bBest - bpm) < 3f -> { bpm += (bBest - bpm) * (if (confidence < 0.08f) 1f else 0.4f); candidateHits = 0 }
            abs(bBest - candidate) < 3f -> if (++candidateHits >= 2) { bpm = bBest; candidateHits = 0 }
            else -> { candidate = bBest; candidateHits = 1 }
        }
        confidence += (conf - confidence) * 0.35f
    }

    private fun correctPhase(period: Float) {
        val k = min(8, ((count - 2) / period).toInt() - 1)
        if (k < 2) return
        var bestPhi = 0f
        var bestS = -1f
        var phi = 0f
        while (phi < period) {
            var s = 0f
            for (j in 0 until k) {
                val back = phi + j * period
                s += at(low, back) + 0.35f * at(onset, back)
            }
            if (s > bestS) { bestS = s; bestPhi = phi }
            phi += 0.5f
        }
        if (bestS <= 0f) return
        var d = bestPhi / period - phase
        d -= floor(d + 0.5f)                 // wrap to -0.5..0.5
        phase += 0.2f * d
        if (phase < 0f) phase += 1f
    }

    private var pendingScore = 0
    private var scoredBeat = 0

    private fun onBeat() {
        beatCount++
        beatInBar = ((beatCount - downIdx) % 4 + 4) % 4
        pendingScore = 4
        scoredBeat = beatCount
    }

    /** Hits from 2 frames before to 3 frames after the beat count towards its bar position. */
    private fun scoreBeat() {
        var bassS = 0f; var snS = 0f; var allS = 0f; var hiS = 0f
        for (b in 0..6) {
            bassS = max(bassS, at(bass, b.toFloat()))
            snS = max(snS, at(snare, b.toFloat()))
            allS = max(allS, at(onset, b.toFloat()))
            hiS = max(hiS, at(high, b.toFloat()))
        }
        // Bar 1 usually brings a new bass note, a crash or a chord change, and no snare.
        val i = scoredBeat % 4
        for (b in 0..3) barAcc[b] *= 0.985f
        barAcc[i] += bassS + 0.8f * hiS + 0.3f * allS - 0.8f * snS
        var best = 0
        for (b in 1..3) if (barAcc[b] > barAcc[best]) best = b
        if (best != downIdx && barAcc[best] > barAcc[downIdx] + 0.1f * abs(barAcc[downIdx]) + 0.2f) {
            downIdx = best
            beatInBar = ((beatCount - downIdx) % 4 + 4) % 4
        }
    }
}
