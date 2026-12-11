package app.beatbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Auto Show against a synthetic dance track with known sections (see [Synth.song]). */
class DirectorTest {
    companion object {
        private val song by lazy { Synth.song() }
        private val parts get() = song.second
        private val frames by lazy { song.first.analyse() }
        private const val DT = 1024f / 48000f
        private val SPLITS = setOf(ZoneLayout.HALVES, ZoneLayout.CENTRE, ZoneLayout.THIRDS, ZoneLayout.QUARTERS)
    }

    private class Run(
        val sections: List<Pair<Float, Section>>,
        val changes: List<Pair<Float, SceneChange>>,
        val dims: List<Pair<Float, Float>>,
        val chops: List<Pair<Float, Float>>,
        val strobes: List<Float>,
        val downbeatAt: Set<Float>,
    )

    private fun run(setup: ShowDirector.() -> Unit = {}): Run {
        val d = ShowDirector(seed = 1).apply(setup)
        val sections = ArrayList<Pair<Float, Section>>()
        val changes = ArrayList<Pair<Float, SceneChange>>()
        val dims = ArrayList<Pair<Float, Float>>(); val chops = ArrayList<Pair<Float, Float>>()
        val strobes = ArrayList<Float>(); val downs = HashSet<Float>()
        for ((t, f) in frames) {
            val c = d.update(f, DT)
            if (sections.isEmpty() || sections.last().second != d.section) sections += t to d.section
            if (c != null) changes += t to c
            dims += t to d.dim; chops += t to d.chop; strobes += d.strobe
            if (f.downbeat) downs += t
        }
        return Run(sections, changes, dims, chops, strobes, downs)
    }

    private fun timeline(r: Run) = r.sections.joinToString("  ") { "%.1fs %s".format(it.first, it.second.name) }

    @Test fun followsTheSongSections() {
        val r = run()
        println("parts: " + parts.entries.joinToString { "${it.key} %.1f".format(it.value) })
        println("sections: " + timeline(r))
        r.changes.filter { !it.second.variation }.forEach { (t, c) ->
            println("  %.1fs %-18s %s  accent=%s%s".format(t, c.reason, c.look.label, c.accent, if (c.burst) " BURST" else ""))
        }
        fun inWindow(s: Section, from: String, to: String, slack: Float = 0f) =
            r.sections.any { it.second == s && it.first >= parts.getValue(from) && it.first < parts.getValue(to) + slack }
        assertTrue("breakdown found: ${timeline(r)}", inWindow(Section.BREAKDOWN, "breakdown", "build"))
        assertTrue("build-up found: ${timeline(r)}", inWindow(Section.BUILD, "build", "gap"))
        val drop = parts.getValue("drop")
        val dropAt = r.sections.firstOrNull { it.second == Section.DROP && it.first >= drop - 0.05f }?.first
        assertTrue("drop at $dropAt (song drops at $drop): ${timeline(r)}", dropAt != null && dropAt - drop < 1f)
        val dropChange = r.changes.first { it.first >= dropAt!! - 0.01f }.second
        assertTrue("drop bursts", dropChange.burst && dropChange.reason == "Drop!")
        assertTrue("no build-up while the song starts", r.sections.none { it.second == Section.BUILD && it.first < 15f })
    }

    @Test fun buildUpChopsAndThePreDropGapGoesDark() {
        val r = run()
        val b0 = parts.getValue("build"); val gap = parts.getValue("gap"); val drop = parts.getValue("drop")
        val lateChop = r.chops.filter { it.first in (b0 + 0.75f * (gap - b0))..gap }.maxOf { it.second }
        assertTrue("chop late in the build: $lateChop", lateChop > 0.5f)
        val gapDim = r.dims.filter { it.first in gap..drop }.minOf { it.second }
        assertTrue("dark gap before the drop: $gapDim", gapDim < 0.3f)
        val after = r.dims.filter { it.first in drop + 0.1f..drop + 2f }.minOf { it.second }
        assertEquals("full brightness on the drop", 1f, after, 0.01f)
    }

    @Test fun usesManyEffectsAndSplitsTheStrip() {
        val r = run()
        val used = r.changes.flatMap { listOfNotNull(it.second.look.main, it.second.look.second) }.toSet()
        println("effects used (${used.size}): ${used.joinToString { it.label }}")
        assertTrue("distinct effects: ${used.size}", used.size >= 8)
        val scenes = r.changes.filter { !it.second.variation }.map { it.second.look.main }
        for (i in 1 until scenes.size) assertTrue("same effect twice in a row at $i: $scenes", scenes[i] != scenes[i - 1])
        assertTrue("split layouts used", r.changes.any { it.second.look.layout in SPLITS })
        assertTrue("variations inside phrases", r.changes.count { it.second.variation } >= 3)
        assertTrue("accents used", r.changes.mapNotNull { it.second.accent }.toSet().size >= 3)
    }

    @Test fun noZonesWhenNotAllowed() {
        val r = run { allowZones = false }
        val layouts = r.changes.map { it.second.look.layout }.toSet()
        assertTrue("layouts $layouts", layouts.none { it in SPLITS })
    }

    @Test fun noStrobesOrWhiteFlashesWhenNotAllowed() {
        val r = run { allowStrobe = false }
        val flashy = r.changes.flatMap { listOfNotNull(it.second.look.main, it.second.look.second) }.filter { Trait.FLASHY in it.traits }
        assertTrue("flashy effects: $flashy", flashy.isEmpty())
        assertTrue("strobe stays off", r.strobes.all { it == 0f })
        assertTrue("no white flash", r.changes.all { it.second.flash == 0f })
        assertTrue("the drop still bursts", r.changes.any { it.second.burst })
    }

    @Test fun phraseChangesLandOnDownbeats() {
        val r = run { style = ShowStyle.CLUB }
        val g0 = parts.getValue("groove"); val g1 = parts.getValue("breakdown")
        val phrases = r.changes.filter { it.second.reason == "New phrase" && it.first in g0..g1 }
        println("phrase changes in the groove: ${phrases.map { "%.2f".format(it.first) }}")
        assertTrue("phrase changes in the groove", phrases.isNotEmpty())
        for ((t, _) in phrases) assertTrue("phrase at $t is on a downbeat", t in r.downbeatAt)
    }

    @Test fun djEffectsAreFavoured() {
        val d = ShowDirector(4)
        d.preferredEffects = listOf("FIREWORKS", "AURORA")
        var hits = 0
        repeat(40) { val c = d.forceNext(); if (c.look.main.name in d.preferredEffects) hits++ }
        // Same seed without a DJ: how often these two come up on their own.
        val plain = ShowDirector(4)
        var alone = 0
        repeat(40) { if (plain.forceNext().look.main.name in d.preferredEffects) alone++ }
        assertTrue("dj effects picked $hits/40 vs $alone/40 without the DJ", hits > alone && hits >= 4 && hits <= 20)
    }

    @Test fun djEffectsAreANudgeNotACage() {
        // The live DJ hands Auto Show a few effects for the song; the show must still move around.
        val dj = listOf("FIREWORKS", "COMETS", "STROBE_CHASE", "AURORA")
        val r = run { preferredEffects = dj }
        val scenes = r.changes.filter { !it.second.variation }.map { it.second.look.main }
        val used = r.changes.map { it.second.look.main }.toSet()
        val djShare = scenes.count { it.name in dj }.toFloat() / scenes.size
        println("main effects with a DJ pool (${used.size}): ${used.joinToString { it.label }}; dj share ${"%.2f".format(djShare)} of ${scenes.size}")
        assertTrue("distinct main effects: ${used.size}", used.size >= 8)
        assertTrue("dj share $djShare", djShare < 0.5f)
        assertTrue("dj effects still show up", scenes.any { it.name in dj })
    }
}
