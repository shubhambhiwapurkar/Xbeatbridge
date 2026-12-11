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

    @Test fun everyEffectRendersEveryPixelWithEveryModifier() {
        val a = AudioAnalyzer(rate)
        val kick = 0.8f
        val fs = frames(a, { i -> val t = (i % (rate / 2)).toFloat() / rate; kick * exp(-t * 18f) * sin(2 * PI * 55 * t).toFloat() + 0.2f * sin(2 * PI * 3000 * i / rate).toFloat() }, 3f)
        for (e in Effect.entries) for (mirror in listOf(true, false)) for (flip in listOf(true, false)) for (n in listOf(1, 2, 59, 300)) {
            val eng = LightEngine(n).apply { this.mirror = mirror; this.flip = flip }
            eng.setScene(e, Palettes.all[3], 0f)
            var rgb = ByteArray(0)
            var lit = false
            for (f in fs) { rgb = eng.render(f, 0.021f); if (rgb.any { it.toInt() != 0 }) lit = true }
            assertEquals(n * 3, rgb.size)
            assertTrue("$e n=$n lit nothing", lit || n < 3)
        }
    }

    @Test fun mirrorAndFlipMapTheStripLikeLedFx() {
        // A frame where only the start of the virtual strip is lit (VU meter at low level).
        val quiet = AudioFrame(0, IntArray(16), 30f, 30f, false, 100f, 0f, 0f, 0f, 0f)
        fun litIndices(mirror: Boolean, flip: Boolean): List<Int> {
            val eng = LightEngine(20).apply { this.mirror = mirror; this.flip = flip; blur = 0f; trails = 0f; richColors = false }
            eng.setScene(Effect.VU, Palettes.all[0], 0f)
            val rgb = eng.render(quiet, 0.02f)
            return (0 until 20).filter { i -> (0..2).sumOf { rgb[i * 3 + it].toInt() and 0xFF } > 60 }
        }
        val plain = litIndices(false, false)
        assertTrue("plain $plain", plain.isNotEmpty() && plain.first() == 0 && plain.last() < 10)
        val flipped = litIndices(false, true)
        assertTrue("flipped $flipped", flipped.last() == 19 && flipped.first() > 10)
        val mirrored = litIndices(true, false)
        assertTrue("mirrored $mirrored", 9 in mirrored && 10 in mirrored && 0 !in mirrored && 19 !in mirrored)
        val both = litIndices(true, true)
        assertTrue("mirror+flip $both", 0 in both && 19 in both && 9 !in both)
    }

    @Test fun palettesLoopSmoothly() {
        val out = FloatArray(6)
        for (p in Palettes.all) {
            p.sample(0f, 1f, out, 0)
            p.sample(0.99999f, 1f, out, 1)
            for (c in 0..2) assertEquals("${p.name} wraps", out[c], out[3 + c], 0.01f)
            var prev = FloatArray(3).also { p.sample(0f, 1f, it, 0) }
            for (k in 1..200) {
                val cur = FloatArray(3); p.sample(k / 200f, 1f, cur, 0)
                for (c in 0..2) assertTrue("${p.name} jumps at $k", abs(cur[c] - prev[c]) < 0.2f)
                prev = cur
            }
        }
    }

    @Test fun autoShowFindsTheDropAfterABreakdown() {
        // 30 s groove, 12 s quiet breakdown with a rising build, then the drop hits.
        val rnd = java.util.Random(3)
        fun loud(i: Int): Float {
            val t = (i % (rate / 2)).toFloat() / rate
            return 0.8f * exp(-t * 18f) * sin(2 * PI * 55 * t).toFloat() + 0.05f * (rnd.nextFloat() - 0.5f)
        }
        val g1 = 30 * rate; val bd = 42 * rate
        val signal: (Int) -> Float = { i ->
            when {
                i < g1 -> loud(i)
                i < bd -> { val p = (i - g1).toFloat() / (bd - g1); (0.02f + 0.25f * p * p) * sin(2 * PI * 440 * i / rate).toFloat() }
                else -> loud(i)
            }
        }
        val a = AudioAnalyzer(rate)
        val d = ShowDirector(seed = 1)
        val sections = ArrayList<Pair<Float, Section>>()
        var flashAt = -1f
        for (f in frames(a, signal, 52f)) {
            val c = d.update(f, 1024f / rate)
            val t = f.timeNanos / 1e9f
            if (sections.isEmpty() || sections.last().second != d.section) sections += t to d.section
            if (c != null && c.flash > 0f && flashAt < 0f) flashAt = t
        }
        val names = sections.map { it.second }
        val early = sections.filter { it.first < 15f }.map { it.second }
        assertTrue("no build-up while the song starts: $sections", Section.BUILD !in early)
        assertTrue("sections: $sections", Section.BREAKDOWN in names)
        assertTrue("sections: $sections", Section.DROP in names)
        val dropTime = sections.first { it.second == Section.DROP }.first
        assertTrue("drop at $dropTime, sections $sections", dropTime in 42f..45f)
        assertTrue("flash at $flashAt", flashAt in 42f..45f)
    }

    @Test fun autoShowChangesOnPhrasesInASteadySong() {
        val rnd = java.util.Random(5)
        val signal: (Int) -> Float = { i ->
            val t = (i % (rate / 2)).toFloat() / rate
            0.8f * exp(-t * 18f) * sin(2 * PI * 55 * t).toFloat() + 0.1f * sin(2 * PI * 880 * i / rate).toFloat() +
                0.03f * (rnd.nextFloat() - 0.5f)
        }
        val a = AudioAnalyzer(rate)
        val d = ShowDirector(seed = 2).apply { style = ShowStyle.CLUB }   // 16-beat phrases = 8 s at 120 BPM
        var changes = 0
        val seen = HashSet<Section>()
        for (f in frames(a, signal, 64f)) {
            val c = d.update(f, 1024f / rate)
            if (c != null && !c.variation) changes++
            seen += d.section
        }
        assertTrue("sections $seen", Section.DROP !in seen && Section.BREAKDOWN !in seen)
        assertTrue("scene changes: $changes", changes in 5..10)
        assertEquals(2f, d.beatsPerSecond, 0.15f)
    }
}
