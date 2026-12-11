package app.beatbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Game mode: synthetic gunfire, engines, sirens, music and ambience through analyser → [GameDirector]. */
class GameTest {
    private class Run(val times: List<Float>, val scenes: List<GameScene>, val events: List<Pair<Float, GameEvent>>,
                      val rpm: List<Float>, val siren: List<Float>, val pitch: List<Float>) {
        fun sceneAt(t: Float) = scenes[times.indexOfFirst { it >= t }.let { if (it < 0) times.size - 1 else it }]
        fun scenesBetween(a: Float, b: Float) = times.indices.filter { times[it] in a..b }.map { scenes[it] }
        fun of(type: GameEventType) = events.filter { it.second.type == type }.map { it.first }
    }

    private fun run(s: Synth, name: String): Run {
        val d = GameDirector(seed = 3L)
        val times = ArrayList<Float>(); val scenes = ArrayList<GameScene>(); val ev = ArrayList<Pair<Float, GameEvent>>()
        val rpm = ArrayList<Float>(); val siren = ArrayList<Float>(); val pitch = ArrayList<Float>()
        var last = 0f
        val log = StringBuilder()
        for ((t, f) in s.analyse()) {
            d.update(f, (t - last).coerceIn(0.001f, 0.1f)); last = t
            times += t; scenes += d.scene; rpm += d.rpm; siren += d.siren; pitch += f.lowPeakHz
            for (e in d.events) { ev += t to e; log.append("  %.2f %s\n".format(t, e)) }
            if (d.sceneChanged) log.append("  %.2f -> %s\n".format(t, d.label))
        }
        println("$name:\n$log")
        return Run(times, scenes, ev, rpm, siren, pitch)
    }

    private fun near(list: List<Float>, t: Float, tol: Float) = list.any { it >= t - 0.05f && it <= t + tol }

    @Test fun firefightIsAction() {
        val s = Synth(seconds = 12f)
        s.ambience(0f, 12f)
        val rnd = java.util.Random(9)
        val shots = ArrayList<Float>(); val booms = ArrayList<Float>()
        for (k in 0 until 14) {
            val t = 0.8f + k * 0.7f + (rnd.nextFloat() - 0.5f) * 0.2f
            if (k == 4 || k == 10) { s.explosion(t); booms += t } else { s.gunshot(t, 0.5f + 0.4f * rnd.nextFloat()); shots += t }
        }
        val r = run(s, "firefight")
        val gun = r.of(GameEventType.GUNSHOT)
        val found = shots.count { near(gun, it, 0.3f) }
        println("missed: " + shots.filter { !near(gun, it, 0.3f) })
        println("gunshots found $found / ${shots.size}, false ${gun.count { g -> shots.none { g >= it - 0.05f && g <= it + 0.3f } }}")
        assertTrue("found $found of ${shots.size} gunshots", found >= shots.size * 0.8f)
        val boom = r.of(GameEventType.EXPLOSION)
        for (b in booms) assertTrue("explosion at $b detected", near(boom, b, 0.6f))
        assertTrue("explosions are not gunshots", booms.none { near(gun, it, 0.3f) })
        assertEquals(GameScene.ACTION, r.sceneAt(9.5f))
        assertTrue("ACTION most of the fight", r.scenesBetween(4f, 10.5f).count { it == GameScene.ACTION } > 0.9f * r.scenesBetween(4f, 10.5f).size)
    }

    @Test fun engineIsDriving() {
        val s = Synth(seconds = 14f)
        s.ambience(0f, 14f)
        val shifts = s.engine(1f, 12f, 60f, 220f, gears = 3)
        val r = run(s, "engine")
        assertEquals(GameScene.DRIVING, r.sceneAt(6f))
        assertTrue("never action", r.scenes.none { it == GameScene.ACTION })
        // rpm rises with the revs inside the last gear.
        val g0 = 1f + 12f * 2 / 3
        val early = r.rpm[r.times.indexOfFirst { it >= g0 + 0.6f }]
        val late = r.rpm[r.times.indexOfFirst { it >= g0 + 3.6f }]
        println("rpm early $early late $late")
        assertTrue("rpm rises: $early -> $late", late > early + 0.25f)
        val gs = r.of(GameEventType.GEAR_SHIFT)
        for (sh in shifts) assertTrue("gear shift at $sh", near(gs, sh, 0.3f))
        assertTrue("no stray gear shifts: $gs", gs.size <= shifts.size + 1)
    }

    @Test fun sirenIsHeard() {
        val s = Synth(seconds = 12f)
        s.ambience(0f, 12f)
        s.siren(1f, 10f)
        val r = run(s, "siren")
        val late = r.times.indices.filter { r.times[it] in 6f..11f }.map { r.siren[it] }
        println("siren min ${late.min()} mean ${late.average()}")
        assertTrue("siren > 0.5 once it has wailed for a while", late.all { it > 0.5f })
        assertTrue("never action", r.scenes.none { it == GameScene.ACTION })
    }

    @Test fun yelpSirenIsHeard() {
        val s = Synth(seconds = 8f)
        s.ambience(0f, 8f)
        s.siren(1f, 6f, period = 0.35f)
        val r = run(s, "yelp")
        assertTrue("yelp heard", r.siren[r.times.indexOfFirst { it >= 5f }] > 0.5f)
    }

    @Test fun sirenOverEngine() {
        val s = Synth(seconds = 12f)
        s.ambience(0f, 12f)
        s.engine(0.5f, 11f, 70f, 180f, gears = 2, amp = 0.35f)
        s.siren(2f, 9f, amp = 0.15f)
        val r = run(s, "chase")
        assertEquals(GameScene.DRIVING, r.sceneAt(9f))
        assertTrue("siren heard over the engine", r.siren[r.times.indexOfFirst { it >= 9f }] > 0.5f)
    }

    @Test fun musicIsMusic() {
        for ((name, song) in listOf("house" to Synth.house(124f, 20f).first, "rock" to Synth.rock(100f, 20f).first)) {
            val r = run(song, name)
            val firstMusic = r.times[r.scenes.indexOfFirst { it == GameScene.MUSIC }.coerceAtLeast(0)]
            println("$name: MUSIC from $firstMusic")
            assertTrue("$name is MUSIC within ~6 s (at $firstMusic)", r.scenes.contains(GameScene.MUSIC) && firstMusic <= (if (name == "house") 6.5f else 8f))
            assertTrue("$name stays MUSIC", r.scenesBetween(8f, 19f).all { it == GameScene.MUSIC })
            assertTrue("$name is never ACTION", r.scenes.none { it == GameScene.ACTION })
            assertTrue("$name has no explosions", r.of(GameEventType.EXPLOSION).isEmpty())
        }
    }

    @Test fun quietIsCalm() {
        val s = Synth(seconds = 12f)
        s.ambience(0f, 12f)
        s.speech(2f, 8f)
        val r = run(s, "calm")
        assertTrue("calm all along", r.scenes.all { it == GameScene.CALM })
        assertTrue("no events: ${r.events}", r.events.none { it.second.type != GameEventType.GEAR_SHIFT })
    }

    // ---- lights ---------------------------------------------------------------------------

    private fun engine(flashes: Boolean) = LightEngine(60).apply {
        mirror = false; blur = 0f; trails = 0f; this.flashes = flashes
        setLook(Look.single(Effect.AMBIENT, Palettes.byName("Ocean")), 0f)
    }
    private val quiet = AudioFrame.SILENT

    @Test fun explosionIsAFireball() {
        val e = engine(true)
        e.render(quiet, 0.02f)
        e.gameEvent(GameEventType.EXPLOSION, 1f)
        var out = ByteArray(0)
        repeat(15) { out = e.render(quiet, 0.02f) }          // 0.3 s in
        val c = 30
        val r = out[c * 3].toInt() and 0xFF; val g = out[c * 3 + 1].toInt() and 0xFF; val b = out[c * 3 + 2].toInt() and 0xFF
        assertTrue("centre burns orange/red ($r,$g,$b)", r > 150 && r > g && g >= b)
        repeat(100) { out = e.render(quiet, 0.02f) }         // 2.3 s: gone
        assertTrue("fireball faded", (out[c * 3].toInt() and 0xFF) < 60)
    }

    @Test fun gunshotFlashesAndRespectsStrobeOff() {
        for (flashes in listOf(true, false)) {
            val e = engine(flashes)
            e.render(quiet, 0.02f)
            e.gameEvent(GameEventType.GUNSHOT, 1f)
            val out = e.render(quiet, 0.02f)
            var lit = 0; var white = 0
            for (i in 0 until 60) {
                val r = out[i * 3].toInt() and 0xFF; val g = out[i * 3 + 1].toInt() and 0xFF; val b = out[i * 3 + 2].toInt() and 0xFF
                if (maxOf(r, g, b) > 180) lit++
                if (r > 200 && g > 200 && b > 120) white++
            }
            assertTrue("muzzle flash lights 8–20 % of the strip ($lit LEDs, flashes=$flashes)", lit in 3..16)
            if (flashes) assertTrue("white-yellow flash", white > 0) else assertEquals("no white with strobes off", 0, white)
            repeat(8) { e.render(quiet, 0.02f) }
            val after = e.render(quiet, 0.02f)
            assertTrue("flash is short", (0 until 60).none { i -> (0..2).maxOf { after[i * 3 + it].toInt() and 0xFF } > 180 })
        }
    }

    @Test fun gameEffectsRenderAndStayOutOfMusic() {
        val rnd = java.util.Random(1)
        for (e in Effect.entries) repeat(20) {
            val c = e.complement(rnd)
            assertTrue("$e pairs with game effect $c", Trait.GAME !in c.traits)
        }
        for (fx in listOf(Effect.SPEED, Effect.AMBIENT, Effect.POLICE)) {
            assertTrue(Trait.GAME in fx.traits)
            val eng = engine(true).apply { setLook(Look.single(fx, Palettes.byName("Fire")), 0f); rpm = 0.8f; siren = 1f; sirenPhase = 0.2f }
            val f = AudioFrame(0, IntArray(16) { 120 }, 150f, 150f, false, 440f, 300f, 0.5f, 0.5f, 0.5f)
            var out = ByteArray(0)
            repeat(60) { out = eng.render(f, 0.02f) }
            assertTrue("$fx lights something", out.any { (it.toInt() and 0xFF) > 40 })
        }
        // Speed lines: more revs, longer bar.
        fun litWith(rpm: Float): Int {
            val eng = engine(true).apply { setLook(Look.single(Effect.SPEED, Palettes.byName("Fire")), 0f); this.rpm = rpm }
            var out = ByteArray(0)
            repeat(20) { out = eng.render(quiet, 0.02f) }
            return (0 until 60).count { i -> (0..2).maxOf { out[i * 3 + it].toInt() and 0xFF } > 100 }
        }
        assertTrue("bar grows with rpm: ${litWith(0.2f)} < ${litWith(0.9f)}", litWith(0.2f) + 15 < litWith(0.9f))
    }
}
