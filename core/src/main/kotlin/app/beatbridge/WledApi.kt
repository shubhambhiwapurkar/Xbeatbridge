package app.beatbridge

import java.net.HttpURLConnection
import java.net.URL

class WledInfo(
    val name: String,
    val version: String,
    val ledCount: Int,
    val hasAudioReactive: Boolean,
    val arch: String,
)

/**
 * Blocking calls to WLED's JSON API (https://kno.wled.ge/interfaces/json-api/).
 * Call from a background thread; front ends wrap these in their own async helpers.
 */
object WledApi {
    /** WLED sound reactive effects for 1D strips, grouped by how intense they feel. */
    val soundEffects: Map<Energy, List<String>> = mapOf(
        Energy.CALM to listOf("Plasmoid", "Midnoise", "Noisemove", "Blurz", "Noisefire", "Waterfall"),
        Energy.GROOVE to listOf(
            "Freqwave", "Freqmatrix", "Gravimeter", "Noisemeter", "Rocktaves", "Pixelwave",
            "Matripix", "Juggles", "Freqpixels", "Freqmap",
        ),
        Energy.PEAK to listOf("Gravcenter", "Gravcentric", "Ripple Peak", "Puddlepeak", "Puddles", "DJ Light", "Pixels", "Gravfreq"),
    )

    fun info(host: String): WledInfo {
        val j = MiniJson.parse(get(host, "/json/info")) as Map<*, *>
        val leds = j["leds"] as Map<*, *>
        return WledInfo(
            name = j["name"]?.toString() ?: "WLED",
            version = j["ver"]?.toString() ?: "?",
            ledCount = (leds["count"] as Number).toInt(),
            hasAudioReactive = (j["u"] as? Map<*, *>)?.containsKey("AudioReactive") == true,
            arch = j["arch"]?.toString() ?: "",
        )
    }

    /** Effect names; index = WLED effect id. */
    fun effects(host: String): List<String> = (MiniJson.parse(get(host, "/json/effects")) as List<*>).map { it.toString() }

    /** Palette names; index = WLED palette id. */
    fun palettes(host: String): List<String> = (MiniJson.parse(get(host, "/json/palettes")) as List<*>).map { it.toString() }

    /** Sets effect and/or palette on the selected segments, fading over [fade] seconds. */
    fun setEffect(host: String, fx: Int?, pal: Int?, fade: Float = 0.7f) {
        val seg = LinkedHashMap<String, Any?>()
        if (fx != null) seg["fx"] = fx
        if (pal != null) seg["pal"] = pal
        post(host, "/json/state", MiniJson.stringify(mapOf("on" to true, "seg" to seg, "transition" to (fade * 10).toInt())))
    }

    fun setBrightness(host: String, bri: Int) {
        post(host, "/json/state", MiniJson.stringify(mapOf("on" to true, "bri" to bri.coerceIn(1, 255))))
    }

    /** WLED's palettes worth using in a show (skips the colour-slot ones at the start). */
    fun showPaletteIds(names: List<String>): List<Int> =
        names.indices.filter { i -> val n = names[i]; i >= 6 && !n.startsWith("*") && n != "Default" }

    fun get(host: String, path: String): String {
        val c = URL("http://${host.trim()}$path").openConnection() as HttpURLConnection
        c.connectTimeout = 2500; c.readTimeout = 3000
        return try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
    }

    fun post(host: String, path: String, body: String): String {
        val c = URL("http://${host.trim()}$path").openConnection() as HttpURLConnection
        c.connectTimeout = 2500; c.readTimeout = 3000
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        try {
            c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }
}
