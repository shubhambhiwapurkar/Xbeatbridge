package app.beatbridge

/**
 * Full remote control of a WLED: the same things the WLED app does (power, brightness,
 * colours, WLED's own effects and palettes, segments, presets, nightlight), through the
 * JSON API (https://kno.wled.ge/interfaces/json-api/). Blocking; call off the UI thread.
 *
 * Settings pages (Wi-Fi, LED setup, sync, usermods, updates) aren't in the JSON API: the apps
 * show WLED's own web pages for those (`http://<ip>/settings`), embedded.
 */
class WledSegment(
    val id: Int,
    val name: String,
    val start: Int,
    val stop: Int,
    val on: Boolean,
    val bri: Int,
    /** Up to 3 colour slots (primary, secondary, tertiary) as 0xRRGGBB. */
    val colors: List<Int>,
    val fx: Int,
    val pal: Int,
    val speed: Int,
    val intensity: Int,
    val reverse: Boolean,
    val mirror: Boolean,
    val selected: Boolean,
) {
    val length get() = (stop - start).coerceAtLeast(0)
    val label get() = name.ifBlank { "Segment ${id + 1}" }
}

class WledState(
    val on: Boolean,
    val bri: Int,
    val transition: Int,          // tenths of a second
    val preset: Int,              // -1 = none
    val nightlight: Boolean,
    val nightlightMinutes: Int,
    /** 0 = realtime data (BeatBridge's DDP) wins; 1/2 = WLED ignores realtime until it ends / reboot. */
    val liveOverride: Int,
    val segments: List<WledSegment>,
) {
    val mainSegment get() = segments.firstOrNull { it.selected } ?: segments.firstOrNull()
}

class WledDeviceInfo(
    val name: String,
    val version: String,
    val leds: Int,
    /** True while WLED shows realtime data (e.g. BeatBridge's DDP stream) instead of its own effects. */
    val live: Boolean,
    val liveSource: String,
    val wifiSignal: Int,          // %
    val uptimeSeconds: Long,
    val arch: String,
    val ip: String,
    val mac: String,
)

class WledPreset(val id: Int, val name: String, val quickLabel: String)

/** Everything a control screen needs, from one request to `/json`. */
class WledSnapshot(val state: WledState, val info: WledDeviceInfo, val effects: List<String>, val palettes: List<String>)

object WledControl {
    /** WLED's own setting pages, in the order WLED lists them. */
    val settingsPages = listOf(
        "WiFi setup" to "/settings/wifi",
        "LED preferences" to "/settings/leds",
        "2D configuration" to "/settings/2D",
        "User interface" to "/settings/ui",
        "Sync interfaces" to "/settings/sync",
        "Time & macros" to "/settings/time",
        "Usermods" to "/settings/um",
        "Security & updates" to "/settings/sec",
    )

    fun snapshot(host: String): WledSnapshot = parseSnapshot(WledApi.get(host, "/json"))

    fun state(host: String): WledState = parseState(MiniJson.parse(WledApi.get(host, "/json/state")) as Map<*, *>)

    fun presets(host: String): List<WledPreset> = parsePresets(WledApi.get(host, "/presets.json"))

    /** Sends a partial state, e.g. mapOf("on" to true). Returns WLED's new state. */
    fun set(host: String, patch: Map<String, Any?>): WledState {
        val reply = WledApi.post(host, "/json/state", MiniJson.stringify(patch + ("v" to true)))
        return runCatching { parseState(MiniJson.parse(reply) as Map<*, *>) }.getOrElse { state(host) }
    }

    fun power(host: String, on: Boolean) = set(host, mapOf("on" to on))
    fun toggle(host: String) = set(host, mapOf("on" to "t"))
    fun brightness(host: String, bri: Int) = set(host, mapOf("on" to true, "bri" to bri.coerceIn(1, 255)))
    fun preset(host: String, id: Int) = set(host, mapOf("ps" to id))
    fun nightlight(host: String, on: Boolean, minutes: Int = 30) = set(host, mapOf("nl" to mapOf("on" to on, "dur" to minutes.coerceIn(1, 255))))
    fun liveOverride(host: String, mode: Int) = set(host, mapOf("lor" to mode.coerceIn(0, 2)))
    fun reboot(host: String) { runCatching { WledApi.post(host, "/json/state", """{"rb":true}""") } }

    /** Changes one segment: keys like "on", "bri", "fx", "pal", "sx", "ix", "rev", "mi", "col". */
    fun segment(host: String, id: Int, patch: Map<String, Any?>) = set(host, mapOf("seg" to listOf(patch + ("id" to id))))

    /** Sets a segment's colour slot (0 = primary) to 0xRRGGBB. */
    fun color(host: String, segId: Int, slot: Int, rgb: Int): WledState {
        val cols = MutableList<Any?>(slot + 1) { emptyList<Int>() }   // [] leaves a slot unchanged
        cols[slot] = listOf((rgb shr 16) and 255, (rgb shr 8) and 255, rgb and 255)
        return segment(host, segId, mapOf("col" to cols, "on" to true))
    }

    // ---- parsing (public for tests) ------------------------------------------------------------

    fun parseSnapshot(json: String): WledSnapshot {
        val m = MiniJson.parse(json) as Map<*, *>
        return WledSnapshot(
            parseState(m["state"] as Map<*, *>),
            parseInfo(m["info"] as Map<*, *>),
            (m["effects"] as? List<*>).orEmpty().map { it.toString() },
            (m["palettes"] as? List<*>).orEmpty().map { it.toString() },
        )
    }

    fun parseState(m: Map<*, *>): WledState {
        val nl = m["nl"] as? Map<*, *>
        val segs = (m["seg"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }.filter { int(it["stop"], 0) > 0 || it.containsKey("len") }
        return WledState(
            on = m["on"] == true,
            bri = int(m["bri"], 128),
            transition = int(m["transition"], 7),
            preset = int(m["ps"], -1),
            nightlight = nl?.get("on") == true,
            nightlightMinutes = int(nl?.get("dur"), 60),
            liveOverride = int(m["lor"], 0),
            segments = segs.mapIndexed { i, s -> parseSegment(s, i) },
        )
    }

    private fun parseSegment(s: Map<*, *>, index: Int): WledSegment {
        val start = int(s["start"], 0)
        val stop = if (s.containsKey("stop")) int(s["stop"], 0) else start + int(s["len"], 0)
        val cols = (s["col"] as? List<*>).orEmpty().map { c ->
            when (c) {
                is List<*> -> c.take(3).map { int(it, 0) and 255 }.let { if (it.size == 3) (it[0] shl 16) or (it[1] shl 8) or it[2] else 0 }
                is String -> c.removePrefix("#").take(6).toIntOrNull(16) ?: 0     // hex form ("FF8800")
                else -> 0
            }
        }
        return WledSegment(
            id = int(s["id"], index), name = s["n"]?.toString().orEmpty(), start = start, stop = stop,
            on = s["on"] != false, bri = int(s["bri"], 255), colors = cols,
            fx = int(s["fx"], 0), pal = int(s["pal"], 0), speed = int(s["sx"], 128), intensity = int(s["ix"], 128),
            reverse = s["rev"] == true, mirror = s["mi"] == true, selected = s["sel"] == true,
        )
    }

    fun parseInfo(m: Map<*, *>): WledDeviceInfo {
        val leds = m["leds"] as? Map<*, *>
        val wifi = m["wifi"] as? Map<*, *>
        return WledDeviceInfo(
            name = m["name"]?.toString() ?: "WLED", version = m["ver"]?.toString() ?: "?",
            leds = int(leds?.get("count"), 0), live = m["live"] == true, liveSource = m["lm"]?.toString().orEmpty(),
            wifiSignal = int(wifi?.get("signal"), 0), uptimeSeconds = int(m["uptime"], 0).toLong(),
            arch = m["arch"]?.toString().orEmpty(), ip = m["ip"]?.toString().orEmpty(), mac = m["mac"]?.toString().orEmpty(),
        )
    }

    /** /presets.json: {"0":{}, "1":{"n":"Party","ql":"🎉",...}, ...}; playlists included. */
    fun parsePresets(json: String): List<WledPreset> {
        val m = MiniJson.parse(json) as? Map<*, *> ?: return emptyList()
        return m.mapNotNull { (k, v) ->
            val id = k.toString().toIntOrNull() ?: return@mapNotNull null
            val p = v as? Map<*, *> ?: return@mapNotNull null
            if (id == 0 || p.isEmpty()) return@mapNotNull null
            WledPreset(id, p["n"]?.toString()?.ifBlank { null } ?: "Preset $id", p["ql"]?.toString().orEmpty())
        }.sortedBy { it.id }
    }

    private fun int(v: Any?, def: Int): Int = when (v) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull() ?: def
        else -> def
    }
}
