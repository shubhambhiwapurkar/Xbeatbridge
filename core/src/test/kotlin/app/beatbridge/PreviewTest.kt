package app.beatbridge

import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Renders synthetic songs through the whole show (analyser → Auto Show → engine) and writes
 * timelines to core/build/preview: one row per frame (time runs down), one column per LED.
 * A grey row marks every scene change. Open them to see what a show looks like.
 */
class PreviewTest {
    private fun render(name: String, song: Synth, zonesByTest: Boolean): BufferedImage {
        val frames = song.analyse()
        val director = ShowDirector(seed = 5L)
        director.allowZones = true
        val eng = LightEngine(300)
        eng.mirror = false
        eng.blur = 0.3f; eng.trails = 0.4f          // the app's defaults
        val rows = ArrayList<IntArray>()
        val marks = HashSet<Int>()
        var lastT = 0f
        var nextFrameT = 0f
        val layouts = ZoneLayout.entries
        val accents = Accent.entries
        var scenes = 0
        for ((t, f) in frames) {
            val dt = (t - lastT).coerceIn(0.001f, 0.1f)
            lastT = t
            val change = director.update(f, dt)
            if (change != null) {
                scenes++
                val look = if (zonesByTest) change.look.copy(layout = layouts[scenes % layouts.size]) else change.look
                eng.setLook(look, change.fadeSeconds)
                eng.accent = change.accent ?: if (zonesByTest) accents[scenes % accents.size] else eng.accent
                if (change.burst) eng.burst()
                if (change.flash > 0f) eng.flash(change.flash)
                marks += rows.size
            }
            eng.strobe = director.strobe; eng.strobeHz = director.strobeHz
            eng.speed = director.speed; eng.chop = director.chop; eng.chopRate = director.chopRate; eng.dim = director.dim; eng.wash = director.wash
            val out = eng.render(f, dt)
            if (t >= nextFrameT) {
                nextFrameT += 0.02f
                rows += IntArray(300) { i ->
                    ((out[i * 3].toInt() and 0xFF) shl 16) or ((out[i * 3 + 1].toInt() and 0xFF) shl 8) or (out[i * 3 + 2].toInt() and 0xFF)
                }
            }
        }
        val h = minOf(rows.size, 2000)
        val img = BufferedImage(300, h, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until h) {
            val src = (y.toLong() * rows.size / h).toInt()
            val marked = (src until minOf(rows.size, ((y + 1).toLong() * rows.size / h).toInt().coerceAtLeast(src + 1))).any { it in marks }
            for (x in 0 until 300) img.setRGB(x, y, if (marked) 0x808080 else rows[src][x])
        }
        File("build/preview").mkdirs()
        ImageIO.write(img, "png", File("build/preview/$name.png"))
        return img
    }

    private fun stats(name: String, img: BufferedImage) {
        var black = 0; var white = 0; val total = img.width * img.height
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val c = img.getRGB(x, y) and 0xFFFFFF
            val r = c shr 16 and 0xFF; val g = c shr 8 and 0xFF; val b = c and 0xFF
            if (r + g + b < 15) black++
            if (r > 245 && g > 245 && b > 245) white++
        }
        println("$name: ${img.height} rows, black ${100 * black / total}%, white ${100 * white / total}%")
        assertTrue("$name is not all dark", black < total * 0.92)
        assertTrue("$name is not mostly white", white < total * 0.3)
    }

    @Test fun houseShow() {
        stats("house_auto", render("house_auto", Synth.house(128f, 40f).first, false))
        stats("house_zones", render("house_zones", Synth.house(128f, 40f).first, true))
    }

    @Test fun fullSongShow() {
        stats("song_auto", render("song_auto", Synth.song().first, false))
    }

    @Test fun rockShow() {
        stats("rock_auto", render("rock_auto", Synth.rock(110f, 40f).first, false))
        stats("rock_zones", render("rock_zones", Synth.rock(110f, 40f).first, true))
    }

    /**
     * Game mode through the real [ShowRunner] (60-LED preview, mirror on): 8 s calm ambience
     * with talking, a 14 s drive through three gears with a siren joining after 4 s, a 10 s
     * firefight, then the radio comes on (house). One column block per LED, a grey row on every
     * game scene change.
     */
    @Test fun gameShow() {
        val total = 48f
        val s = Synth(seconds = total)
        s.ambience(0f, total, 0.02f)
        s.speech(1f, 6f)
        s.engine(8f, 14f, 60f, 210f, gears = 3)
        s.siren(12f, 10f, amp = 0.15f)
        val rnd = java.util.Random(4)
        for (k in 0 until 13) {
            val t = 22.5f + k * 0.7f + (rnd.nextFloat() - 0.5f) * 0.25f
            if (k == 3 || k == 9) s.explosion(t) else s.gunshot(t, 0.5f + 0.4f * rnd.nextFloat())
        }
        val music = Synth.house(124f, 16f).first
        System.arraycopy(music.out, 0, s.out, (32f * s.rate).toInt(), music.out.size)

        val cfg = ShowConfig().apply { gameMode = true }
        val runner = ShowRunner(cfg, java.net.DatagramSocket())
        val rows = ArrayList<IntArray>()
        val marks = HashSet<Int>()
        val labels = LinkedHashMap<String, Float>()
        var lastT = 0f; var nextFrameT = 0f
        for ((t, f) in s.analyse()) {
            val dt = (t - lastT).coerceIn(0.001f, 0.1f); lastT = t
            runner.process(f, dt)
            if (runner.game.sceneChanged) { marks += rows.size; println("%.2f  %s".format(t, runner.scene)) }
            labels.putIfAbsent(runner.gameLabel.substringBefore(" ·  ").replace(Regex("\\d+ %"), "N %"), t)
            val rgb = runner.previewRgb ?: continue
            if (t >= nextFrameT) {
                nextFrameT += 0.02f
                rows += IntArray(300) { x ->
                    val i = x / 5
                    ((rgb[i * 3].toInt() and 0xFF) shl 16) or ((rgb[i * 3 + 1].toInt() and 0xFF) shl 8) or (rgb[i * 3 + 2].toInt() and 0xFF)
                }
            }
        }
        runner.close()
        println("labels: $labels")
        val img = BufferedImage(300, rows.size, BufferedImage.TYPE_INT_RGB)
        for (y in rows.indices) for (x in 0 until 300) img.setRGB(x, y, if (y in marks) 0x808080 else rows[y][x])
        File("build/preview").mkdirs()
        ImageIO.write(img, "png", File("build/preview/game_show.png"))
        stats("game_show", img)
        assertTrue("heard driving, action and music: $labels", listOf("Driving", "Action", "Music").all { w -> labels.keys.any { it.contains(w) } })
    }
}
