package app.beatbridge

import kotlin.math.abs
import org.junit.Assert.fail
import org.junit.Test

class CalibrationTest {
    private val rate = 48000
    private fun assertTrue(cond: Boolean, msg: String = "") { if (!cond) fail(msg) }
    private fun <T : Any> assertNotNull(x: T?, msg: String = "expected a value"): T = x ?: run { fail(msg); throw AssertionError() }
    private fun assertNull(x: Any?, msg: String = "expected null") { if (x != null) fail(msg) }

    /**
     * What the microphone records when the test signal plays [delayMs] after recording starts:
     * a small speaker (high-passed, [gain]), a room (three echoes), background noise and
     * optionally music underneath.
     */
    private fun room(delayMs: Int, gain: Float, noise: Float, music: Float = 0f, seed: Long = 7): FloatArray {
        val sig = Calibration.testSignal(rate)
        val rec = FloatArray((sig.recordMs + 200) * rate / 1000)
        val rnd = java.util.Random(seed)
        // Brown-ish room noise plus a 50 Hz hum.
        var brown = 0f
        for (i in rec.indices) {
            brown = brown * 0.98f + (rnd.nextFloat() - 0.5f) * 0.2f
            rec[i] += noise * (brown + 0.3f * (rnd.nextFloat() - 0.5f) + 0.5f * kotlin.math.sin(2 * Math.PI * 50 * i / rate).toFloat())
        }
        if (music > 0f) {
            val (s, _) = Synth.house(124f, rec.size.toFloat() / rate + 0.1f, rate)
            for (i in rec.indices) rec[i] += music * s.out[i]
        }
        val start = delayMs * rate / 1000
        var prev = 0f; var hp = 0f
        for (i in sig.samples.indices) {
            // One-pole high-pass at ~400 Hz: a phone speaker has no bass.
            val x = sig.samples[i]
            hp = 0.95f * (hp + x - prev); prev = x
            for ((echoMs, eg) in listOf(0 to 1f, 13 to 0.45f, 29 to 0.3f, 47 to 0.18f)) {
                val j = start + i + echoMs * rate / 1000
                if (j < rec.size) rec[j] += gain * eg * hp
            }
        }
        return rec
    }

    @Test fun findsTheClicksAtTheRightDelay() {
        val sig = Calibration.testSignal(rate)
        for (delay in listOf(12, 85, 180, 255, 410, 640, 930)) {
            val got = assertNotNull(Calibration.locate(room(delay, 0.3f, 0.004f), sig), "delay $delay")
            val ms = got.offsetSamples * 1000 / rate
            assertTrue(abs(ms - delay) <= 2, "delay $delay measured $ms")
            assertTrue(got.reliable, "delay $delay: matched ${got.matched}, clarity ${got.clarity}")
        }
    }

    @Test fun worksWithMusicPlayingAndAQuietEarbud() {
        val sig = Calibration.testSignal(rate)
        // Music still playing in the background.
        val m = assertNotNull(Calibration.locate(room(220, 0.3f, 0.003f, music = 0.15f), sig))
        assertTrue(abs(m.offsetSamples * 1000 / rate - 220) <= 2, "with music: ${m.offsetSamples * 1000 / rate}")
        // An earbud held to the microphone: much quieter, but close.
        val e = assertNotNull(Calibration.locate(room(310, 0.03f, 0.002f), sig))
        assertTrue(abs(e.offsetSamples * 1000 / rate - 310) <= 2, "earbud: ${e.offsetSamples * 1000 / rate}")
        assertTrue(e.reliable)
    }

    @Test fun doesNotInventClicks() {
        val sig = Calibration.testSignal(rate)
        // Noise and music only: nothing reliable to find.
        for (seed in 1L..4L) {
            val got = Calibration.locate(room(0, 0f, 0.01f, music = 0.4f, seed = seed), sig)
            assertTrue(got == null || !got.reliable, "seed $seed: matched ${got?.matched}, clarity ${got?.clarity}")
        }
        assertNull(Calibration.locate(FloatArray(rate * 4), sig))
    }

    @Test fun delayLeavesRoomForThePipeline() {
        assertTrue(Calibration.delayFor(5) == 0)
        assertTrue(Calibration.delayFor(215) == 200)
        assertTrue(Calibration.delayFor(5000) == 600)
    }

    private fun music(seconds: Float, gain: Float, noise: Float): FloatArray {
        val (s, _) = Synth.house(122f, seconds, rate)
        val rnd = java.util.Random(3)
        return FloatArray(s.out.size) { gain * s.out[it] + noise * (rnd.nextFloat() - 0.5f) }
    }

    @Test fun tunesSensitivityToTheRoom() {
        val clean = Calibration.tuneSensitivity(music(10f, 0.3f, 0.002f), rate)
        assertNull(clean.problem, "clean: ${clean.problem}")
        assertTrue(clean.contrast >= 0.4f, "clean contrast ${clean.contrast}")
        assertTrue(clean.sensitivity in 0.15f..0.95f)
        // A noisy room: the floor eats the light's range, so it needs more sensitivity, not less.
        val noisy = Calibration.tuneSensitivity(music(10f, 0.3f, 0.12f), rate)
        assertTrue(noisy.sensitivity >= clean.sensitivity, "noisy ${noisy.sensitivity} vs clean ${clean.sensitivity}")
        println("tuning: clean s=${clean.sensitivity} contrast=${clean.contrast} bpm=${clean.bpm}; " +
            "noisy s=${noisy.sensitivity} contrast=${noisy.contrast}")
    }

    @Test fun saysWhenItIsTooQuiet() {
        val quiet = Calibration.tuneSensitivity(music(8f, 0.0002f, 0f), rate)
        assertNotNull(quiet.problem)
        assertNotNull(Calibration.tuneSensitivity(FloatArray(rate), rate).problem)
    }
}
