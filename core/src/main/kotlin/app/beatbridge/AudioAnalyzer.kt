package app.beatbridge

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One analysed slice of audio, in the same shape WLED's AudioReactive usermod uses:
 * 16 GEQ bands (0..254), a raw and a smoothed volume (0..255), a beat flag and the
 * dominant frequency.
 */
class AudioFrame(
    val timeNanos: Long,
    val bands: IntArray,          // 16 values, 0..254
    val volumeRaw: Float,         // 0..255
    val volumeSmooth: Float,      // 0..255
    val beat: Boolean,
    val majorPeakHz: Float,
    val peakMagnitude: Float,     // 0..~1000, WLED effects divide by 4/8/16
    val bass: Float,              // 0..1 convenience values for the phone-side effects
    val mid: Float,
    val high: Float,
    /** Drum hits on this frame, 0 = none, else strength 0.1..1 (kick 40–150 Hz, snare/clap 1.5–5 kHz, hi-hat 7–15 kHz). */
    val kick: Float = 0f,
    val snare: Float = 0f,
    val hat: Float = 0f,
    /** Tempo from [BeatTracker]; trust it only when [tempoConfidence] ≥ [BeatTracker.CONFIDENT]. */
    val bpm: Float = 0f,
    val tempoConfidence: Float = 0f,
    /** 0..1 fraction of the current beat that has passed. */
    val beatPhase: Float = 0f,
    /** 0..3 beat within the bar; [downbeat] is true on the frame beat 1 lands. */
    val beatInBar: Int = 0,
    val downbeat: Boolean = false,
    /**
     * LedFx-style mel spectrum: [AudioAnalyzer.MEL_BANDS] bands from 30 Hz to 16 kHz, each 0..1 against its
     * own recent loudest (fast attack ~5 ms, release ~70 ms). Empty on frames from old code paths.
     */
    val mel: FloatArray = EMPTY,
    /** 12 pitch classes (C, C#, … B), 0..1 with the loudest at 1, smoothed ~0.2 s. Empty when unknown. */
    val chroma: FloatArray = EMPTY,
    /** Loudest pitch class right now (0 = C … 11 = B), or -1. */
    val pitchClass: Int = -1,
    /** Pitch class that has dominated the last ~8 s (the song's rough key centre), or -1. */
    val keyClass: Int = -1,
    /** 0..1 spectral brightness (centroid, 300 Hz → 5 kHz on a log scale): rises in filter sweeps and build-ups. */
    val brightness: Float = 0.5f,
    /** 0..1 spectral flatness over 100 Hz–8 kHz (geometric / arithmetic mean of the magnitudes): ~0.85 white noise, near 0 a pure tone. */
    val flatness: Float = 0f,
    /** Broadband transient on this frame (all-band log flux): 0 = none, else strength 0.1..1. Drums, gunshots, crashes, impacts. */
    val impact: Float = 0f,
    /** 0..1: how far the major peak stands above its ±12-bin neighbourhood (0 = 6 dB or less, 1 = 30 dB or more). */
    val peakTonality: Float = 0f,
    /** Raw RMS level of the newest hop in dBFS (no auto-gain), for decay and loudness measurements. */
    val levelDb: Float = -120f,
    /** 0..1 share of the spectrum's energy below 250 Hz. */
    val lowShare: Float = 0f,
    /** Raw level of 2–10 kHz in dBFS (no auto-gain): cracks, shots and hiss stand out here over rumble. */
    val highDb: Float = -120f,
    /** Strongest peak in 40–700 Hz (engines, hums) and its tonality 0..1 (same scale as [peakTonality]). */
    val lowPeakHz: Float = 0f,
    val lowPeakTonality: Float = 0f,
    /** Strongest peak in 450–2000 Hz (sirens, alarms, whistles) and its tonality 0..1. */
    val midPeakHz: Float = 0f,
    val midPeakTonality: Float = 0f,
) {
    companion object {
        val EMPTY = FloatArray(0)
        val NOTE_NAMES = arrayOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")
        val SILENT = AudioFrame(0, IntArray(16), 0f, 0f, false, 1f, 0f, 0f, 0f, 0f)
    }
}

/**
 * Turns mono PCM into [AudioFrame]s. Feed any number of samples with [process]; a frame is
 * produced every [hopSize] samples from an FFT over the last [fftSize] samples.
 *
 * Band edges match WLED's default GEQ mapping (audio_reactive.h, fftCalc[0..15]), so the
 * built-in sound reactive effects behave as they do with a microphone on the ESP32.
 */
class AudioAnalyzer(
    val sampleRate: Int,
    val fftSize: Int = 2048,
    val hopSize: Int = 1024,
) {
    companion object {
        const val NUM_BANDS = 16
        /** WLED GEQ channel edges in Hz (16 bands, 17 edges). */
        val BAND_EDGES_HZ = floatArrayOf(
            43f, 86f, 129f, 216f, 301f, 430f, 560f, 818f, 1120f,
            1421f, 1895f, 2412f, 3015f, 3704f, 4479f, 7106f, 9259f,
        )
        private const val SILENCE_DB = -75f
        /** Number of mel bands in [AudioFrame.mel]. */
        const val MEL_BANDS = 32
    }

    /** 0..1; higher = more reactive (less dynamic range needed to light up). */
    @Volatile var sensitivity = 0.5f

    // Per-frame constants were tuned at a 1024-sample hop; scale them so any hop behaves the same in time.
    private val hk = hopSize / 1024f
    /** Loudness is measured over ~21 ms whatever the hop, so levels and dips mean the same at any hop. */
    private val rmsWindow = maxOf(hopSize, (0.0213f * sampleRate).roundToInt()).coerceAtMost(fftSize)
    private val volAttack = 0.4f.pow(hk)
    private val volRelease = 0.85f.pow(hk)
    private val bandRelease = 0.85f.pow(hk)
    private val brightAlpha = 1f - 0.85f.pow(hk)
    private val peakKeep = 0.995f.pow(hk)

    private val window = FloatArray(fftSize) { (0.5 - 0.5 * cos(2 * PI * it / (fftSize - 1))).toFloat() }
    private val windowSum = window.sum()
    private val ring = FloatArray(fftSize)
    private var ringPos = 0
    private var sinceHop = 0
    private var filled = 0

    private val re = FloatArray(fftSize)
    private val im = FloatArray(fftSize)
    private val mag = FloatArray(fftSize / 2)
    private val prevMag = FloatArray(fftSize / 2)
    private val binHz = sampleRate.toFloat() / fftSize

    private val bandLo = IntArray(NUM_BANDS)
    private val bandHi = IntArray(NUM_BANDS)
    private val bandTiltDb = FloatArray(NUM_BANDS)
    private val smoothBands = FloatArray(NUM_BANDS)

    private var bandPeakDb = -40f
    private var volPeakDb = -30f
    private var volSmooth = 0f

    // Beat detection: spectral flux in the bass range against its recent history.
    private val fluxHistory = FloatArray((43f / hk).roundToInt().coerceAtLeast(8))
    private var fluxPos = 0
    private var lastBeatNanos = 0L
    private var bassLoBin = 0
    private var bassHiBin = 0

    // Drum onsets and the beat clock.
    private val logMag = FloatArray(fftSize / 2)
    private val prevLog = FloatArray(fftSize / 2)
    private val kickCh = OnsetChannel(1.5f, 150_000_000L, 0.15f, hk)
    private val snareCh = OnsetChannel(1.6f, 120_000_000L, 0.3f, hk)
    private val hatCh = OnsetChannel(1.4f, 60_000_000L, 0.12f, hk)
    private val impactCh = OnsetChannel(1.5f, 70_000_000L, 0.15f, hk)
    private val tracker = BeatTracker(sampleRate.toFloat() / hopSize)
    private var brightSmooth = 0.5f
    private var rawBeatCount = 0
    private fun bin(hz: Float) = (hz / binHz).toInt().coerceIn(1, fftSize / 2 - 1)
    private val allLo = bin(30f); private val allHi = bin(10000f)
    private val kickLo = bin(40f); private val kickHi = bin(150f)
    private val snLo = bin(1500f); private val snHi = bin(5000f)
    private val hatLo = bin(7000f); private val hatHi = bin(15000f)
    private val flatLo = bin(100f); private val flatHi = bin(8000f)
    private val lowEdge = bin(250f)
    private val hiDbLo = bin(2000f); private val hiDbHi = bin(10000f)
    private val lowPkLo = bin(40f); private val lowPkHi = bin(700f)
    private val midPkLo = bin(450f); private val midPkHi = bin(2000f)

    // Normalised bass/mid/high for the phone-side effects.
    private var bassPeak = 1e-6f
    private var midPeak = 1e-6f
    private var highPeak = 1e-6f

    // ---- mel bands and chroma ----------------------------------------------------------------
    private val melLo = IntArray(MEL_BANDS)
    private val melHi = IntArray(MEL_BANDS)
    private val melW = FloatArray(fftSize / 2 * 2)          // triangular weights, packed per band
    private val melOff = IntArray(MEL_BANDS)
    private val melPeak = FloatArray(MEL_BANDS) { 1e-4f }
    private val melNow = FloatArray(MEL_BANDS)
    private var melGlobal = 1e-4f
    private val melAttack: Float
    private val melRelease: Float
    private val melPeakKeep: Float
    private val chromaOf = IntArray(fftSize / 2) { -1 }
    private val chromaRaw = FloatArray(12)
    private val chromaNow = FloatArray(12)
    private val chromaSlow = FloatArray(12)
    private val chromaAlpha: Float
    private val chromaSlowAlpha: Float

    init {
        val dt = hopSize.toFloat() / sampleRate
        melAttack = 1f - exp(-dt / 0.005f)
        melRelease = 1f - exp(-dt / 0.07f)
        melPeakKeep = exp(-dt / 6f)                          // the reference forgets over ~6 s
        chromaAlpha = 1f - exp(-dt / 0.2f)
        chromaSlowAlpha = 1f - exp(-dt / 8f)
        fun toMel(f: Float) = 2595f * log10(1f + f / 700f)
        fun fromMel(m: Float) = 700f * (10f.pow(m / 2595f) - 1f)
        val mLo = toMel(30f); val mHi = toMel(min(16000f, sampleRate / 2f - binHz))
        var off = 0
        for (b in 0 until MEL_BANDS) {
            val f0 = fromMel(mLo + (mHi - mLo) * b / (MEL_BANDS + 1))
            val f1 = fromMel(mLo + (mHi - mLo) * (b + 1) / (MEL_BANDS + 1))
            val f2 = fromMel(mLo + (mHi - mLo) * (b + 2) / (MEL_BANDS + 1))
            var lo = (f0 / binHz).toInt().coerceIn(1, fftSize / 2 - 2)
            var hi = ceil(f2 / binHz).toInt().coerceIn(lo + 1, fftSize / 2 - 1)
            val c = f1 / binHz
            if (hi - lo < 2) { lo = (c.toInt()).coerceIn(1, fftSize / 2 - 2); hi = lo + 1 }
            melLo[b] = lo; melHi[b] = hi; melOff[b] = off
            for (k in lo..hi) {
                val w = if (k <= c) (k - f0 / binHz) / max(c - f0 / binHz, 1e-3f) else (f2 / binHz - k) / max(f2 / binHz - c, 1e-3f)
                melW[off + k - lo] = w.coerceIn(0.15f, 1f)
            }
            off += hi - lo + 1
        }
        // Chroma from 200 Hz–5 kHz, where a bin is narrower than a semitone-ish.
        for (k in bin(200f)..bin(5000f)) {
            val f = k * binHz
            val midi = 69f + 12f * log2(f / 440f)
            chromaOf[k] = ((midi.roundToInt() % 12) + 12) % 12
        }
        for (b in 0 until NUM_BANDS) {
            // A bin belongs to the band its centre frequency falls in: [lo, hi).
            val lo = ceil(BAND_EDGES_HZ[b] / binHz).toInt().coerceIn(1, fftSize / 2 - 1)
            val hi = ceil(BAND_EDGES_HZ[b + 1] / binHz).toInt().coerceIn(lo + 1, fftSize / 2)
            bandLo[b] = lo
            bandHi[b] = hi
            // Music falls off roughly 3 dB/octave (pink); tilt it flat around 1 kHz.
            val centre = sqrt(BAND_EDGES_HZ[b] * BAND_EDGES_HZ[b + 1])
            bandTiltDb[b] = 3f * log2(centre / 1000f)
        }
        bassLoBin = (40f / binHz).toInt().coerceAtLeast(1)
        bassHiBin = (200f / binHz).toInt().coerceAtLeast(bassLoBin + 1)
    }

    /**
     * Push [count] samples (range -1..1) starting at [offset]. [onFrame] is called for every
     * completed hop. [timeNanos] is the capture time of the last sample in the block.
     */
    fun process(samples: FloatArray, offset: Int, count: Int, timeNanos: Long, onFrame: (AudioFrame) -> Unit) {
        for (i in 0 until count) {
            ring[ringPos] = samples[offset + i]
            ringPos = (ringPos + 1) % fftSize
            if (filled < fftSize) filled++
            sinceHop++
            if (sinceHop >= hopSize && filled >= fftSize) {
                sinceHop = 0
                val lagNanos = ((count - 1 - i).toLong() * 1_000_000_000L) / sampleRate
                onFrame(analyse(timeNanos - lagNanos))
            }
        }
    }

    private fun analyse(timeNanos: Long): AudioFrame {
        // Copy the ring (oldest first), window, and measure RMS of the newest hop.
        var sumSq = 0.0
        for (i in 0 until fftSize) {
            val s = ring[(ringPos + i) % fftSize]
            re[i] = s * window[i]
            im[i] = 0f
            if (i >= fftSize - rmsWindow) sumSq += (s * s).toDouble()
        }
        fft(re, im)
        val scale = 2f / windowSum
        for (k in 0 until fftSize / 2) {
            mag[k] = sqrt(re[k] * re[k] + im[k] * im[k]) * scale
        }

        val rms = sqrt(sumSq / rmsWindow).toFloat()
        val rmsDb = toDb(rms)
        val silent = rmsDb < SILENCE_DB

        // ---- Volume (0..255), auto-gain against a slowly decaying peak -------------------
        volPeakDb = max(volPeakDb - 0.04f * hk, max(rmsDb, -45f))
        val volRange = 40f - 15f * sensitivity
        var vol = ((rmsDb - (volPeakDb - volRange)) / volRange).coerceIn(0f, 1f)
        vol = vol.pow(1.6f)
        if (silent) vol = 0f
        val volumeRaw = vol * 255f
        volSmooth = if (volumeRaw > volSmooth) volSmooth * volAttack + volumeRaw * (1 - volAttack) else volSmooth * volRelease + volumeRaw * (1 - volRelease)

        // ---- 16 GEQ bands -----------------------------------------------------------------
        val bandDb = FloatArray(NUM_BANDS)
        var frameMaxDb = -200f
        for (b in 0 until NUM_BANDS) {
            var p = 0f
            for (k in bandLo[b] until bandHi[b]) p += mag[k] * mag[k]
            val r = sqrt(p / (bandHi[b] - bandLo[b]))
            bandDb[b] = toDb(r) + bandTiltDb[b]
            frameMaxDb = max(frameMaxDb, bandDb[b])
        }
        bandPeakDb = max(bandPeakDb - 0.05f * hk, max(frameMaxDb, -55f))
        val range = 45f - 20f * sensitivity
        val gamma = 2.2f - 1.0f * sensitivity
        val bands = IntArray(NUM_BANDS)
        for (b in 0 until NUM_BANDS) {
            var v = ((bandDb[b] - (bandPeakDb - range)) / range).coerceIn(0f, 1f).pow(gamma)
            if (silent) v = 0f
            // WLED-like response: fast attack, ~0.85 decay per frame.
            smoothBands[b] = if (v > smoothBands[b]) v else smoothBands[b] * bandRelease + v * (1 - bandRelease)
            bands[b] = (smoothBands[b] * 254f + 0.5f).toInt().coerceIn(0, 254)
        }

        // ---- Major peak frequency (parabolic interpolation) ------------------------------
        val loK = (60f / binHz).toInt().coerceAtLeast(1)
        val hiK = min((10000f / binHz).toInt(), fftSize / 2 - 2)
        var pk = loK
        for (k in loK..hiK) if (mag[k] > mag[pk]) pk = k
        val a = mag[pk - 1]; val bb = mag[pk]; val c = mag[pk + 1]
        val denom = a - 2 * bb + c
        val delta = if (denom != 0f) (0.5f * (a - c) / denom).coerceIn(-0.5f, 0.5f) else 0f
        val majorPeakHz = if (silent) 1f else ((pk + delta) * binHz)
        val peakNorm = ((toDb(bb) - (bandPeakDb - range)) / range).coerceIn(0f, 1f)
        val peakMagnitude = if (silent) 0f else peakNorm * peakNorm * 1000f

        // ---- Beat: bass spectral flux above mean + 1.5 sd, at most every 250 ms ------------
        var flux = 0f
        for (k in bassLoBin..bassHiBin) {
            val d = mag[k] - prevMag[k]
            if (d > 0) flux += d
        }
        System.arraycopy(mag, 0, prevMag, 0, mag.size)
        var mean = 0f
        for (f in fluxHistory) mean += f
        mean /= fluxHistory.size
        var varSum = 0f
        for (f in fluxHistory) varSum += (f - mean) * (f - mean)
        val sd = sqrt(varSum / fluxHistory.size)
        fluxHistory[fluxPos] = flux
        fluxPos = (fluxPos + 1) % fluxHistory.size
        val threshold = mean + (2.0f - sensitivity) * sd
        val beat = !silent && flux > threshold && flux > 1e-4f &&
            timeNanos - lastBeatNanos > 250_000_000L && vol > 0.15f
        if (beat) { lastBeatNanos = timeNanos; rawBeatCount++ }

        // ---- drums: log-compressed spectral flux per range (Böck & Widmer 2013) ------------
        for (k in 1 until fftSize / 2) logMag[k] = ln(1f + 1000f * mag[k])
        fun logFlux(lo: Int, hi: Int): Float {
            var s = 0f
            for (k in lo..hi) { val d = logMag[k] - prevLog[k]; if (d > 0) s += d }
            return s
        }
        val allFlux = logFlux(allLo, allHi)
        val kickFlux = logFlux(kickLo, kickHi)
        val snareFlux = logFlux(snLo, snHi)
        val hatFlux = logFlux(hatLo, hatHi)
        System.arraycopy(logMag, 0, prevLog, 0, logMag.size)
        val open = !silent && vol > 0.08f
        val kick = kickCh.feed(kickFlux, timeNanos, open)
        val hatHit = hatCh.feed(hatFlux, timeNanos, open)
        // A hi-hat also leaks into the snare range; a snare is only a snare if the mid range
        // jumps at least as much (relative to its own loudest hits) as the top range does.
        var snare = snareCh.feed(snareFlux, timeNanos, open)
        if (snare > 0f && snare < 0.8f * hatCh.relative(hatFlux)) snare = 0f
        val hat = if (snare > 0f) 0f else hatHit                 // a snare's sizzle is not a hi-hat
        val impact = impactCh.feed(allFlux, timeNanos, open)

        // ---- texture: flatness, tonality of the major peak, low-frequency share -------------
        var lnSum = 0.0; var linSum = 0.0
        for (k in flatLo..flatHi) { lnSum += ln(mag[k] + 1e-9f); linSum += mag[k] }
        val nFlat = flatHi - flatLo + 1
        val flatness = if (silent || linSum < 1e-9) 0f
            else (kotlin.math.exp(lnSum / nFlat) / (linSum / nFlat)).toFloat().coerceIn(0f, 1f)
        val peakTonality = if (silent) 0f else tonality(pk)
        val lowPk = peakIn(lowPkLo, lowPkHi); val midPk = peakIn(midPkLo, midPkHi)
        var lowE = 0f; var allE = 0f
        for (k in 1 until fftSize / 2) { val e = mag[k] * mag[k]; allE += e; if (k < lowEdge) lowE += e }
        val lowShare = if (allE > 1e-12f) (lowE / allE).coerceIn(0f, 1f) else 0f
        var hiE = 0f
        for (k in hiDbLo..hiDbHi) hiE += mag[k] * mag[k]
        val highDb = max(toDb(sqrt(hiE)), -120f)

        // ---- tempo, beat clock and bars ---------------------------------------------------
        val tick = tracker.push(allFlux, kickFlux, snareFlux, hatFlux, flux, open)
        val locked = tracker.confident
        val outBeat = if (locked) tick else beat
        val beatInBar = if (locked) tracker.beatInBar else rawBeatCount % 4

        // ---- mel spectrum (LedFx-style) and chroma ------------------------------------------
        val mel = FloatArray(MEL_BANDS)
        var frameMel = 0f
        for (b in 0 until MEL_BANDS) {
            var p = 0f
            val lo = melLo[b]; val off = melOff[b]
            for (k in lo..melHi[b]) { val m = mag[k]; p += m * m * melW[off + k - lo] }
            val v = sqrt(p)
            melPeak[b] = max(melPeak[b] * melPeakKeep, v)
            frameMel = max(frameMel, v)
            // Against its own loudest, but never more than 12 dB below the loudest band: quiet
            // bands must not light up on noise.
            val ref = max(melPeak[b], melGlobal * 0.25f)
            val x = if (silent) 0f else (v / ref).coerceIn(0f, 1f)
            val target = x * x * (3 - 2 * x)
            melNow[b] += (target - melNow[b]) * (if (target > melNow[b]) melAttack else melRelease)
            mel[b] = melNow[b]
        }
        melGlobal = max(melGlobal * melPeakKeep, frameMel)
        chromaRaw.fill(0f)
        for (k in chromaOf.indices) { val c = chromaOf[k]; if (c >= 0) chromaRaw[c] += mag[k] * mag[k] }
        var cMax = 1e-12f
        for (c in 0 until 12) cMax = max(cMax, chromaRaw[c])
        val chroma = FloatArray(12)
        var pitch = -1; var pitchV = 0f; var key = -1; var keyV = 0f
        for (c in 0 until 12) {
            val x = if (silent) 0f else chromaRaw[c] / cMax
            chromaNow[c] += (x - chromaNow[c]) * chromaAlpha
            if (!silent) chromaSlow[c] += (x - chromaSlow[c]) * chromaSlowAlpha
            chroma[c] = chromaNow[c]
            if (chromaNow[c] > pitchV) { pitchV = chromaNow[c]; pitch = c }
            if (chromaSlow[c] > keyV) { keyV = chromaSlow[c]; key = c }
        }
        var cm = 1e-6f
        for (c in 0 until 12) cm = max(cm, chroma[c])
        for (c in 0 until 12) chroma[c] /= cm

        // ---- brightness: spectral centroid ---------------------------------------------------
        var wSum = 0f; var mSum = 0f
        for (k in bin(100f)..bin(12000f)) { wSum += mag[k] * k; mSum += mag[k] }
        if (mSum > 1e-7f && !silent) {
            val centroidHz = wSum / mSum * binHz
            val b = (ln(centroidHz.coerceIn(300f, 5000f) / 300f) / ln(5000f / 300f))
            brightSmooth += (b - brightSmooth) * brightAlpha
        }

        // ---- bass / mid / high, each 0..1 against its own decaying peak ----------------
        fun range(lo: Int, hi: Int): Float { var s = 0f; for (b in lo..hi) s += smoothBands[b]; return s / (hi - lo + 1) }
        val bassRaw = range(0, 3); val midRaw = range(4, 10); val highRaw = range(11, 15)
        bassPeak = max(bassPeak * peakKeep, max(bassRaw, 0.2f))
        midPeak = max(midPeak * peakKeep, max(midRaw, 0.2f))
        highPeak = max(highPeak * peakKeep, max(highRaw, 0.2f))

        return AudioFrame(
            timeNanos = timeNanos,
            bands = bands,
            volumeRaw = volumeRaw,
            volumeSmooth = volSmooth,
            beat = outBeat,
            majorPeakHz = majorPeakHz,
            peakMagnitude = peakMagnitude,
            bass = (bassRaw / bassPeak).coerceIn(0f, 1f),
            mid = (midRaw / midPeak).coerceIn(0f, 1f),
            high = (highRaw / highPeak).coerceIn(0f, 1f),
            kick = kick,
            snare = snare,
            hat = hat,
            bpm = tracker.bpm,
            tempoConfidence = tracker.confidence,
            beatPhase = tracker.phase,
            beatInBar = beatInBar,
            downbeat = outBeat && beatInBar == 0,
            brightness = brightSmooth,
            mel = mel,
            chroma = chroma,
            pitchClass = if (silent) -1 else pitch,
            keyClass = if (keyV > 0.05f) key else -1,
            flatness = flatness,
            impact = impact,
            peakTonality = peakTonality,
            levelDb = max(rmsDb, -120f),
            lowShare = lowShare,
            highDb = if (silent) -120f else highDb,
            lowPeakHz = if (silent) 0f else fracBin(lowPk) * binHz,
            lowPeakTonality = if (silent) 0f else tonality(lowPk),
            midPeakHz = if (silent) 0f else fracBin(midPk) * binHz,
            midPeakTonality = if (silent) 0f else tonality(midPk),
        )
    }

    private fun toDb(x: Float): Float = 20f * log10(x + 1e-9f)

    /** Bin of the strongest magnitude in [lo]..[hi]. */
    private fun peakIn(lo: Int, hi: Int): Int { var p = lo; for (k in lo..hi) if (mag[k] > mag[p]) p = k; return p }

    /** [pk] refined by a parabola through the log magnitudes of it and its neighbours. */
    private fun fracBin(pk: Int): Float {
        if (pk < 1 || pk >= fftSize / 2 - 1) return pk.toFloat()
        val a = ln(mag[pk - 1] + 1e-9f); val b = ln(mag[pk] + 1e-9f); val c = ln(mag[pk + 1] + 1e-9f)
        val d = a - 2 * b + c
        return pk + if (d < 0f) (0.5f * (a - c) / d).coerceIn(-0.5f, 0.5f) else 0f
    }

    /** 0..1: how far bin [pk] stands above the mean of its ±12-bin neighbourhood (6 dB → 0, 30 dB → 1). */
    private fun tonality(pk: Int): Float {
        var nb = 0f; var n = 0
        for (k in max(1, pk - 12)..min(fftSize / 2 - 1, pk + 12)) {
            if (k in pk - 2..pk + 2) continue
            nb += mag[k]; n++
        }
        if (n == 0) return 0f
        return ((toDb(mag[pk]) - toDb(nb / n) - 6f) / 24f).coerceIn(0f, 1f)
    }
}

/**
 * Adaptive onset picker for one frequency range: a hit is a rising flux value above the mean
 * plus [k] standard deviations of the last ~0.5 s, at most once per [minGapNanos].
 */
private class OnsetChannel(private val k: Float, private val minGapNanos: Long, private val minRel: Float, hk: Float = 1f) {
    private val hist = FloatArray((24f / hk).roundToInt().coerceAtLeast(8))
    private val longKeep = 0.99995f.pow(hk)
    private val keep = 0.998f.pow(hk)
    private var pos = 0
    private var filled = 0
    private var last = Long.MIN_VALUE / 2
    private var peak = 1e-6f
    private var longPeak = 1e-6f
    private var prev = 0f

    fun feed(flux: Float, t: Long, open: Boolean): Float {
        var mean = 0f
        for (v in hist) mean += v
        mean /= hist.size
        var sq = 0f
        for (v in hist) sq += (v - mean) * (v - mean)
        val sd = sqrt(sq / hist.size)
        hist[pos] = flux; pos = (pos + 1) % hist.size
        if (filled < hist.size) filled++
        // The reference decays so quieter songs still register, but never below a third of the
        // loudest hit of the last few minutes: after a drum has been absent for a while, leakage
        // from other drums must not suddenly count as hits.
        longPeak = max(longPeak * longKeep, flux)
        peak = max(max(peak * keep, flux), longPeak * 0.33f)
        val hit = open && filled == hist.size && flux > mean + k * sd && flux >= prev &&
            flux > peak * minRel && t - last > minGapNanos
        prev = flux
        if (!hit) return 0f
        last = t
        return (flux / peak).coerceIn(0.1f, 1f)
    }

    /** [flux] relative to this range's recent loudest hit. */
    fun relative(flux: Float) = (flux / peak).coerceIn(0f, 1f)
}

/** In-place iterative radix-2 complex FFT. Size must be a power of two. */
internal fun fft(re: FloatArray, im: FloatArray) {
    val n = re.size
    var j = 0
    for (i in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
        j = j xor bit
        if (i < j) {
            var t = re[i]; re[i] = re[j]; re[j] = t
            t = im[i]; im[i] = im[j]; im[j] = t
        }
    }
    var len = 2
    while (len <= n) {
        val ang = -2.0 * PI / len
        val wr = cos(ang).toFloat(); val wi = sin(ang).toFloat()
        var i = 0
        while (i < n) {
            var cr = 1f; var ci = 0f
            for (k in 0 until len / 2) {
                val ar = re[i + k + len / 2]; val ai = im[i + k + len / 2]
                val tr = ar * cr - ai * ci; val ti = ar * ci + ai * cr
                re[i + k + len / 2] = re[i + k] - tr; im[i + k + len / 2] = im[i + k] - ti
                re[i + k] += tr; im[i + k] += ti
                val ncr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = ncr
            }
            i += len
        }
        len = len shl 1
    }
}
