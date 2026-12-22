package app.beatbridge.devices

/** Every kind of light BeatBridge can drive. */
enum class DeviceKind { WLED, ARTNET, SACN, GOVEE, LIFX, YEELIGHT, NANOLEAF, HUE, OPENRGB, SCREEN }

/**
 * One connected light. The show calls [send] from its own thread up to ~90 times a second.
 * Implementations must never block there: do network I/O on their own thread (or with plain
 * non-blocking UDP sends), keep only the newest frame, and rate-limit internally to what the
 * device can take. Reconnect and keep-alive are the output's own job.
 */
interface LightOutput {
    /** Short plain-English state for the UI: "" when fine, else e.g. "Connecting…" or an error. */
    val status: String
    val online: Boolean
    /** [rgb] holds 3 bytes (R, G, B) per pixel for [pixels] pixels. */
    fun send(rgb: ByteArray, pixels: Int)
    fun close()
}

/** A light found on the network. [props] carry kind-specific data (tokens, ids, universe, zones). */
data class FoundDevice(
    val kind: DeviceKind,
    val name: String,
    val host: String,
    val leds: Int,
    val props: Map<String, String> = emptyMap(),
)
