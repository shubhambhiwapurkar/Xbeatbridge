package app.beatbridge

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Tempo, beat-clock and drum detection against synthetic songs with known hit times. */
class AnalysisTest {
    private fun near(t: Float, list: List<Float>, tol: Float) = list.any { abs(it - t) <= tol }

    /** Fraction of [truth] hits that were detected (within [tol] s), and fraction of detections that were real. */
    private fun score(found: List<Float>, truth: List<Float>, tol: Float, from: Float): Pair<Float, Float> {
        val tr = truth.filter { it > from && it < (truth.lastOrNull() ?: 0f) - 0.3f }
        val fd = found.filter { it > from && it < (truth.lastOrNull() ?: 0f) - 0.3f }
        val recall = tr.count { near(it, fd, tol) }.toFloat() / tr.size.coerceAtLeast(1)
        val precision = fd.count { near(it, tr, tol) }.toFloat() / fd.size.coerceAtLeast(1)
        return recall to precision
    }

    private fun report(name: String, frames: List<Pair<Float, AudioFrame>>) {
        val last = frames.last().second
        println("$name: bpm=${"%.1f".format(last.bpm)} conf=${"%.2f".format(last.tempoConfidence)}")
    }

    @Test fun findsTempoAndLocksTheBeatOnHouse() {
        for (bpm in listOf(100f, 124f, 128f, 140f)) {
            val (s, truth) = Synth.house(bpm, 30f)
            val frames = s.analyse()
            report("house $bpm", frames)
            val late = frames.filter { it.first > 10f }.map { it.second }
            val avgBpm = late.map { it.bpm }.average().toFloat()
            assertTrue("tempo for $bpm: got $avgBpm", abs(avgBpm - bpm) < 2f)
            assertTrue("confident at $bpm: ${late.last().tempoConfidence}", late.last().tempoConfidence > BeatTracker.CONFIDENT)
            val beats = frames.filter { it.second.beat }.map { it.first }
            val (rec, prec) = score(beats, truth.getValue("kick"), 0.06f, 10f)
            println("  beats on kicks: recall=$rec precision=$prec")
            assertTrue("beats land on kicks at $bpm (recall $rec, precision $prec)", rec > 0.9f && prec > 0.9f)
        }
    }

    @Test fun hearsKickSnareAndHatsSeparately() {
        val (s, truth) = Synth.house(124f, 20f)
        val frames = s.analyse()
        for ((name, pick) in listOf<Pair<String, (AudioFrame) -> Float>>("kick" to { it.kick }, "snare" to { it.snare }, "hat" to { it.hat })) {
            val found = frames.filter { pick(it.second) > 0f }.map { it.first }
            val (rec, prec) = score(found, truth.getValue(name), 0.05f, 2f)
            println("$name: recall=$rec precision=$prec (${found.size} found)")
            assertTrue("$name recall $rec", rec > 0.85f)
            assertTrue("$name precision $prec", prec > 0.8f)
        }
    }

    @Test fun findsTheDownbeatOnARockBeat() {
        val (s, truth) = Synth.rock(110f, 40f)
        val frames = s.analyse()
        report("rock 110", frames)
        val downs = frames.filter { it.second.downbeat }.map { it.first }
        val beats = frames.filter { it.second.beat }.map { "%.2f/%d".format(it.first, it.second.beatInBar) }
        println("bars: " + truth.getValue("bar").filter { it in 20f..26f }.joinToString { "%.2f".format(it) })
        println("beats: " + beats.filter { it.substringBefore('/').toFloat() in 20f..26f }.joinToString())
        val (rec, prec) = score(downs, truth.getValue("bar"), 0.07f, 15f)
        println("downbeats: recall=$rec precision=$prec")
        assertTrue("downbeats (recall $rec, precision $prec)", rec > 0.8f && prec > 0.8f)
    }

    @Test fun brightnessRisesWithARiser() {
        val s = Synth(48000, 12f)
        s.riser(1f, 10f, 0.02f, 0.4f)
        val frames = s.analyse()
        val early = frames.filter { it.first in 2f..3f }.map { it.second.brightness }.average()
        val late = frames.filter { it.first in 9.5f..10.5f }.map { it.second.brightness }.average()
        println("brightness early=$early late=$late")
        assertTrue("riser gets brighter ($early → $late)", late > early + 0.2)
    }

    @Test fun silenceHasNoBeats() {
        val s = Synth(48000, 10f)
        val frames = s.analyse()
        assertTrue(frames.none { it.second.beat || it.second.kick > 0f || it.second.snare > 0f || it.second.hat > 0f })
    }
}
