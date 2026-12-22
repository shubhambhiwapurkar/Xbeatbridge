package app.beatbridge.devices

import app.beatbridge.Device
import app.beatbridge.ShowConfig
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * "Find everything": runs every scanner at once (UDP ones here in core, mDNS through the
 * platform) and merges what they find into the device list.
 */
object Discovery {
    /** A service seen by the platform's mDNS browser. */
    class MdnsService(val type: String, val name: String, val host: String, val port: Int, val txt: Map<String, String> = emptyMap())

    /**
     * mDNS service types to browse (without ".local."), each with how to turn a service into a
     * light. Nanoleaf and Hue entries are placeholders until their own discovery is merged in.
     */
    val mdnsTypes: Map<String, (MdnsService) -> FoundDevice?> = linkedMapOf(
        "_wled._tcp" to { s -> FoundDevice(DeviceKind.WLED, s.name, s.host, 60) },
        // merge: NanoleafDiscovery.MDNS_TYPE to NanoleafDiscovery.fromMdns(name, host, port, txt)
        "_nanoleafapi._tcp" to { s -> FoundDevice(DeviceKind.NANOLEAF, s.name, s.host, 1, mapOf("port" to s.port.toString(), "needsPairing" to "true")) },
        // merge: HueDiscovery.MDNS_TYPE to HueDiscovery.fromMdns(name, host, port, txt)
        "_hue._tcp" to { s -> FoundDevice(DeviceKind.HUE, s.name, s.host, 1, mapOf("needsPairing" to "true")) },
    )

    /** UDP/TCP scanners that need no platform help. */
    val scanners: List<Pair<DeviceKind, (Int) -> List<FoundDevice>>> = listOf(
        DeviceKind.GOVEE to GoveeDiscovery::scan,
        DeviceKind.LIFX to LifxDiscovery::scan,
        DeviceKind.ARTNET to ArtNetDiscovery::scan,
        // merge: DeviceKind.YEELIGHT to YeelightDiscovery::scan, DeviceKind.OPENRGB to OpenRgbDiscovery::scan
    )

    /**
     * Runs all scanners in parallel for [timeoutMs] and returns everything found, de-duplicated.
     * [mdns] browses the given service types for the same time (platform code); null skips mDNS.
     */
    fun findEverything(timeoutMs: Int = 3000, mdns: ((types: List<String>, timeoutMs: Int) -> List<MdnsService>)? = null): List<FoundDevice> {
        val pool = Executors.newFixedThreadPool(scanners.size + 1) { r -> Thread(r, "bb-scan").apply { isDaemon = true } }
        try {
            val jobs = scanners.map { (_, scan) -> pool.submit(Callable { runCatching { scan(timeoutMs) }.getOrDefault(emptyList()) }) }
            val mdnsJob = mdns?.let { m ->
                pool.submit(Callable {
                    runCatching { m(mdnsTypes.keys.toList(), timeoutMs).mapNotNull { s -> mdnsTypes[s.type.removeSuffix(".").removeSuffix(".local")]?.invoke(s) } }
                        .getOrDefault(emptyList())
                })
            }
            val all = ArrayList<FoundDevice>()
            mdnsJob?.let { all += runCatching { it.get(timeoutMs + 3000L, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList()) }
            for (j in jobs) all += runCatching { j.get(timeoutMs + 3000L, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
            return dedupe(all)
        } finally { pool.shutdownNow() }
    }

    /** One entry per light: WLED wins over Art-Net/sACN on the same IP (WLED answers ArtPoll too). */
    fun dedupe(found: List<FoundDevice>): List<FoundDevice> {
        val wledHosts = found.filter { it.kind == DeviceKind.WLED }.map { it.host }.toSet()
        return found.filterNot { (it.kind == DeviceKind.ARTNET || it.kind == DeviceKind.SACN) && it.host in wledHosts }
            .distinctBy { "${it.kind}:${it.host}:${it.props["sub"].orEmpty()}" }
    }

    /**
     * Adds lights not in [cfg] yet and returns the new [Device]s. A light that must be paired
     * first (props "needsPairing" = "true") joins switched off.
     */
    fun addFound(cfg: ShowConfig, found: List<FoundDevice>): List<Device> {
        val added = ArrayList<Device>()
        for (f in found) {
            val probe = Device(f.name, f.host, f.leds, true, f.kind, f.props)
            if (cfg.devices.any { it.id == probe.id }) continue
            // A WLED already set up by IP shouldn't come back as Art-Net.
            if ((f.kind == DeviceKind.ARTNET || f.kind == DeviceKind.SACN) && cfg.devices.any { it.kind == DeviceKind.WLED && it.host == f.host }) continue
            val needsPairing = f.props["needsPairing"] == "true"
            probe.enabled = !needsPairing
            if (needsPairing) probe.error = "Needs pairing"
            cfg.devices += probe
            added += probe
        }
        return added
    }

    /** True if something listens on [host]:[port] (used to find OpenRGB on this PC). */
    fun tcpOpen(host: String, port: Int, timeoutMs: Int = 300): Boolean =
        runCatching { Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }; true }.getOrDefault(false)
}
