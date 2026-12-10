package app.beatbridge

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class WledInfo(
    val name: String,
    val version: String,
    val ledCount: Int,
    val hasAudioReactive: Boolean,
    val arch: String,
)

class FoundDevice(val name: String, val host: String)

/** Talks to WLED's JSON API, off the main thread. Callbacks run on the main thread. */
object WledClient {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** WLED sound reactive effects for 1D strips, grouped by how intense they feel. */
    val soundEffects: Map<Energy, List<String>> = mapOf(
        Energy.CALM to listOf("Plasmoid", "Midnoise", "Noisemove", "Blurz", "Noisefire", "Waterfall"),
        Energy.GROOVE to listOf(
            "Freqwave", "Freqmatrix", "Gravimeter", "Noisemeter", "Rocktaves", "Pixelwave",
            "Matripix", "Juggles", "Freqpixels", "Freqmap",
        ),
        Energy.PEAK to listOf("Gravcenter", "Gravcentric", "Ripple Peak", "Puddlepeak", "Puddles", "DJ Light", "Pixels", "Gravfreq"),
    )

    fun info(ip: String, cb: (Result<WledInfo>) -> Unit) = io.execute {
        val r = runCatching {
            val j = JSONObject(get(ip, "/json/info"))
            WledInfo(
                name = j.optString("name", "WLED"),
                version = j.optString("ver", "?"),
                ledCount = j.getJSONObject("leds").getInt("count"),
                hasAudioReactive = j.optJSONObject("u")?.has("AudioReactive") == true,
                arch = j.optString("arch", ""),
            )
        }
        main.post { cb(r) }
    }

    /** Effect names, index = WLED effect id. */
    fun effects(ip: String, cb: (Result<List<String>>) -> Unit) = io.execute {
        val r = runCatching { names(JSONArray(get(ip, "/json/effects"))) }
        main.post { cb(r) }
    }

    /** Palette names, index = WLED palette id. */
    fun palettes(ip: String, cb: (Result<List<String>>) -> Unit) = io.execute {
        val r = runCatching { names(JSONArray(get(ip, "/json/palettes"))) }
        main.post { cb(r) }
    }

    /** Set effect and/or palette on the selected segments; [fade] in seconds. */
    fun setEffect(ip: String, fx: Int?, pal: Int?, fade: Float = 0.7f, cb: ((Boolean) -> Unit)? = null) = io.execute {
        val seg = JSONObject()
        if (fx != null) seg.put("fx", fx)
        if (pal != null) seg.put("pal", pal)
        val body = JSONObject().put("on", true).put("seg", seg).put("transition", (fade * 10).toInt())
        val ok = runCatching { post(ip, "/json/state", body.toString()) }.isSuccess
        if (cb != null) main.post { cb(ok) }
    }

    fun setBrightness(ip: String, bri: Int) = io.execute {
        runCatching { post(ip, "/json/state", JSONObject().put("on", true).put("bri", bri.coerceIn(1, 255)).toString()) }
    }

    /** Names of WLED's colour palettes worth using in a show (skips the colour-slot ones). */
    fun showPaletteIds(names: List<String>): List<Int> =
        names.indices.filter { i -> val n = names[i]; i >= 6 && !n.startsWith("*") && n != "Default" }

    private fun names(a: JSONArray) = List(a.length()) { a.optString(it) }

    private fun get(ip: String, path: String): String {
        val c = URL("http://${ip.trim()}$path").openConnection() as HttpURLConnection
        c.connectTimeout = 2500; c.readTimeout = 3000
        return try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
    }

    private fun post(ip: String, path: String, body: String): String {
        val c = URL("http://${ip.trim()}$path").openConnection() as HttpURLConnection
        c.connectTimeout = 2500; c.readTimeout = 3000
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        try {
            c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    /**
     * Finds WLED devices on the Wi-Fi through mDNS (WLED advertises "_wled._tcp").
     * Calls [onFound] for each device and [onDone] after [seconds].
     */
    fun discover(ctx: Context, seconds: Int, onFound: (FoundDevice) -> Unit, onDone: () -> Unit) {
        val nsd = ctx.getSystemService(NsdManager::class.java)
        val pending = ArrayDeque<NsdServiceInfo>()
        var resolving = false
        val seen = HashSet<String>()

        fun resolveNext() {
            if (resolving) return
            val next = pending.removeFirstOrNull() ?: return
            resolving = true
            @Suppress("DEPRECATION")
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(s: NsdServiceInfo, code: Int) {
                    main.post { resolving = false; resolveNext() }
                }
                override fun onServiceResolved(s: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val host = s.host?.hostAddress
                    main.post {
                        resolving = false
                        if (host != null && seen.add(host)) onFound(FoundDevice(s.serviceName, host))
                        resolveNext()
                    }
                }
            })
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, code: Int) {}
            override fun onStopDiscoveryFailed(t: String, code: Int) {}
            override fun onServiceLost(s: NsdServiceInfo) {}
            override fun onServiceFound(s: NsdServiceInfo) {
                main.post { pending.addLast(s); resolveNext() }
            }
        }
        runCatching { nsd.discoverServices("_wled._tcp", NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { main.post(onDone); return }
        main.postDelayed({
            runCatching { nsd.stopServiceDiscovery(listener) }
            onDone()
        }, seconds * 1000L)
    }
}
