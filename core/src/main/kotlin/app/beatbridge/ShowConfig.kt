package app.beatbridge

import app.beatbridge.devices.DeviceKind
import java.util.concurrent.CopyOnWriteArrayList

enum class OutputMode { SOUND_SYNC, DDP }

/** How the show spreads over several lights. */
enum class SwarmLayout(val label: String, val blurb: String) {
    SAME("Same", "Every light runs the show on its own."),
    SPAN("One big light", "All lights together form one long strip, in the order listed."),
    ROLES("Roles", "Strips get the detail; bulbs, panels and screens get a wash that pulses with the music."),
}

/**
 * One light in the show: a WLED, a Hue bridge's entertainment area, a Govee strip, a screen…
 * [leds] is the number of pixels BeatBridge renders for it (LEDs, zones, segments, panels or
 * channels). [props] holds kind-specific settings and tokens (see each output for its keys).
 */
class Device(
    @Volatile var name: String,
    @Volatile var host: String,
    @Volatile var leds: Int = 60,
    @Volatile var enabled: Boolean = true,
    @Volatile var kind: DeviceKind = DeviceKind.WLED,
    props: Map<String, String> = emptyMap(),
) {
    val props = java.util.concurrent.ConcurrentHashMap(props)
    @Volatile var online = false
    @Volatile var hasAudioReactive = false
    /** Plain-English problem with this light (not paired, not answering…), or null. Not saved. */
    @Volatile var error: String? = null
    /** Stable key: kind + host (+ Hue area / OpenRGB index so one host can hold several). */
    val id: String get() = "${kind.name}:$host" + (props["sub"]?.let { "#$it" } ?: "")
}

/**
 * Everything that describes the show, shared by the Android app, the desktop app and the
 * remote-control API. Fields are volatile because the UI, network and audio threads all
 * read them; the show picks changes up on the next frame.
 *
 * [toMap]/[applyMap] give a flat key → value view used for saving settings and for the
 * remote API, so all three speak the same keys.
 */
open class ShowConfig {
    val devices = CopyOnWriteArrayList<Device>()

    @Volatile var outputMode = OutputMode.DDP
    /** How the show spreads over several lights. */
    @Volatile var swarmLayout = SwarmLayout.ROLES
    @Volatile var multicast = true
    @Volatile var delayMs = 200
    @Volatile var sensitivity = 0.5f
    @Volatile var brightness = 0.85f

    @Volatile var autoShow = true
    @Volatile var showStyle = ShowStyle.CONCERT
    @Volatile var allowStrobe = true

    @Volatile var effect = Effect.SPECTRUM
    @Volatile var palette: Palette = Palettes.byName("Sunset")
    @Volatile var mirror = true
    @Volatile var flip = false
    @Volatile var speed = 0.5f            // slider 0..1 → 0.25x..2.5x
    @Volatile var blur = 0.3f
    @Volatile var trails = 0.4f
    @Volatile var richColors = true
    @Volatile var paletteShift = 0f

    /** Auto Show may split long strips into zones running different effects. */
    /**
     * Game mode (experimental): instead of a music show, react to what happens in a game:
     * gunshots, explosions, engines (speed bar), sirens, and the game's own music.
     */
    @Volatile var gameMode = false

    @Volatile var autoZones = true
    /** Manual mode: zone layout and second effect (null = BeatBridge picks a matching one). */
    @Volatile var zoneLayout = ZoneLayout.WHOLE
    @Volatile var effect2: Effect? = null

    @Volatile var wledFx = -1
    @Volatile var wledPal = -1

    @Volatile var batterySaver = false
    /** Set by the AI DJ for the current song (not saved): Auto Show favours these palettes. */
    @Volatile var djPalettes: List<String> = emptyList()
    /** Set by the AI DJ for the current song (not saved): Auto Show favours these effects (Effect names). */
    @Volatile var djEffects: List<String> = emptyList()

    fun speedMultiplier() = 0.25f + speed * speed * 2.25f

    // ---- convenience for single-device front ends (the phone) -------------------------------

    // These address the first WLED: the phone's WLED effects, palettes and controller screens.

    private fun firstWled(): Device? = devices.firstOrNull { it.kind == DeviceKind.WLED }
    private fun primary(): Device = firstWled() ?: Device("", "", 60).also { devices.add(0, it) }

    var wledIp: String
        get() = firstWled()?.host ?: ""
        set(v) { primary().host = v.trim() }
    var deviceName: String
        get() = firstWled()?.name ?: ""
        set(v) { primary().name = v }
    var ledCount: Int
        get() = firstWled()?.leds ?: 60
        set(v) { primary().leds = v.coerceIn(1, 4096) }

    /** Devices that take part in the show. */
    fun showDevices(): List<Device> = devices.filter { it.enabled && it.host.isNotBlank() }

    // ---- flat key/value view ----------------------------------------------------------------

    open fun toMap(): MutableMap<String, Any?> = linkedMapOf(
        "outputMode" to outputMode.name,
        "swarmLayout" to swarmLayout.name,
        "multicast" to multicast,
        "delayMs" to delayMs,
        "sensitivity" to sensitivity,
        "brightness" to brightness,
        "autoShow" to autoShow,
        "showStyle" to showStyle.name,
        "allowStrobe" to allowStrobe,
        "effect" to effect.name,
        "palette" to palette.name,
        "mirror" to mirror,
        "flip" to flip,
        "speed" to speed,
        "blur" to blur,
        "trails" to trails,
        "richColors" to richColors,
        "paletteShift" to paletteShift,
        "gameMode" to gameMode,
        "autoZones" to autoZones,
        "zoneLayout" to zoneLayout.name,
        "effect2" to (effect2?.name ?: ""),
        "wledFx" to wledFx,
        "wledPal" to wledPal,
        "batterySaver" to batterySaver,
    )

    /** Applies any subset of [toMap]'s keys. Unknown keys and bad values are ignored. */
    open fun applyMap(m: Map<String, Any?>) {
        for ((k, v) in m) runCatching {
            when (k) {
                "outputMode" -> outputMode = OutputMode.valueOf(v.toString())
                "swarmLayout" -> swarmLayout = SwarmLayout.valueOf(v.toString())
                "multicast" -> multicast = bool(v)
                "delayMs" -> delayMs = num(v).toInt().coerceIn(0, 1000)
                "sensitivity" -> sensitivity = unit(v)
                "brightness" -> brightness = unit(v)
                "autoShow" -> autoShow = bool(v)
                "showStyle" -> showStyle = ShowStyle.valueOf(v.toString())
                "allowStrobe" -> allowStrobe = bool(v)
                "effect" -> effect = Effect.valueOf(v.toString())
                "palette" -> palette = Palettes.byName(v.toString())
                "mirror" -> mirror = bool(v)
                "flip" -> flip = bool(v)
                "speed" -> speed = unit(v)
                "blur" -> blur = unit(v)
                "trails" -> trails = unit(v)
                "richColors" -> richColors = bool(v)
                "paletteShift" -> paletteShift = unit(v)
                "gameMode" -> gameMode = bool(v)
                "autoZones" -> autoZones = bool(v)
                "zoneLayout" -> zoneLayout = ZoneLayout.valueOf(v.toString())
                "effect2" -> effect2 = v?.toString()?.takeIf { it.isNotBlank() }?.let { Effect.valueOf(it) }
                "wledFx" -> wledFx = num(v).toInt()
                "wledPal" -> wledPal = num(v).toInt()
                "batterySaver" -> batterySaver = bool(v)
            }
        }
    }

    /** Devices as plain maps (for saving and the remote API). */
    fun devicesToList(): List<Map<String, Any?>> = devices.map {
        linkedMapOf("name" to it.name, "host" to it.host, "leds" to it.leds, "enabled" to it.enabled,
            "online" to it.online, "audioReactive" to it.hasAudioReactive,
            "kind" to it.kind.name, "props" to LinkedHashMap(it.props), "error" to it.error, "id" to it.id)
    }

    fun devicesFromList(list: List<*>) {
        devices.clear()
        for (o in list) {
            val m = o as? Map<*, *> ?: continue
            val host = m["host"]?.toString()?.trim().orEmpty()
            if (host.isEmpty()) continue
            // Saved before 4.0: no kind, which means WLED.
            val kind = m["kind"]?.toString()?.let { k -> DeviceKind.entries.firstOrNull { it.name == k } } ?: DeviceKind.WLED
            val props = (m["props"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value.toString() }.orEmpty()
            devices += Device(m["name"]?.toString().orEmpty(), host, num(m["leds"] ?: 60).toInt().coerceIn(1, 4096), m["enabled"] != false, kind, props)
        }
    }

    companion object {
        fun bool(v: Any?) = when (v) { is Boolean -> v; is Number -> v.toInt() != 0; else -> v.toString().equals("true", true) }
        fun num(v: Any?): Double = when (v) { is Number -> v.toDouble(); else -> v.toString().toDouble() }
        fun unit(v: Any?) = num(v).toFloat().coerceIn(0f, 1f)
    }
}
