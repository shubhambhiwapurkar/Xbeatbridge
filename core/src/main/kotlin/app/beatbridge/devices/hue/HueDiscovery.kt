package app.beatbridge.devices.hue

import app.beatbridge.MiniJson
import app.beatbridge.devices.DeviceKind
import app.beatbridge.devices.FoundDevice
import java.net.HttpURLConnection
import java.net.URL

/**
 * Finding Hue bridges: mDNS "_hue._tcp" (done by the platform, turned into a device by
 * [fromMdns]) and Signify's discovery service, which lists bridges on the caller's public IP.
 * Found bridges have [FoundDevice.leds] = 1 and prop "needsPairing" until paired; after pairing
 * the device has one "LED" per Entertainment channel ([HuePairing.P_CHANNELS]).
 */
object HueDiscovery {
    const val MDNS_TYPE = "_hue._tcp"
    const val P_NEEDS_PAIRING = "needsPairing"
    private const val CLOUD = "https://discovery.meethue.com/"

    fun fromMdns(name: String, host: String, port: Int, txt: Map<String, String>): FoundDevice {
        val id = txt["bridgeid"] ?: txt["id"]
        val label = name.ifBlank { "Hue bridge" + (id?.takeLast(6)?.let { " $it" } ?: "") }
        return found(label, host, id)
    }

    /** Asks Signify's discovery service. Never throws; returns an empty list offline or on timeout. */
    fun scan(timeoutMs: Int): List<FoundDevice> = runCatching {
        val c = URL(CLOUD).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs.coerceIn(500, 10_000)
        c.readTimeout = timeoutMs.coerceIn(500, 10_000)
        try {
            if (c.responseCode != 200) return emptyList()
            parseCloud(c.inputStream.use { it.readBytes().decodeToString() })
        } finally { c.disconnect() }
    }.getOrDefault(emptyList())

    internal fun parseCloud(body: String): List<FoundDevice> {
        val list = runCatching { MiniJson.parse(body) }.getOrNull() as? List<*> ?: return emptyList()
        return list.mapNotNull { e ->
            val m = e as? Map<*, *> ?: return@mapNotNull null
            val ip = m["internalipaddress"] as? String ?: return@mapNotNull null
            val id = m["id"] as? String
            found("Hue bridge" + (id?.takeLast(6)?.uppercase()?.let { " $it" } ?: ""), ip, id)
        }
    }

    private fun found(name: String, host: String, id: String?) = FoundDevice(
        DeviceKind.HUE, name, host, 1,
        buildMap { put(P_NEEDS_PAIRING, "true"); id?.let { put(HuePairing.P_BRIDGE_ID, it) } },
    )
}
