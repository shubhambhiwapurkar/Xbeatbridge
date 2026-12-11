package app.beatbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DjBrainTest {
    @Test fun genreWordsPickAStyle() {
        assertEquals(ShowStyle.CHILL, DjBrain.forTrack(Track("lofi beats to study to"), 0.4f).style)
        assertEquals(ShowStyle.CLUB, DjBrain.forTrack(Track("Acid Techno Session", "DJ X"), 0.6f).style)
        assertEquals(ShowStyle.CONCERT, DjBrain.forTrack(Track("Levels (Festival Mix)", "Avicii"), 0.6f).style)
        assertTrue("Fire" in DjBrain.forTrack(Track("Enter Sandman", "Metallica", "Metal Classics"), 0.6f).palettes)
    }

    @Test fun audioOverrulesContradictingWords() {
        // A "piano" track that is actually pounding gets a party look, a quiet "rave" one goes chill.
        assertEquals(ShowStyle.PARTY, DjBrain.forTrack(Track("Piano Anthem"), 0.9f).style)
        assertEquals(ShowStyle.CHILL, DjBrain.forTrack(Track("Rave Intro"), 0.1f).style)
    }

    @Test fun unknownSongsUseEnergy() {
        assertEquals(ShowStyle.CONCERT, DjBrain.forTrack(Track("Untitled 7"), 0.9f).style)
        assertEquals(ShowStyle.CHILL, DjBrain.forTrack(Track("Untitled 7"), 0.2f).style)
        DjBrain.forTrack(Track("x"), 0.5f).palettes.forEach { n -> assertTrue(Palettes.all.any { it.name == n }) }
    }

    @Test fun parsesModelReplies() {
        val d = DjBrain.parseAnswer("```json\n{\"style\":\"club\",\"palettes\":[\"neon\",\"Nope\",\"Ice\"],\"reason\":\"dark techno\",\"next\":[\"Daft Punk - One More Time\"]}\n```")!!
        assertEquals(ShowStyle.CLUB, d.style)
        assertEquals(listOf("Neon", "Ice"), d.palettes)
        assertEquals(listOf("Daft Punk - One More Time"), d.nextSongs)
        assertTrue(d.fromAi)
        assertNull(DjBrain.parseAnswer("I think it should be bright!"))
        assertNull(DjBrain.parseAnswer("{\"style\":\"disco\"}"))
        assertTrue(DjBrain.prompt(Track("Song", "Artist"), 0.5f).contains("JSON"))
    }

    @Test fun commands() {
        assertEquals(DjCommand.Play("daft punk around the world"), DjBrain.parseCommand("Play Daft Punk Around the World"))
        assertEquals(DjCommand.Skip, DjBrain.parseCommand("skip this"))
        assertEquals(DjCommand.Style(ShowStyle.CHILL), DjBrain.parseCommand("calm it down"))
        assertEquals(DjCommand.Style(ShowStyle.CONCERT), DjBrain.parseCommand("more energy!"))
        assertEquals(DjCommand.Style(ShowStyle.CHILL), DjBrain.parseCommand("less energy"))
        assertEquals(DjCommand.Strobe(false), DjBrain.parseCommand("no strobe please"))
        assertEquals(DjCommand.Strobe(false), DjBrain.parseCommand("No strobes!"))
        assertEquals(DjCommand.Strobe(true), DjBrain.parseCommand("strobes"))
        assertEquals(DjCommand.Colours(listOf("Ocean", "Deep sea")), DjBrain.parseCommand("make it blue"))
        assertEquals(DjCommand.Colours(listOf("Vaporwave")), DjBrain.parseCommand("vaporwave colours"))
        assertEquals(DjCommand.UseEffect(Effect.METEORS), DjBrain.parseCommand("meteors"))
        assertEquals(DjCommand.Brightness(-0.2f), DjBrain.parseCommand("too bright"))
        assertEquals(DjCommand.NextScene, DjBrain.parseCommand("switch it up"))
        assertTrue(DjBrain.parseCommand("what is the weather") is DjCommand.Unknown)
    }

    @Test fun rulesAndModelPickEffects() {
        assertTrue("STROBE_CHASE" in DjBrain.forTrack(Track("Acid Techno Session"), 0.6f).effects)
        assertTrue("LAVA" in DjBrain.forTrack(Track("lofi beats to study to"), 0.3f).effects)
        assertTrue("FIRE" in DjBrain.forTrack(Track("Enter Sandman", "Metallica", "Metal Classics"), 0.6f).effects)
        // A chill keyword on a pounding track: effects follow the style the audio chose.
        val loud = DjBrain.forTrack(Track("Piano Anthem"), 0.9f)
        assertTrue(loud.effects.none { it == "LAVA" || it == "BREATHE" })
        for (e in DjBrain.forTrack(Track("Untitled"), 0.5f).effects) Effect.valueOf(e)
        val d = DjBrain.parseAnswer("{\"style\":\"party\",\"palettes\":[\"Candy\"],\"effects\":[\"fireworks\",\"Beat chase\",\"nope\",\"strobe_chase\"]}")!!
        assertEquals(listOf("FIREWORKS", "CHASE", "STROBE_CHASE"), d.effects)
        val p = DjBrain.prompt(Track("Song", "Artist"), 0.5f, bpm = 128f)
        assertTrue(p.contains("128 BPM") && p.contains("fireworks") && p.contains("\"effects\""))
        assertTrue("prompt length ${p.length}", p.length < 1400)
    }

    @Test fun djPalettesSteerAutoShow() {
        val d = ShowDirector(3)
        d.preferredPalettes = listOf("Toxic")
        // Force many scene changes: the DJ's palette comes up often (one of ~18 would be ~2/40),
        // but it's a nudge, not a cage: Auto Show still mixes in its own colours.
        var toxic = 0
        repeat(40) { if (d.forceNext().palette.name == "Toxic") toxic++ }
        assertTrue("toxic=$toxic", toxic in 8..30)
    }

    // ---- Live DJ ----

    private val base = DjDecision(ShowStyle.CLUB, listOf("Neon", "Cyberpunk", "Ice"), "techno",
        effects = listOf("STROBE_CHASE", "COMETS", "AURORA", "FIREWORKS"))

    @Test fun forSectionVariesThroughTheSongAndKeepsItsIdentity() {
        val known = base.palettes.toSet()
        val sections = listOf(Section.GROOVE, Section.BREAKDOWN, Section.BUILD, Section.DROP, Section.PEAK)
        val picks = sections.mapIndexed { i, s -> s to DjBrain.forSection(base, s, 0.7f, 126f, turn = i) }
        for ((s, d) in picks) {
            println("${s.label}: ${d.palettes} ${d.effects}")
            assertTrue("$s has palettes", d.palettes.isNotEmpty())
            assertTrue("$s keeps a palette near the song's (${d.palettes})", d.palettes.any { it in known || DjBrainTestFamily.near(it, known) })
            d.palettes.forEach { n -> assertTrue("$n is a real palette", Palettes.all.any { it.name == n }) }
            assertTrue("$s has 2..6 effects", d.effects.size in 2..6)
            d.effects.forEach { n -> assertTrue("$n is an effect", Effect.entries.any { it.name == n }) }
            assertTrue(d.reason.startsWith(s.label))
        }
        assertTrue("palettes vary across sections", picks.map { it.second.palettes.toSet() }.toSet().size >= 3)
        assertTrue("effects vary across sections", picks.map { it.second.effects.toSet() }.toSet().size >= 4)
        // Breakdowns stay calm.
        val bd = picks.first { it.first == Section.BREAKDOWN }.second
        bd.effects.forEach { n -> assertTrue("$n is not flashy in a breakdown", Trait.FLASHY !in Effect.valueOf(n).traits) }
        // Same section, later turn: a different subset.
        val again = (1..6).map { DjBrain.forSection(base, Section.DROP, 0.8f, 126f, turn = it) }
        assertTrue("drops rotate", again.map { it.palettes.toSet() to it.effects.toSet() }.toSet().size >= 2)
    }

    @Test fun chillSongsEscalateOnARealDropOnly() {
        val chill = DjDecision(ShowStyle.CHILL, listOf("Ocean", "Aurora"), "mellow", effects = listOf("AURORA"))
        assertEquals(ShowStyle.PARTY, DjBrain.forSection(chill, Section.DROP, 0.85f).style)
        assertEquals(ShowStyle.CHILL, DjBrain.forSection(chill, Section.DROP, 0.3f).style)
        val calm = DjBrain.forSection(chill, Section.GROOVE, 0.3f)
        calm.effects.forEach { n -> assertTrue("$n is calm", Trait.FLASHY !in Effect.valueOf(n).traits && Effect.valueOf(n).energy != Energy.PEAK) }
    }

    @Test fun livePromptIsShortAndItsAnswerParses() {
        val p = DjBrain.livePrompt(Track("Strobe", "deadmau5"), Section.BUILD, 0.72f, 128f, listOf("Neon/Ice Strobe chase+Comets", "Fire/Lava Bass pulse"))
        println("live prompt (${p.length} chars):\n$p")
        assertTrue("~tokens ${p.length / 4}", p.length / 4 < 250)
        assertTrue("Build-up" in p || Section.BUILD.label in p)
        val firstFx = Effect.entries[0].name.lowercase()
        val d = DjBrain.parseAnswer("{\"palettes\":[\"ice\",\"Neon\"],\"effects\":[\"$firstFx\"],\"reason\":\"rising tension\"}", defaultStyle = ShowStyle.CLUB)!!
        assertEquals(ShowStyle.CLUB, d.style)
        assertEquals(listOf("Ice", "Neon"), d.palettes)
        assertEquals(listOf(Effect.entries[0].name), d.effects)
    }
}

/** Neighbours as the DJ sees them (one hop in its palette family map), for the identity check. */
private object DjBrainTestFamily {
    fun near(p: String, song: Set<String>): Boolean {
        // forSection draws its "identity" palette from the song's palettes and their neighbours;
        // re-run it with the song itself to learn the neighbour set without reaching into private data.
        val all = (0..40).flatMap { t -> DjBrain.forSection(DjDecision(ShowStyle.CLUB, song.toList(), ""), Section.GROOVE, 0.5f, turn = t).palettes }
        return p in all
    }
}
