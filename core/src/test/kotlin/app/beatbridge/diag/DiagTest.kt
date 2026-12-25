package app.beatbridge.diag

import app.beatbridge.*
import org.junit.Test

class DiagTest {
    @Test fun dropDiag() {
        for (hop in listOf(1024, 512)) {
            val (s, _) = Synth.song()
            val d = ShowDirector(seed = 1L)
            val fields = listOf("sinceGap", "quietTime", "sectionBass", "fast", "slow", "mid", "sinceSnare").associateWith {
                ShowDirector::class.java.getDeclaredField(it).apply { isAccessible = true }
            }
            var lastT = 0f
            var prev = d.section
            println("=== hop $hop")
            for ((t, f) in s.analyse(AudioAnalyzer(48000, hopSize = hop))) {
                val dt = (t - lastT).coerceIn(0.001f, 0.1f); lastT = t
                d.update(f, dt)
                if (t in 63.0f..65.0f && (f.kick > 0f || f.snare > 0f || d.section != prev)) {
                    println("%.3f %s kick=%.2f sn=%.2f bass=%.2f vol=%.0f ".format(t, d.section, f.kick, f.snare, f.bass, f.volumeSmooth) +
                        fields.entries.joinToString(" ") { "${it.key}=%.2f".format(it.value.getFloat(d)) })
                }
                prev = d.section
            }
        }
    }
}
