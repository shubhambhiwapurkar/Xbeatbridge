package app.beatbridge.desktop

import app.beatbridge.Device
import app.beatbridge.WledApi
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/**
 * Zero-setup networking: finds WLEDs with mDNS ("_wled._tcp") and adds them automatically,
 * keeps their online state and LED counts fresh, and advertises the phone remote as
 * "_beatbridge._tcp" so the Android app finds this PC on its own.
 */
object Network {
    /** Bumped whenever the device list or a device's state changes, so the UI recomposes. */
    val devicesVersion = MutableStateFlow(0)
    val scanning = MutableStateFlow(false)
    private var jmdns: JmDNS? = null
    private val pool = Executors.newScheduledThreadPool(2) { r -> Thread(r, "bb-network").apply { isDaemon = true } }

    /** This PC's address on the local network (the one a phone can reach). */
    fun lanAddress(): InetAddress? {
        val bad = listOf("virtual", "vmware", "vbox", "hyper-v", "vethernet", "docker", "wsl", "loopback", "tailscale", "zerotier")
        val candidates = NetworkInterface.getNetworkInterfaces().toList()
            .filter { runCatching { it.isUp && !it.isLoopback && !it.isVirtual }.getOrDefault(false) }
            .filter { ni -> bad.none { (ni.displayName ?: ni.name).lowercase().contains(it) } }
            .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { ni to it } }
            .filter { it.second.isSiteLocalAddress }
        val preferred = candidates.sortedBy { (ni, _) ->
            val n = (ni.displayName ?: ni.name).lowercase()
            when { n.contains("wi-fi") || n.contains("wlan") || n.contains("wireless") -> 0; n.contains("eth") -> 1; else -> 2 }
        }
        // Fallback for unusual setups (public-range LAN, VPN-only): any IPv4 on an up interface.
        return preferred.firstOrNull()?.second ?: NetworkInterface.getNetworkInterfaces().toList()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().firstOrNull()
    }

    fun start() {
        pool.execute {
            runCatching {
                val addr = lanAddress()
                val j = if (addr != null) JmDNS.create(addr, "beatbridge") else JmDNS.create()
                jmdns = j
                j.addServiceListener("_wled._tcp.local.", object : ServiceListener {
                    override fun serviceAdded(e: ServiceEvent) { j.requestServiceInfo(e.type, e.name, 3000) }
                    override fun serviceRemoved(e: ServiceEvent) {}
                    override fun serviceResolved(e: ServiceEvent) {
                        val host = e.info.inet4Addresses.firstOrNull()?.hostAddress ?: return
                        addFound(e.info.name, host)
                    }
                })
                advertise()
            }
        }
        // Keep device states fresh.
        pool.scheduleWithFixedDelay({ refreshAll() }, 2, 10, TimeUnit.SECONDS)
    }

    fun advertise() {
        val j = jmdns ?: return
        runCatching {
            j.unregisterAllServices()
            val host = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("PC")
            j.registerService(ServiceInfo.create("_beatbridge._tcp.local.", "BeatBridge on $host", RemoteServer.port, "path=/"))
        }
    }

    /** Re-run discovery now (the "Search again" button). */
    fun rescan() {
        scanning.value = true
        pool.execute {
            runCatching { jmdns?.list("_wled._tcp.local.", 4000)?.forEach { info ->
                info.inet4Addresses.firstOrNull()?.hostAddress?.let { addFound(info.name, it) }
            } }
            scanning.value = false
        }
    }

    private fun addFound(name: String, host: String) {
        val cfg = DesktopConfig
        val existing = cfg.devices.firstOrNull { it.host == host }
        if (existing == null) {
            val d = Device(name, host, 60, enabled = true)
            cfg.devices += d
            refresh(d)
            cfg.save()
        }
        devicesVersion.value++
    }

    /** Add a device by IP or hostname (manual entry). */
    fun addManual(host: String, done: (String?) -> Unit) {
        pool.execute {
            val r = runCatching { WledApi.info(host) }
            r.onSuccess { info ->
                val cfg = DesktopConfig
                val d = cfg.devices.firstOrNull { it.host == host } ?: Device(info.name, host, info.ledCount).also { cfg.devices += it }
                d.name = info.name; d.leds = info.ledCount; d.online = true; d.hasAudioReactive = info.hasAudioReactive
                cfg.save()
                devicesVersion.value++
                done(null)
            }.onFailure { done("Couldn't reach a WLED at $host") }
        }
    }

    fun refresh(d: Device) = pool.execute {
        val info = runCatching { WledApi.info(d.host) }.getOrNull()
        val changed = d.online != (info != null) || (info != null && (d.leds != info.ledCount || d.name != info.name))
        d.online = info != null
        if (info != null) {
            d.leds = info.ledCount
            if (d.name.isBlank() || d.name != info.name) d.name = info.name
            d.hasAudioReactive = info.hasAudioReactive
        }
        if (changed) { DesktopConfig.save(); devicesVersion.value++ }
    }

    private fun refreshAll() { DesktopConfig.devices.forEach { refresh(it) } }

    fun stop() { runCatching { jmdns?.unregisterAllServices(); jmdns?.close() } }
}

/** "Start with Windows": a per-user Run key pointing at the installed BeatBridge.exe. */
object Autostart {
    private const val KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"

    /** The installed launcher, or null when running from a development build. */
    fun launcher(): String? = ProcessHandle.current().info().command().orElse(null)
        ?.takeIf { it.lowercase().endsWith("beatbridge.exe") }

    fun apply(enabled: Boolean): Boolean {
        if (!AudioCapture.isWindows) return false
        val exe = launcher() ?: return false
        val cmd = if (enabled) listOf("reg", "add", KEY, "/v", "BeatBridge", "/t", "REG_SZ", "/d", "\"$exe\" --tray", "/f")
                  else listOf("reg", "delete", KEY, "/v", "BeatBridge", "/f")
        return runCatching { ProcessBuilder(cmd).redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS) }.getOrDefault(false)
    }
}
