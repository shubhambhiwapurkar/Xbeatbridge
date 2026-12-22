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
    /** What the show hears and decides, for the Brain panel. */
    val brain = Brain()
    /** Game mode: listens for engines, gunfire, sirens and music (runs only while [ShowConfig.gameMode] is on). */
    val game = GameDirector()
    private var gameWasOn = false
    private var gameLookFor: GameScene? = null
    private var gameLook: Look? = null
    private val gameRnd = java.util.Random(17)
    private val engines = HashMap<Device, LightEngine>()
    private val preview = LightEngine(60)
    /** Live mode: the light jockey, and one renderer per light. */
    val live = LiveDirector(brain)
    private val liveRenderers = HashMap<Device, LiveRenderer>()
    private val livePreview = LiveRenderer(live, 60)
    private var liveWas: Boolean? = null
    private var classicSnapAt = 0L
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
        cfg.effect = Effect.entries.filter { it != cfg.effect && Trait.GAME !in it.traits }.random()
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
        val liveOn = auto && ddp && cfg.liveEngine
        if (liveOn != liveWas) {
            if (liveWas != null || liveOn) brain.log(if (liveOn) "Live engine on" else "Classic Auto Show", if (liveOn)
                "Generative looks that follow the music frame by frame" else "Effects from the library, chosen per section", BrainEvent.Kind.LOOK)
            liveWas = liveOn
        }
        if (auto) {
            director.style = cfg.showStyle
            director.allowStrobe = cfg.allowStrobe
            director.preferredPalettes = cfg.djPalettes
            director.preferredEffects = cfg.djEffects
            director.allowZones = cfg.autoZones
            change = director.update(frame, dt)
            if (nextRequested) { nextRequested = false; change = director.forceNext(); if (liveOn) live.forceNext() }
        } else nextRequested = false

        // ---- game mode: what does the game sound like? -------------------------------------
        val gameOn = cfg.gameMode
        if (gameOn != gameWasOn) { game.reset(); gameLookFor = null; gameWasOn = gameOn }
        var musicFade = -1f
        if (gameOn) {
            game.update(frame, dt)
            gameLabel = "Game · ${game.label}"
            // Back to music: start a fresh Auto Show scene, faded in over a second.
            if (ddp && game.sceneChanged && game.scene == GameScene.MUSIC) {
                if (auto) change = director.forceNext()
                musicFade = 1f
            }
        } else gameLabel = ""
        val takeover = gameOn && ddp && game.scene != GameScene.MUSIC
        val gLook = if (takeover) gameSceneLook() else null
        val useLive = liveOn && !takeover
        if (liveOn) {
            live.allowStrobe = cfg.allowStrobe
            live.preferredPalettes = cfg.djPalettes
            live.preferredEffects = cfg.djEffects
            live.speed = cfg.speedMultiplier()
            live.devices = devices.size.coerceAtLeast(1)
            live.update(frame, dt, director, change)
        } else {
            if (auto && change != null && !change.variation) brain.log(change.reason, change.look.label, BrainEvent.Kind.LOOK)
            classicSnapshot(frame)
        }
        if (useLive) {
            for (r in liveRenderers.values) liveOverlays(r, gameOn)
            liveOverlays(livePreview, gameOn)
        }

        val allEngines = engines.values + preview
        val manualLook = if (auto) null else manualLook()
        for (e in allEngines) {
            e.flashes = cfg.allowStrobe
            if (gLook != null) {
                e.setLook(gLook, 1f)
                e.accent = Accent.NONE
                e.strobe = 0f
                e.chop = 0f
                e.dim = 1f
                e.wash = when (game.scene) { GameScene.ACTION -> 0.06f; GameScene.CALM -> 0.04f; else -> 0f }
                e.baseLevel = if (game.scene == GameScene.ACTION) 0.55f else 1f
                e.speed = cfg.speedMultiplier()
            } else if (auto) {
                e.baseLevel = 1f
                if (change != null) {
                    e.setLook(change.look, if (musicFade > 0f) musicFade else change.fadeSeconds)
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
                e.baseLevel = 1f
                e.setLook(manualLook!!, if (musicFade > 0f) musicFade else 0.6f)
                e.accent = Accent.NONE
                e.strobe = 0f
                e.chop = 0f
                e.dim = 1f
                e.wash = 0f
                e.speed = cfg.speedMultiplier()
            }
            if (gameOn && ddp) {
                e.rpm = game.rpm
                e.siren = if (game.scene == GameScene.MUSIC) game.siren * 0.5f else game.siren
                e.sirenPhase = game.sirenPhase
                for (ev in game.events) e.gameEvent(ev.type, ev.strength)
            } else { e.rpm = 0f; e.siren = 0f }
            if (flashRequested) e.flash(1f)
        }
        flashRequested = false

        try {
            if (ddp) {
                engines.keys.retainAll(devices.toSet())
                liveRenderers.keys.retainAll(devices.toSet())
                var first: ByteArray? = null
                for ((slot, d) in devices.withIndex()) {
                    val rgb = renderFor(d, slot, devices.size, useLive, frame, dt)
                    if (first == null) first = rgb.copyOf()
                    val addr = addrs[d.host] ?: continue
                    for (p in WledProtocol.ddpPackets(rgb, rgb.size / 3, seq)) socket.send(DatagramPacket(p, p.size, addr, WledProtocol.DDP_PORT))
                }
                seq = if (seq >= 15) 1 else seq + 1
                if (first == null) {
                    first = if (useLive) { configureLive(livePreview, 60, 0, 1); livePreview.render(frame, dt).copyOf() }
                    else { configure(preview, 60); preview.render(frame, dt).copyOf() }
                }
                previewRgb = first
                val shown = (engines.values.firstOrNull() ?: preview).look.label
                scene = when {
                    useLive -> if (gameOn) "$gameLabel — ${live.label}" else live.label
                    takeover -> "$gameLabel — $shown"
                    gameOn -> "$gameLabel — ${if (auto) "${director.label} — $shown" else shown}"
                    auto -> "${director.label} — $shown"
                    else -> shown
                }
            } else {
                WledProtocol.syncPacket(frame, frame.beat, syncBuf)
                if (cfg.multicast || devices.isEmpty()) socket.send(DatagramPacket(syncBuf, syncBuf.size, multicast, WledProtocol.SYNC_PORT))
                else for (d in devices) addrs[d.host]?.let { socket.send(DatagramPacket(syncBuf, syncBuf.size, it, WledProtocol.SYNC_PORT)) }
                if (auto && change != null && !change.variation) switchWledEffects(devices, change)
                previewRgb = null
                val s = if (!auto) "WLED effects" else if (wledScene.isEmpty()) director.label else "${director.label} — $wledScene"
                scene = if (gameOn) "$gameLabel — $s" else s
            }
            if (errored) { errored = false; onError(null) }
        } catch (e: Exception) {
            if (!errored) { errored = true; onError("Send failed: ${e.message}") }
        }
    }

    /**
     * Game mode's own looks: speed lines in hot colours while driving, a dark smouldering fire
     * under the gunfire, and a slow calm glow (one of three, picked when the game turns calm).
     */
    private fun gameSceneLook(): Look {
        val sc = game.scene
        val key = if (sc == GameScene.CALM) game.calmVariant else 0
        if (sc == gameLookFor && gameLook != null && (sc != GameScene.CALM || key == calmKey)) return gameLook!!
        val p = { names: List<String> -> Palettes.byName(names[gameRnd.nextInt(names.size)]) }
        val look = when (sc) {
            GameScene.DRIVING -> Look(Effect.SPEED, p(listOf("Fire", "Sunset", "Lava")))
            GameScene.ACTION -> Look(Effect.FIRE, p(listOf("Blood moon", "Fire", "Lava")))
            else -> when (key) {
                0 -> Look(Effect.AMBIENT, p(listOf("Ocean", "Deep sea", "Aurora", "Forest")))
                1 -> Look(Effect.AURORA, p(listOf("Aurora", "Ocean", "Deep sea")))
                else -> Look(Effect.LAVA, p(listOf("Deep sea", "Vaporwave", "Ocean")))
            }
        }
        gameLookFor = sc; calmKey = key; gameLook = look
        return look
    }
    private var calmKey = -1

    /**
     * One light's pixels for this frame: from Live mode's renderer, or the classic engine.
     * [slot] / [slots] place the light among all lights in the show (Live mode coordinates them).
     */
    private fun renderFor(d: Device, slot: Int, slots: Int, useLive: Boolean, frame: AudioFrame, dt: Float): ByteArray {
        if (useLive) {
            val r = liveRenderers.getOrPut(d) { LiveRenderer(live, d.leds) }
            configureLive(r, d.leds, slot, slots)
            return r.render(frame, dt)
        }
        val e = engines.getOrPut(d) { newEngine(d) }
        configure(e, d.leds)
        return e.render(frame, dt)
    }

    private fun configureLive(r: LiveRenderer, leds: Int, slot: Int, slots: Int) {
        r.pixelCount = leds
        r.slot = slot; r.slots = slots
        r.flip = cfg.flip
        r.brightness = cfg.brightness
        r.richColors = cfg.richColors
    }

    private fun liveOverlays(r: LiveRenderer, gameOn: Boolean) {
        if (flashRequested) r.flash(1f)
        if (gameOn) for (ev in game.events) r.gameEvent(ev.type, ev.strength)
    }

    /** Classic mode still tells the Brain panel what it hears and shows. */
    private fun classicSnapshot(f: AudioFrame) {
        val now = System.nanoTime()
        if (now - classicSnapAt < 100_000_000L) return
        classicSnapAt = now
        brain.snapshot = BrainSnapshot(
            bpm = f.bpm, tempoConfidence = f.tempoConfidence, section = director.section.label.removeSuffix("!"),
            energy = f.volumeSmooth / 255f, kick = f.kick, snare = f.snare, hat = f.hat,
            key = if (f.keyClass >= 0) "${AudioFrame.NOTE_NAMES[f.keyClass]} centre" else "",
            mel = f.mel.copyOf(), chroma = f.chroma.copyOf(), look = scene, layers = listOf(scene),
        )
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
