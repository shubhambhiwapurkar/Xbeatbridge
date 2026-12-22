package app.beatbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrainFeedTest {
    private fun frame(v: Int, beat: Boolean = false) = AudioFrame(0, IntArray(16) { v }, 100f, 120f, beat, 100f, 0f, 0f, 0f, 0f, kick = if (beat) 1f else 0f)

    @Test fun spectrogramScrollsNewestRight() {
        val f = BrainFeed(columns = 10)
        f.push(frame(254), null)
        f.push(frame(0), null)
        val px = IntArray(10 * 16)
        assertTrue(f.spectrogramPixels(px))
        assertEquals(BrainStyle.heat(0f), px[9])          // newest column (silent) on the right
        assertEquals(BrainStyle.heat(1f), px[8])          // the loud one just before it
        assertEquals(BrainStyle.heat(0f), px[0])          // not filled yet
    }

    @Test fun usesMelFromTheSnapshotAndDecaysDrums() {
        val f = BrainFeed(columns = 8)
        f.push(frame(0, beat = true), BrainSnapshot(mel = FloatArray(24) { 0.5f }, energy = 0.7f))
        assertEquals(24, f.rows)
        assertEquals(0.7f, f.energy, 1e-6f)
        assertEquals(1f, f.kick, 1e-6f)
        f.push(frame(0), BrainSnapshot(mel = FloatArray(24)))
        assertTrue(f.kick in 0.5f..0.95f)
    }

    @Test fun sceneWatcherFillsTheFeedOnlyWhenTheShowIsSilent() {
        val b = Brain()
        val w = SceneWatcher()
        w.observe(b, "Groove — Waves")
        w.observe(b, "Groove — Waves")
        assertEquals(1, b.events().size)
        b.log("Drop: comets", "energy jumped", BrainEvent.Kind.SECTION)
        w.observe(b, "Drop — Comets")
        assertEquals(2, b.events().size)                  // the engine logged it already
    }

    @Test fun apiListsNewestFirst() {
        val b = Brain()
        b.log("one", kind = BrainEvent.Kind.LOOK); b.log("two", kind = BrainEvent.Kind.DJ)
        @Suppress("UNCHECKED_CAST")
        val ev = BrainApi.json(b)["events"] as List<Map<String, Any?>>
        assertEquals("two", ev[0]["text"]); assertEquals("AI DJ", ev[0]["label"])
        assertTrue(MiniJson.stringify(BrainApi.json(b)).contains("\"events\""))
        assertEquals("a b c…", BrainStyle.excerpt("a  b\nc dddddddd", 6))
    }
}

class SceneWatcherTest {
    @Test fun keepsLoggingItsOwnScenes() {
        val b = Brain(); val w = SceneWatcher()
        for (s in listOf("A", "B", "C")) w.observe(b, s)
        assertEquals(3, b.events().size)
    }
}
