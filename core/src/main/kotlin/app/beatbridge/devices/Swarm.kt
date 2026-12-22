package app.beatbridge.devices

import app.beatbridge.Device
import app.beatbridge.SwarmLayout
import kotlin.math.exp
import kotlin.math.pow

/** What a canvas is for, so the engine can render it differently. */
enum class CanvasRole {
    /** One device's own strip (SAME layout). */
    DEVICE,
    /** All devices joined into one long strip (SPAN layout). */
    SPAN,
    /** A strip in ROLES layout: the detailed, moving part of the show. */
    DETAIL,
    /** Bulbs, panels and screens in ROLES layout: broad colour that pulses with the music. */
    WASH,
}

/** Something the show renders: [pixels] RGB pixels. */
data class Canvas(val id: String, val pixels: Int, val role: CanvasRole)

/** Device [deviceId] shows canvas [canvasId] pixels [start] until [start] + [width], resampled to its own [pixels]. */
data class Slice(val deviceId: String, val canvasId: String, val start: Int, val width: Int, val pixels: Int) {
    /** True when canvas pixels map 1:1 onto the device's pixels. */
    val direct: Boolean get() = width == pixels
}

class SwarmPlan(val canvases: List<Canvas>, val slices: List<Slice>) {
    fun canvas(id: String) = canvases.first { it.id == id }
}

/**
 * Spreads the show over many lights. [plan] turns the device list and [SwarmLayout] into
 * canvases to render and slices that say which part of which canvas each device shows;
 * [Resampler] cuts a device's slice out of a canvas.
 */
object Swarm {
    /** Canvas pixels a light with fewer pixels than this takes up in a shared canvas, so it averages a patch, not one pixel. */
    const val MIN_SHARED_WIDTH = 8

    /** Bulbs, a few panels or zones, single-colour Yeelights and Hue bulbs are lit as a wash, not as a strip. */
    fun isAmbient(d: Device): Boolean = d.kind == DeviceKind.YEELIGHT || d.kind == DeviceKind.HUE || d.leds < 8

    fun plan(devices: List<Device>, layout: SwarmLayout): SwarmPlan {
        val canvases = ArrayList<Canvas>()
        val slices = ArrayList<Slice>()
        fun own(d: Device, role: CanvasRole) {
            val id = "dev:${d.id}"
            canvases += Canvas(id, d.leds, role)
            slices += Slice(d.id, id, 0, d.leds, d.leds)
        }
        fun shared(id: String, list: List<Device>, role: CanvasRole) {
            if (list.isEmpty()) return
            var x = 0
            for (d in list) {
                val w = if (d.leds < MIN_SHARED_WIDTH) MIN_SHARED_WIDTH else d.leds
                slices += Slice(d.id, id, x, w, d.leds)
                x += w
            }
            canvases += Canvas(id, x, role)
        }
        when {
            devices.size <= 1 || layout == SwarmLayout.SAME -> devices.forEach { own(it, CanvasRole.DEVICE) }
            layout == SwarmLayout.SPAN -> shared("span", devices, CanvasRole.SPAN)
            else -> {
                val (wash, detail) = devices.partition { isAmbient(it) }
                detail.forEach { own(it, CanvasRole.DETAIL) }
                shared("wash", wash, CanvasRole.WASH)
            }
        }
        return SwarmPlan(canvases, slices)
    }

    /** A cheap key that changes whenever [plan] would. */
    fun signature(devices: List<Device>, layout: SwarmLayout): String =
        layout.name + devices.joinToString("|") { "${it.id}/${it.leds}/${it.kind}" }
}

/**
 * Cuts one device's slice out of a canvas. A 1:1 slice is copied. Otherwise each device pixel
 * gets the average of its share of the slice in linear light (sRGB decoded with gamma 2.2, so
 * red + blue doesn't turn muddy), smoothed over time: fast rise (τ 15 ms) and a slower fall
 * (τ 90 ms), so bulbs that update 10–20 times a second still feel the hits without flicker.
 */
class Resampler(val slice: Slice) {
    private val out = ByteArray(slice.pixels * 3)
    private val state = FloatArray(slice.pixels * 3)

    fun apply(canvas: ByteArray, dt: Float): ByteArray {
        val s = slice
        if (s.direct) {
            System.arraycopy(canvas, s.start * 3, out, 0, minOf(out.size, canvas.size - s.start * 3))
            return out
        }
        val rise = 1f - exp(-dt / 0.015f)
        val fall = 1f - exp(-dt / 0.09f)
        for (p in 0 until s.pixels) {
            val a = s.start + p * s.width / s.pixels
            val b = (s.start + (p + 1) * s.width / s.pixels).coerceAtLeast(a + 1)
            for (c in 0 until 3) {
                var sum = 0f
                for (i in a until b) sum += LIN[canvas[i * 3 + c].toInt() and 0xFF]
                val target = sum / (b - a)
                val k = p * 3 + c
                val cur = state[k]
                state[k] = cur + (target - cur) * (if (target > cur) rise else fall)
                out[k] = encode(state[k])
            }
        }
        return out
    }

    companion object {
        private val LIN = FloatArray(256) { (it / 255f).pow(2.2f) }
        private fun encode(v: Float): Byte = (v.coerceIn(0f, 1f).pow(1f / 2.2f) * 255f + 0.5f).toInt().toByte()
    }
}
