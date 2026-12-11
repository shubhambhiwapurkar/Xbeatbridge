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
        // Force many scene changes: most must use the DJ's palette.
        var toxic = 0
        repeat(40) { if (d.forceNext().palette.name == "Toxic") toxic++ }
        assertTrue("toxic=$toxic", toxic >= 15)
    }
}
