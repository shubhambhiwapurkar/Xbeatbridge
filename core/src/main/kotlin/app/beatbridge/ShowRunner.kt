package app.beatbridge

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The heart of a running show, shared by the phone and the desktop: takes analysed audio
 * frames (already delayed for Bluetooth latency), decides what to show (Auto Show or the
 * manual look), renders it for every WLED and sends the packets.
 *
 * Every enabled device gets its own [LightEngine] (strip lengths differ) but they all get the
 * same scene changes from one [ShowDirector], so a room full of WLEDs moves together.
 *
 * Not thread-safe: call [process] from one thread. [requestNextScene], [requestFlash] and
 * [shuffle] may be called from any thread.
 */
class ShowRunner(
    private val cfg: ShowConfig,
    private val socket: DatagramSocket,
    private val onError: (String?) -> Unit = {},
) {
    val director = ShowDirector()
    private val engines = HashMap<Device, LightEngine>()
    private val preview = LightEngine(60)
    private val addrs = ConcurrentHashMap<String, InetAddress>()
    private val resolving = ConcurrentHashMap.newKeySet<String>()
    private val wledFx = ConcurrentHashMap<String, List<String>>()
    private val wledPal = ConcurrentHashMap<String, List<String>>()
    private val bg = Executors.newSingleThreadExecutor { r -> Thread(r, "bb-net").apply { isDaemon = true } }
    private val multicast: InetAddress = InetAddress.getByName(WledProtocol.SYNC_MULTICAST)
    private val syncBuf = ByteArray(WledProtocol.SYNC_PACKET_SIZE)
    private var seq = 1
    private var wasAuto: Boolean? = null
    private var lastWledSwitch = 0L
    private var wledScene = ""
    private var errored = false
    @Volatile private var nextRequested = false
    @Volatile private var flashRequested = false

    /** Human-readable description of what is showing. */
    @Volatile var scene = ""
        private set
    /** Tempo of the music when it is clear, else 0. */
    @Volatile var bpm = 0f
        private set
    /** LED output of the first device (or a 60-LED preview), for on-screen previews. */
    @Volatile var previewRgb: ByteArray? = null
        private set
    /** Game mode: what BeatBridge hears in the game right now, e.g. "Driving · 62 %" (empty when off). */
    @Volatile var gameLabel = ""
        private set

    fun requestNextScene() { nextRequested = true }
    fun requestFlash() { flashRequested = true }

    /** Manual mode: jump to a random effect and palette. */
    fun shuffle() {
        cfg.effect = Effect.entries.filter { it != cfg.effect }.random()
        cfg.palette = Palettes.all.filter { it != cfg.palette }.random()
    }

    fun close() { bg.shutdownNow() }

    fun process(frame: AudioFrame, dt: Float) {
        val auto = cfg.autoShow
        if (auto != wasAuto) { if (auto) director.reset(); wasAuto = auto }
        val ddp = cfg.outputMode == OutputMode.DDP
        val devices = cfg.devices.filter { it.enabled && it.host.isNotBlank() }
        devices.forEach { resolve(it.host) }
        if (!ddp) devices.forEach { loadWledLists(it.host) }

        // ---- decide the scene ----------------------------------------------------------
        bpm = if (frame.tempoConfidence >= BeatTracker.CONFIDENT) frame.bpm else 0f
        var change: SceneChange? = null
        if (auto) {
            director.style = cfg.showStyle
            director.allowStrobe = cfg.allowStrobe
            director.preferredPalettes = cfg.djPalettes
            director.preferredEffects = cfg.djEffects
            director.allowZones = cfg.autoZones
            change = director.update(frame, dt)
            if (nextRequested) { nextRequested = false; change = director.forceNext() }
        } else nextRequested = false

        val allEngines = engines.values + preview
        val manualLook = if (auto) null else manualLook()
        for (e in allEngines) {
            e.flashes = cfg.allowStrobe
            if (auto) {
                if (change != null) {
                    e.setLook(change.look, change.fadeSeconds)
                    change.accent?.let { e.accent = it }
                    if (change.burst) e.burst()
                    if (change.flash > 0f) e.flash(change.flash)
                }
                e.strobe = director.strobe
                e.strobeHz = director.strobeHz
                e.speed = cfg.speedMultiplier() * director.speed
                e.chop = director.chop
                e.chopRate = director.chopRate
                e.dim = director.dim
                e.wash = director.wash
            } else {
                e.setLook(manualLook!!, 0.6f)
                e.accent = Accent.NONE
                e.strobe = 0f
                e.chop = 0f
                e.dim = 1f
                e.wash = 0f
                e.speed = cfg.speedMultiplier()
            }
            if (flashRequested) e.flash(1f)
        }
        flashRequested = false

        try {
            if (ddp) {
                engines.keys.retainAll(devices.toSet())
                var first: ByteArray? = null
                for (d in devices) {
                    val e = engines.getOrPut(d) { newEngine(d) }
                    configure(e, d.leds)
                    val rgb = e.render(frame, dt)
                    if (first == null) first = rgb.copyOf()
                    val addr = addrs[d.host] ?: continue
                    for (p in WledProtocol.ddpPackets(rgb, e.pixelCount, seq)) socket.send(DatagramPacket(p, p.size, addr, WledProtocol.DDP_PORT))
                }
                seq = if (seq >= 15) 1 else seq + 1
                if (first == null) { configure(preview, 60); first = preview.render(frame, dt).copyOf() }
                previewRgb = first
                val shown = (engines.values.firstOrNull() ?: preview).look.label
                scene = if (auto) "${director.label} — $shown" else shown
            } else {
                WledProtocol.syncPacket(frame, frame.beat, syncBuf)
                if (cfg.multicast || devices.isEmpty()) socket.send(DatagramPacket(syncBuf, syncBuf.size, multicast, WledProtocol.SYNC_PORT))
                else for (d in devices) addrs[d.host]?.let { socket.send(DatagramPacket(syncBuf, syncBuf.size, it, WledProtocol.SYNC_PORT)) }
                if (auto && change != null && !change.variation) switchWledEffects(devices, change)
                previewRgb = null
                scene = if (!auto) "WLED effects" else if (wledScene.isEmpty()) director.label else "${director.label} — $wledScene"
            }
            if (errored) { errored = false; onError(null) }
        } catch (e: Exception) {
            if (!errored) { errored = true; onError("Send failed: ${e.message}") }
        }
    }

    private fun newEngine(d: Device) = LightEngine(d.leds).also { e ->
        // Join the show already in progress.
        e.setLook(preview.look, 0f)
        e.accent = preview.accent
    }

    /** Manual mode: the chosen effect, split into zones when a layout is picked. */
    private fun manualLook(): Look {
        val layout = cfg.zoneLayout
        val second = if (layout.split) cfg.effect2 ?: cfg.effect.complement(java.util.Random(cfg.effect.ordinal * 31L), cfg.allowStrobe) else null
        return Look(cfg.effect, cfg.palette, second = second, palette2 = cfg.palette, layout = layout)
    }

    private fun configure(e: LightEngine, leds: Int) {
        e.pixelCount = leds
        e.mirror = cfg.mirror
        e.flip = cfg.flip
        e.blur = cfg.blur
        e.trails = cfg.trails
        e.brightness = cfg.brightness
        e.richColors = cfg.richColors
        e.paletteShift = cfg.paletteShift
    }

    /** Auto Show in "WLED effects" mode: switch each WLED's own sound effect and palette. */
    private fun switchWledEffects(devices: List<Device>, change: SceneChange) {
        val now = System.nanoTime()
        if (now - lastWledSwitch < 3_000_000_000L && change.flash <= 0f) return
        lastWledSwitch = now
        for (d in devices) {
            val fx = wledFx[d.host] ?: continue
            val ids = WledApi.soundEffects[change.energy].orEmpty().map { fx.indexOf(it) }.filter { it >= 0 }
            if (ids.isEmpty()) continue
            val id = ids.random()
            val pals = wledPal[d.host]?.let { WledApi.showPaletteIds(it) }.orEmpty()
            val pal = pals.randomOrNull()
            wledScene = "WLED: ${fx[id]}"
            bg.execute { runCatching { WledApi.setEffect(d.host, id, pal, change.fadeSeconds) } }
        }
    }

    private fun resolve(host: String) {
        if (addrs.containsKey(host) || !resolving.add(host)) return
        bg.execute {
            runCatching { InetAddress.getByName(host) }.onSuccess { addrs[host] = it }
                .onFailure { onError("Can't find WLED at \"$host\"") }
            resolving.remove(host)
        }
    }

    private val listFailedAt = ConcurrentHashMap<String, Long>()

    private fun loadWledLists(host: String) {
        if (wledFx.containsKey(host)) return
        // don't hammer an offline device: retry at most every 30 s
        if (System.nanoTime() - (listFailedAt[host] ?: Long.MIN_VALUE / 2) < 30_000_000_000L) return
        if (!resolving.add("lists:$host")) return
        bg.execute {
            runCatching { wledFx[host] = WledApi.effects(host); wledPal[host] = WledApi.palettes(host) }
                .onFailure { listFailedAt[host] = System.nanoTime() }
            resolving.remove("lists:$host")
        }
    }
}
