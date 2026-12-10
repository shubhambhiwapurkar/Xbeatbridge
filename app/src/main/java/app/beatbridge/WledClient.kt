package app.beatbridge

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

class FoundDevice(val name: String, val host: String, val port: Int = 80)

/** Async wrappers around the shared [WledApi]. Callbacks run on the main thread. */
object WledClient {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    val soundEffects get() = WledApi.soundEffects
    fun showPaletteIds(names: List<String>) = WledApi.showPaletteIds(names)

    fun info(ip: String, cb: (Result<WledInfo>) -> Unit) = io.execute {
        val r = runCatching { WledApi.info(ip) }
        main.post { cb(r) }
    }

    /** Effect names, index = WLED effect id. */
    fun effects(ip: String, cb: (Result<List<String>>) -> Unit) = io.execute {
        val r = runCatching { WledApi.effects(ip) }
        main.post { cb(r) }
    }

    /** Palette names, index = WLED palette id. */
    fun palettes(ip: String, cb: (Result<List<String>>) -> Unit) = io.execute {
        val r = runCatching { WledApi.palettes(ip) }
        main.post { cb(r) }
    }

    fun setEffect(ip: String, fx: Int?, pal: Int?, fade: Float = 0.7f) = io.execute {
        runCatching { WledApi.setEffect(ip, fx, pal, fade) }
    }

    fun setBrightness(ip: String, bri: Int) = io.execute { runCatching { WledApi.setBrightness(ip, bri) } }

    /**
     * Finds WLED devices on the Wi-Fi through mDNS (WLED advertises "_wled._tcp").
     * Calls [onFound] for each device and [onDone] after [seconds].
     */
    fun discover(ctx: Context, seconds: Int, onFound: (FoundDevice) -> Unit, onDone: () -> Unit, type: String = "_wled._tcp") {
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
                        if (host != null && seen.add(host)) onFound(FoundDevice(s.serviceName, host, s.port))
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
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { main.post(onDone); return }
        main.postDelayed({
            runCatching { nsd.stopServiceDiscovery(listener) }
            onDone()
        }, seconds * 1000L)
    }
}
