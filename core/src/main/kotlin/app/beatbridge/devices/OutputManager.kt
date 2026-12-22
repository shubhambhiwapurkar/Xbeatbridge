package app.beatbridge.devices

import app.beatbridge.Device

/**
 * Keeps one [LightOutput] per device: creates it when a device joins or its settings change,
 * closes it when the device leaves, and copies each output's state into [Device.online] and
 * [Device.error] for the UI. Call [sync] and [send] from the show thread.
 */
class OutputManager(private val factory: (Device) -> LightOutput? = OutputFactory::create) {
    private class Entry(val output: LightOutput?, val key: String)
    private val outputs = HashMap<String, Entry>()
    private val resamplers = HashMap<String, Resampler>()
    @Volatile var plan: SwarmPlan = SwarmPlan(emptyList(), emptyList())
        private set
    private var planKey = ""

    /** Brings outputs and the plan in line with [devices]. Cheap when nothing changed. */
    fun sync(devices: List<Device>, layout: app.beatbridge.SwarmLayout): SwarmPlan {
        val ids = devices.map { it.id }.toSet()
        val gone = outputs.keys.filter { it !in ids }
        for (id in gone) { outputs.remove(id)?.output?.close() }
        for (d in devices) {
            val key = keyOf(d)
            val e = outputs[d.id]
            if (e == null || e.key != key) {
                e?.output?.close()
                val o = runCatching { factory(d) }.getOrNull()
                outputs[d.id] = Entry(o, key)
                if (o == null) d.error = "${d.kind.label} isn't supported in this version yet"
            }
        }
        val sig = Swarm.signature(devices, layout)
        if (sig != planKey) {
            planKey = sig
            plan = Swarm.plan(devices, layout)
            resamplers.clear()
            for (s in plan.slices) resamplers[s.deviceId] = Resampler(s)
        }
        // WLED's online state comes from its HTTP API (the apps poll it); UDP can't tell.
        for (d in devices) outputs[d.id]?.output?.let { o ->
            if (d.kind != DeviceKind.WLED) d.online = o.online
            d.error = o.status.ifBlank { null }
        }
        return plan
    }

    /** Sends every device its slice of the rendered [canvases] (canvas id → RGB). */
    fun send(canvases: Map<String, ByteArray>, dt: Float) {
        for (s in plan.slices) {
            val o = outputs[s.deviceId]?.output ?: continue
            val c = canvases[s.canvasId] ?: continue
            val r = resamplers[s.deviceId] ?: continue
            o.send(r.apply(c, dt), s.pixels)
        }
    }

    fun closeAll() {
        for (e in outputs.values) e.output?.close()
        outputs.clear(); resamplers.clear(); planKey = ""
    }

    private fun keyOf(d: Device) = "${d.kind}|${d.host}|${d.props.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }}"
}

/** Makes the output for a device kind. */
object OutputFactory {
    fun create(d: Device): LightOutput? = when (d.kind) {
        DeviceKind.WLED -> WledDdpOutput(d.host)
        DeviceKind.ARTNET -> ArtNetOutput(d.host, d.props)
        DeviceKind.SACN -> SacnOutput(d.host, d.props)
        DeviceKind.GOVEE -> GoveeOutput(d.host, d.props)
        DeviceKind.LIFX -> LifxOutput(d.host, d.props)
        // Provided by the other device agents; wired in at merge:
        DeviceKind.HUE -> null          // HueOutput(d.host, d.props)
        DeviceKind.NANOLEAF -> null     // NanoleafOutput(d.host, d.props)
        DeviceKind.YEELIGHT -> null     // YeelightOutput(d.host, d.props)
        DeviceKind.OPENRGB -> null      // OpenRgbOutput(d.host, d.props)
        DeviceKind.SCREEN -> null       // ScreenOutput(d.props)
    }
}

/** UI names for each kind. */
val DeviceKind.label: String get() = when (this) {
    DeviceKind.WLED -> "WLED"
    DeviceKind.ARTNET -> "Art-Net"
    DeviceKind.SACN -> "sACN (E1.31)"
    DeviceKind.GOVEE -> "Govee"
    DeviceKind.LIFX -> "LIFX"
    DeviceKind.YEELIGHT -> "Yeelight"
    DeviceKind.NANOLEAF -> "Nanoleaf"
    DeviceKind.HUE -> "Philips Hue"
    DeviceKind.OPENRGB -> "PC RGB (OpenRGB)"
    DeviceKind.SCREEN -> "Screen light"
}
