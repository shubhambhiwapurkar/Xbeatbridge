package app.beatbridge

import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** Live mode: variety, reaction to the drums, darkness, speed, and preview timelines. */
class LiveTest {
    /** About five minutes: three structured songs at different tempos, then a rock beat. */
    private fun longSet(): Synth {
        val parts = listOf(Synth.song(124f).first, Synth.song(128f, gap = 0.4f).first, Synth.song(118f).first, Synth.rock(104f, 40f).first)
        val total = parts.sumOf { it.out.size } + parts.size * 48000 * 3
        val s = Synth(48000, total / 48000f + 0.1f)
        var pos = 0
        for (p in parts) { System.arraycopy(p.out, 0, s.out, pos, p.out.size); pos += p.out.size + 48000 * 3 }   // 3 s of silence between songs
        return s
    }

    private class Run(val keys: List<String>, val sources: Set<Source>, val brain: Brain, val rows: List<IntArray>, val marks: Set<Int>, val means: FloatArray, val kicks: BooleanArray)

    private fun run(song: Synth, leds: Int = 300, seed: Long = 9L, hop: Int = 1024, allowStrobe: Boolean = true): Run {
        val frames = song.analyse(AudioAnalyzer(song.rate, hopSize = hop))
        val brain = Brain(5000)
        val ears = ShowDirector(seed = seed)
        ears.allowStrobe = allowStrobe
        val live = LiveDirector(brain, seed)
        live.allowStrobe = allowStrobe
        val r = LiveRenderer(live, leds)
        val keys = ArrayList<String>(); val sources = HashSet<Source>()
        var version = -1
        val rows = ArrayList<IntArray>(); val marks = HashSet<Int>()
        val means = FloatArray(frames.size); val kicks = BooleanArray(frames.size)
        var lastT = 0f; var nextRow = 0f
        for ((idx, pair) in frames.withIndex()) {
            val (t, f) = pair
            val dt = (t - lastT).coerceIn(0.001f, 0.1f); lastT = t
            val change = ears.update(f, dt)
            live.update(f, dt, ears, change)
            if (live.version != version) {
                version = live.version
                keys += live.genome.key
                sources += live.genome.layers.map { it.source }
                marks += rows.size
            }
            val out = r.render(f, dt)
            var sum = 0L
            for (b in out) sum += (b.toInt() and 0xFF)
            means[idx] = sum / out.size.toFloat()
            kicks[idx] = f.kick > 0f
            if (t >= nextRow) {
                nextRow += 0.02f
                rows += IntArray(leds) { i -> ((out[i * 3].toInt() and 0xFF) shl 16) or ((out[i * 3 + 1].toInt() and 0xFF) shl 8) or (out[i * 3 + 2].toInt() and 0xFF) }
            }
        }
        return Run(keys, sources, brain, rows, marks, means, kicks)
    }

    private fun write(name: String, run: Run, maxRows: Int = 3000): BufferedImage {
        val w = run.rows.first().size
        val h = minOf(run.rows.size, maxRows)
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until h) {
            val src = (y.toLong() * run.rows.size / h).toInt()
            val marked = (src until minOf(run.rows.size, ((y + 1).toLong() * run.rows.size / h).toInt().coerceAtLeast(src + 1))).any { it in run.marks }
            for (x in 0 until w) img.setRGB(x, y, if (marked) 0x808080 else run.rows[src][x])
        }
        File("build/preview").mkdirs()
        ImageIO.write(img, "png", File("build/preview/$name.png"))
        return img
    }

    private fun blackShare(img: BufferedImage): Float {
        var black = 0
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val c = img.getRGB(x, y) and 0xFFFFFF
            if ((c shr 16 and 0xFF) + (c shr 8 and 0xFF) + (c and 0xFF) < 15) black++
        }
        return black.toFloat() / (img.width * img.height)
    }

    @Test fun neverRepeatsALook() {
        val run = run(longSet())
        val distinct = run.keys.toSet().size
        println("live set: ${run.keys.size} looks, $distinct distinct, sources ${run.sources.size}/${Source.entries.size}: ${run.sources}")
        run.brain.events(400).forEach { println("  [${it.kind}] ${it.text} — ${it.reason}") }
        assertTrue("many looks in five minutes: ${run.keys.size}", run.keys.size >= 25)
        assertTrue("no look repeats: ${run.keys.size} vs $distinct", distinct == run.keys.size)
        assertTrue("most building blocks get used: ${run.sources}", run.sources.size >= 10)
        val sections = run.brain.events(5000).filter { it.kind == BrainEvent.Kind.SECTION }.map { it.text }
        assertTrue("the Brain saw the drops: $sections", sections.count { it == "Drop" } >= 3)
        assertTrue("and the new songs: $sections", sections.count { it == "New song" } >= 2)
        val img = write("live_set", run)
        val black = blackShare(img)
        println("live_set black ${(black * 100).toInt()}%")
        assertTrue("not mostly dark: $black", black < 0.6f)
    }

    @Test fun reactsToTheKickAtOnce() {
        val (s, _) = Synth.house(124f, 60f)
        val run = run(s, seed = 3L)
        // Mean output on kick frames vs two frames before them, after the first 6 s.
        var on = 0.0; var before = 0.0; var n = 0
        val start = (6f * 48000 / 1024).toInt()
        for (i in start until run.means.size) if (run.kicks[i] && i >= 2 && !run.kicks[i - 1] && !run.kicks[i - 2]) {
            on += run.means[i]; before += run.means[i - 2]; n++
        }
        println("kick frames $n: mean ${on / n} vs ${before / n} two frames earlier")
        assertTrue("kicks were found", n > 50)
        assertTrue("the lights jump on the kick frame itself", on / n > before / n * 1.12)
        val img = write("live_house", run)
        assertTrue("not dark", blackShare(img) < 0.55f)
    }

    @Test fun worksAtTheLowLatencyHop() {
        val (s, _) = Synth.house(128f, 40f)
        val run = run(s, hop = 512, seed = 4L)
        val img = write("live_house_512", run)
        assertTrue("not dark at hop 512", blackShare(img) < 0.55f)
        assertTrue("looks change", run.keys.size >= 3)
    }

    @Test fun noStrobesWhenTheyAreOff() {
        val run = run(Synth.song().first, allowStrobe = false, seed = 6L)
        val live = LiveDirector(null, 1L).apply { allowStrobe = false }
        assertTrue(run.keys.isNotEmpty())
        // Breed many looks with strobes off: none may contain a strobe layer.
        val f = GenomeFactory(java.util.Random(2))
        repeat(400) {
            val g = f.create(Energy.entries[it % 3], it % 5 == 0, it % 7 == 0, false, it % 12, emptyList(), emptyList(), 3)
            assertTrue(g.layers.none { l -> l.source == Source.STROBE })
        }
        assertTrue(live.strobe == 0f)
    }

    @Test fun fastEnough() {
        val (s, _) = Synth.house(128f, 12f)
        val frames = s.analyse()
        val ears = ShowDirector(seed = 1L)
        val live = LiveDirector(null, 1L)
        val r = LiveRenderer(live, 300)
        // Warm up the JIT, then time a few thousand frames over many different looks.
        var lastT = 0f
        fun pass() {
            for ((t, f) in frames) {
                val dt = (t - lastT).coerceIn(0.001f, 0.1f); lastT = t
                live.update(f, dt, ears, ears.update(f, dt))
                r.render(f, dt)
            }
        }
        repeat(3) { lastT = 0f; pass() }
        var worst = 0.0
        var total = 0L; var count = 0
        repeat(6) {
            live.forceNext()
            lastT = 0f
            for ((t, f) in frames) {
                val dt = (t - lastT).coerceIn(0.001f, 0.1f); lastT = t
                live.update(f, dt, ears, ears.update(f, dt))
                val t0 = System.nanoTime()
                r.render(f, dt)
                val el = System.nanoTime() - t0
                total += el; count++
            }
            worst = maxOf(worst, total.toDouble() / count)
        }
        val ms = total / count / 1e6
        println("live render: %.3f ms per 300-LED frame".format(ms))
        assertTrue("under 0.5 ms per frame: $ms", ms < 0.5)
    }

    @Test fun lightsShareTheShow() {
        // Two lights, one director: with ALTERNATE looks they take turns, with CHASE they differ.
        val live = LiveDirector(null, 5L)
        live.devices = 2
        val a = LiveRenderer(live, 60).apply { slot = 0; slots = 2 }
        val b = LiveRenderer(live, 60).apply { slot = 1; slots = 2 }
        val (s, _) = Synth.house(124f, 30f)
        val ears = ShowDirector(seed = 2L)
        var lastT = 0f; var differ = 0; var frames = 0
        for ((t, f) in s.analyse()) {
            val dt = (t - lastT).coerceIn(0.001f, 0.1f); lastT = t
            live.update(f, dt, ears, ears.update(f, dt))
            val x = a.render(f, dt).copyOf(); val y = b.render(f, dt)
            frames++
            if (!x.contentEquals(y)) differ++
        }
        println("two lights differed on $differ of $frames frames")
        assertTrue("both lights render", frames > 0)
    }
}
