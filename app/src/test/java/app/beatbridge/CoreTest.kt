package app.beatbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

class CoreTest {
    private val rate = 48000

    private fun frames(analyzer: AudioAnalyzer, signal: (Int) -> Float, seconds: Float): List<AudioFrame> {
        val out = ArrayList<AudioFrame>()
        val n = (rate * seconds).toInt()
        val block = FloatArray(512)
        var i = 0
        while (i < n) {
            val c = minOf(512, n - i)
            for (k in 0 until c) block[k] = signal(i + k)
            i += c
            analyzer.process(block, 0, c, i * 1_000_000_000L / rate) { out += it }
        }
        return out
    }

    private fun sine(hz: Float, amp: Float = 0.5f): (Int) -> Float = { amp * sin(2 * PI * hz * it / rate).toFloat() }

    @Test fun syncPacketMatchesWledV2Layout() {
        val bands = IntArray(16) { it * 10 }
        val f = AudioFrame(0, bands, 123.5f, 77.25f, true, 1000f, 512f, 0f, 0f, 0f)
        val p = WledProtocol.syncPacket(f, true)
        assertEquals(44, p.size)
        assertEquals("00002", String(p, 0, 5, Charsets.US_ASCII))
        assertEquals(0, p[5].toInt())
        assertEquals(0, p[6].toInt()); assertEquals(0, p[7].toInt())
        val bb = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(123.5f, bb.getFloat(8), 0f)
        assertEquals(77.25f, bb.getFloat(12), 0f)
        assertEquals(1, p[16].toInt())
        assertEquals(0, p[17].toInt())
        for (i in 0 until 16) assertEquals(i * 10, p[18 + i].toInt() and 0xFF)
        assertEquals(0, p[34].toInt()); assertEquals(0, p[35].toInt())
        assertEquals(512f, bb.getFloat(36), 0f)
        assertEquals(1000f, bb.getFloat(40), 0f)
    }

    @Test fun ddpSplitsLongStripsAndPushesOnLast() {
        val pixels = 1000
        val rgb = ByteArray(pixels * 3) { (it % 251).toByte() }
        val packets = WledProtocol.ddpPackets(rgb, pixels, 7)
        assertEquals(3, packets.size)                        // 480 + 480 + 40
        var offset = 0
        packets.forEachIndexed { idx, p ->
            val last = idx == packets.size - 1
            assertEquals(if (last) 0x41 else 0x40, p[0].toInt() and 0xFF)
            assertEquals(7, p[1].toInt())
            val off = ByteBuffer.wrap(p, 4, 4).order(ByteOrder.BIG_ENDIAN).int
            val len = ((p[8].toInt() and 0xFF) shl 8) or (p[9].toInt() and 0xFF)
            assertEquals(offset, off)
            assertEquals(p.size - 10, len)
            for (k in 0 until len) assertEquals(rgb[off + k], p[10 + k])
            offset += len
        }
        assertEquals(pixels * 3, offset)
    }

    @Test fun fftFindsASine() {
        val n = 1024
        val re = FloatArray(n) { sin(2 * PI * 50 * it / n).toFloat() }
        val im = FloatArray(n)
        fft(re, im)
        var best = 1
        for (k in 1 until n / 2) if (abs(re[k]) + abs(im[k]) > abs(re[best]) + abs(im[best])) best = k
        assertEquals(50, best)
    }

    @Test fun toneLightsItsWledBandAndReportsItsFrequency() {
        // Pairs of (tone Hz, expected WLED GEQ channel) using WLED's default band edges.
        val cases = listOf(60f to 0, 100f to 1, 1000f to 7, 2000f to 10, 5000f to 14, 8000f to 15)
        for ((hz, band) in cases) {
            val a = AudioAnalyzer(rate)
            val last = frames(a, sine(hz), 1.5f).last()
            val loudest = last.bands.indices.maxBy { last.bands[it] }
            assertEquals("tone $hz Hz", band, loudest)
            assertTrue("tone $hz Hz peak ${last.majorPeakHz}", abs(last.majorPeakHz - hz) < hz * 0.03f + 5f)
            assertTrue(last.volumeSmooth > 100f)
        }
    }

    @Test fun silenceSendsZeros() {
        val a = AudioAnalyzer(rate)
        frames(a, sine(440f), 1f)
        val last = frames(a, { 0f }, 2f).last()
        assertEquals(0f, last.volumeRaw, 0f)
        assertTrue(last.bands.all { it == 0 })
        assertTrue(!last.beat)
    }

    @Test fun kickDrumAtTwoHzGivesAboutTwoBeatsPerSecond() {
        // 120 BPM: a decaying 55 Hz thump every 0.5 s over quiet hi-hat noise.
        val rnd = java.util.Random(1)
        val signal: (Int) -> Float = { i ->
            val t = (i % (rate / 2)).toFloat() / rate
            val kick = 0.8f * exp(-t * 18f) * sin(2 * PI * 55 * t).toFloat()
            kick + 0.02f * (rnd.nextFloat() - 0.5f)
        }
        val a = AudioAnalyzer(rate)
        val fs = frames(a, signal, 10f)
        val beats = fs.filter { it.timeNanos > 2_000_000_000L }.count { it.beat }   // skip warm-up
        assertTrue("beats in 8 s: $beats", beats in 14..18)
    }

    @Test fun everyEffectRendersEveryPixel() {
        val a = AudioAnalyzer(rate)
        val fs = frames(a, sine(120f), 1f)
        for (e in Effect.entries) for (mirror in listOf(true, false)) for (n in listOf(1, 2, 59, 300)) {
            val r = EffectRenderer(n).apply { effect = e; this.mirror = mirror }
            var rgb = ByteArray(0)
            for (f in fs) rgb = r.render(f, 0.021f)
            assertEquals(n * 3, rgb.size)
        }
        // A loud bass tone must light the Spectrum effect.
        val r = EffectRenderer(60).apply { effect = Effect.SPECTRUM; mirror = false }
        val rgb = r.render(fs.last(), 0.02f)
        assertTrue(rgb.any { it.toInt() != 0 })
    }
}
