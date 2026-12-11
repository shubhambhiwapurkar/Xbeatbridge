package app.beatbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Zones, accents and Auto Show overlays in [LightEngine]. */
class EngineTest {
    /** A busy synthetic frame: beat [i] of a bar, with kick/snare/hat hits on some frames. */
    private fun frame(i: Int, steady: Boolean = false): AudioFrame {
        val bands = IntArray(16) { b -> if (steady) 40 + b * 12 else ((i * 37 + b * 53) % 255) }
        val beat = !steady && i % 12 == 0
        return AudioFrame(
            timeNanos = i * 20_000_000L, bands = bands, volumeRaw = 200f, volumeSmooth = 180f,
            beat = beat, majorPeakHz = 440f, peakMagnitude = 500f,
            bass = if (steady) 0.6f else (i % 7) / 6f, mid = 0.5f, high = if (steady) 0.4f else (i % 5) / 4f,
            kick = if (beat) 0.9f else 0f, snare = if (!steady && i % 24 == 6) 0.8f else 0f,
            hat = if (!steady && i % 6 == 3) 0.5f else 0f,
            bpm = 125f, tempoConfidence = 0.5f, beatPhase = if (steady) 0.25f else (i % 12) / 12f,
            beatInBar = if (steady) 0 else (i / 12) % 4, downbeat = beat && (i / 12) % 4 == 0, brightness = 0.5f,
        )
    }

    @Test fun everyEffectInEveryZoneLayoutAndAccentStaysInRange() {
        val pal = Palettes.byName("Neon")
        for (n in listOf(1, 7, 30, 60, 150, 300)) for (layout in ZoneLayout.entries) for (accent in Accent.entries) {
            for ((k, e) in Effect.entries.withIndex()) {
                val eng = LightEngine(n)
                eng.mirror = k % 2 == 0
                eng.flip = k % 3 == 0
                eng.flashes = k % 4 != 0
                eng.setLook(Look(e, pal, second = Effect.entries[(k + 5) % Effect.entries.size], layout = layout), 0.3f)
                eng.accent = accent
                eng.chop = 0.7f
                if (k % 5 == 0) eng.burst()
                var out = ByteArray(0)
                for (i in 0 until 40) out = eng.render(frame(i), 0.02f)
                assertEquals(n * 3, out.size)
            }
        }
    }

    @Test fun zonesShowDifferentEffectsAndStaySymmetric() {
        val pal = Palettes.byName("Rainbow")
        for (layout in listOf(ZoneLayout.CENTRE, ZoneLayout.THIRDS, ZoneLayout.QUARTERS)) {
            val eng = LightEngine(300)
            eng.blur = 0f; eng.trails = 0f
            // The zone that is not mirrored by the layout itself must hold a symmetric effect.
            val look = if (layout == ZoneLayout.CENTRE) Look(Effect.CENTRE, pal, second = Effect.SPECTRUM, layout = layout)
                       else Look(Effect.SPECTRUM, pal, second = Effect.CENTRE, layout = layout)
            eng.setLook(look, 0f)
            var out = ByteArray(0)
            repeat(5) { out = eng.render(frame(0, steady = true), 0.02f) }
            val px = IntArray(900) { out[it].toInt() and 0xFF }
            for (i in 0 until 300) for (c in 0..2) {
                assertEquals("$layout symmetric at $i", px[i * 3 + c], px[(299 - i) * 3 + c])
            }
            // Main zone and second zone are not the same picture.
            val whole = LightEngine(300).apply { blur = 0f; trails = 0f; setLook(Look(Effect.SPECTRUM, pal), 0f) }
            var w = ByteArray(0)
            repeat(5) { w = whole.render(frame(0, steady = true), 0.02f) }
            assertTrue("$layout differs from a single effect", (0 until 900).any { out[it] != w[it] })
        }
    }

    @Test fun shortStripsFallBackToFewerZones() {
        assertEquals(ZoneLayout.QUARTERS, ZoneLayout.QUARTERS.fit(300))
        assertEquals(ZoneLayout.THIRDS, ZoneLayout.QUARTERS.fit(60))
        assertEquals(ZoneLayout.HALVES, ZoneLayout.THIRDS.fit(40))
        assertEquals(ZoneLayout.LAYERED, ZoneLayout.HALVES.fit(20))
        assertEquals(ZoneLayout.LAYERED, ZoneLayout.LAYERED.fit(5))
    }

    @Test fun chopDarkensAlternateHalvesAndDimFadesOut() {
        val pal = Palettes.byName("Warm white")
        val eng = LightEngine(100).apply { blur = 0f; trails = 0f; setLook(Look(Effect.FLOW, pal), 0f) }
        eng.chop = 1f; eng.chopRate = 1f
        var out = ByteArray(0)
        repeat(3) { out = eng.render(frame(0, steady = true), 0.02f) }
        fun sum(a: Int, b: Int) = (a until b).sumOf { (out[it * 3].toInt() and 0xFF) + (out[it * 3 + 1].toInt() and 0xFF) }
        val left = sum(0, 50); val right = sum(50, 100)
        assertTrue("one half dark (left $left, right $right)", (left == 0) != (right == 0))

        eng.chop = 0f; eng.dim = 0f
        repeat(60) { out = eng.render(frame(0, steady = true), 0.02f) }
        assertTrue("dim fades to black", out.all { (it.toInt() and 0xFF) <= 2 })
    }

    @Test fun burstAndAccentsAddLight() {
        val pal = Palettes.byName("Neon")
        fun total(setup: (LightEngine) -> Unit): Long {
            val eng = LightEngine(120).apply { blur = 0f; trails = 0f; setLook(Look(Effect.BREATHE, pal), 0f) }
            setup(eng)
            var s = 0L
            for (i in 0 until 30) s += eng.render(frame(i), 0.02f).sumOf { (it.toInt() and 0xFF).toLong() }
            return s
        }
        val base = total { }
        assertTrue("burst brightens", total { it.burst() } > base)
        assertTrue("snare flash brightens", total { it.accent = Accent.SNARE_FLASH } > base)
        assertTrue("kick pump darkens between kicks", total { it.accent = Accent.KICK_PUMP } < base)
    }
}
