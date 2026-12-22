package app.beatbridge.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.beatbridge.AudioFrame
import app.beatbridge.Brain
import app.beatbridge.BrainEvent
import app.beatbridge.BrainFeed
import app.beatbridge.BrainSnapshot
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Renders the Brain card with a fake show to PNGs in desktop/build/preview/ to check how it looks. */
class BrainRenderTest {
    private fun fakeFeed(): Pair<BrainFeed, Brain> {
        val feed = BrainFeed()
        val brain = Brain()
        val bands = 32
        for (i in 0 until 200) {
            val t = i / 47f
            val beat = i % 23 == 0
            val sinceBeat = (i % 23) / 23f
            val mel = FloatArray(bands) { b ->
                val x = b / (bands - 1f)
                val kick = if (x < 0.2f) exp(-sinceBeat * 5f) * (1f - x * 3f) else 0f
                val pad = 0.35f + 0.25f * sin(2 * PI * (x * 2 + t * 0.3)).toFloat()
                val hats = if (x > 0.75f && (i % 12) < 3) 0.8f else 0f
                (kick + pad * (0.5f + 0.5f * sin(t * 0.7f)) + hats).coerceIn(0f, 1f)
            }
            val chroma = FloatArray(12) { k -> listOf(0.9f, 0.1f, 0.3f, 0.1f, 0.6f, 0.2f, 0.1f, 0.7f, 0.1f, 0.45f, 0.1f, 0.2f)[k] }
            val energy = (0.35f + 0.5f * (i / 200f) + 0.1f * exp(-sinceBeat * 6f)).coerceIn(0f, 1f)
            val snap = BrainSnapshot(
                bpm = 124f, tempoConfidence = 0.6f, section = "Drop", energy = energy,
                kick = if (beat) 1f else 0f, snare = if (i % 46 == 23) 0.9f else 0f, hat = if (i % 12 == 0) 0.6f else 0f,
                key = "A minor", mel = mel, chroma = chroma,
                look = "Bass paints a violet spectrum out from the centre; every kick fires white comets to the ends",
                layers = listOf("Mel spectrum, mirrored from the centre · Violet / pink", "Comets on the kick · white, fast", "Sparkles on the hi-hats"),
                modulations = listOf("kick → comet speed" to 0.82f, "bass → spectrum width" to 0.64f, "hats → sparkle density" to 0.35f, "energy → brightness" to energy),
            )
            val f = AudioFrame(
                timeNanos = (t * 1e9).toLong(), bands = IntArray(16) { (mel[it * 2] * 254).toInt() }, volumeRaw = energy * 255, volumeSmooth = energy * 255,
                beat = beat, majorPeakHz = 110f, peakMagnitude = 400f, bass = 0.6f, mid = 0.4f, high = 0.3f,
                bpm = 124f, tempoConfidence = 0.6f, beatPhase = sinceBeat, beatInBar = (i / 23) % 4,
            )
            feed.push(f, snap)
        }
        brain.log("Groove: slow violet waves across all lights", "Steady beat at 124 BPM, mid energy", BrainEvent.Kind.LOOK)
        brain.log("Asked the AI DJ for the build-up", "Song: “Strobe” by deadmau5. Energy 0.62, 128 BPM. Suggest palettes and effects for the build-up…", BrainEvent.Kind.DJ)
        brain.log("AI DJ answered", "style CLUB · palettes Vaporwave, Neon · effects COMETS, SPECTRUM", BrainEvent.Kind.DJ)
        brain.log("Build-up: speeding the waves up and tightening the colours", "Energy has risen for 8 bars and the snare rolls are getting denser", BrainEvent.Kind.SECTION)
        brain.log("Dip to black for one beat", "Pre-drop: the music cut out", BrainEvent.Kind.MOVE)
        brain.log("Drop — kick now fires white comets from the centre across all 4 lights", "Energy jumped 40 % on the downbeat after the build-up", BrainEvent.Kind.SECTION)
        return feed to brain
    }

    private fun render(name: String, widthDp: Int, heightDp: Int) {
        val (feed, brain) = fakeFeed()
        val density = 2f
        val scene = ImageComposeScene((widthDp * density).toInt(), (heightDp * density).toInt(), Density(density)) {
            MaterialTheme(colorScheme = beatBridgeColors) {
                Box(Modifier.fillMaxSize().background(C.bg).padding(16.dp)) {
                    BrainContent(feed, brain, "", 1, nowMs = System.currentTimeMillis() + 4000)
                }
            }
        }
        val img = scene.render()
        val png = img.encodeToData(EncodedImageFormat.PNG)!!.bytes
        val out = File("build/preview/$name.png").apply { parentFile.mkdirs() }
        out.writeBytes(png)
        scene.close()
        assertTrue(png.size > 10_000)
        println("wrote ${out.absolutePath}")
    }

    @Test fun wide() = render("brain_wide", 900, 1100)
    @Test fun phone() = render("brain_phone", 400, 1250)
}
