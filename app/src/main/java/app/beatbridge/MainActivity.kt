package app.beatbridge

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class MainActivity : Activity(), AudioService.Listener, AiDj.Listener {

    private companion object { const val TAB_DJ = 3; const val TAB_SETUP = 4 }

    private val reqPerms = 1
    private val reqCapture = 2

    // Live tab
    private lateinit var statusText: TextView
    private lateinit var startButton: TextView
    private lateinit var spectrum: SpectrumView
    private lateinit var strip: LedStripView
    private lateinit var sceneText: TextView
    private lateinit var tempoText: TextView
    private lateinit var deviceChip: TextView
    private lateinit var liveDynamic: LinearLayout
    // Brain panel: one shared history for the Live tab's panel and the full-screen one.
    private val brainFeed = BrainFeed()
    private val sceneWatcher = SceneWatcher()
    private lateinit var brainPanel: BrainPanel
    private var brainFull: BrainPanel? = null

    // Pages and navigation
    private val pages = ArrayList<ScrollView>()
    private val navItems = ArrayList<LinearLayout>()
    private var tab = 0
    private lateinit var effectsPage: LinearLayout
    private lateinit var colorsPage: LinearLayout
    private lateinit var setupPage: LinearLayout
    private lateinit var djPage: LinearLayout

    // WLED lists for "WLED effects" mode
    private var wledEffects: List<String>? = null
    private var wledPalettes: List<String>? = null
    private var listsFor = ""

    // Setup tab state
    private var scanning = false
    private val found = ArrayList<FoundDevice>()
    private var infoText = ""
    private val taps = ArrayList<Long>()
    private var calibrating = false
    // Auto-calibration with the microphone: what it's doing now, or what it found.
    private var autoCalBusy = false
    private var autoCalText: String? = null
    private var autoCalReported: Int? = null
    private var lastPreviewPixels = 60

    // PC remote + DJ
    private val pcs = ArrayList<FoundDevice>()
    private var pcScanning = false
    private var voice: android.speech.SpeechRecognizer? = null
    private var listening = false
    private var djReply = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Settings.load(this)
        window.statusBarColor = UiColors.bg
        window.navigationBarColor = UiColors.surface
        setContentView(buildShell())
        renderAll()
        selectTab(if (Settings.wledIp.isBlank()) TAB_SETUP else 0)
        if (Settings.wledIp.isBlank()) startScan()
        else WledClient.info(Settings.wledIp) { r -> r.getOrNull()?.let { applyInfo(it) } }
    }

    override fun onResume() {
        super.onResume()
        AudioService.listener = this
        onStatus(AudioService.lastStatus, AudioService.running)
        AiDj.foreground = true
        AiDj.listener = this
        if (Settings.aiDj) AiDj.start(this)
        if (tab == TAB_DJ) renderDj()
    }

    override fun onPause() {
        super.onPause()
        Settings.save(this)
        if (AudioService.listener === this) AudioService.listener = null
        AiDj.foreground = false
        if (AiDj.listener === this) AiDj.listener = null
        voice?.destroy(); voice = null; listening = false
    }

    override fun onDjChanged() { if (tab == TAB_DJ) renderDj() }

    // ---- service callbacks -------------------------------------------------------------------

    override fun onFrame(frame: AudioFrame, rgb: ByteArray?, scene: String) {
        spectrum.update(frame)
        if (rgb != null) { lastPreviewPixels = rgb.size / 3; strip.update(rgb, lastPreviewPixels) } else strip.clear()
        sceneText.text = scene
        val runner = AudioService.runner
        val brain = runner?.brain
        val section = if (Settings.autoShow && Settings.outputMode == OutputMode.DDP) runner?.director?.section?.label.orEmpty() else ""
        brainFeed.push(frame, brain?.snapshot, section)
        sceneWatcher.observe(brain, scene)
        brainPanel.brain = brain; brainPanel.refresh(scene)
        brainFull?.let { it.brain = brain; it.refresh(scene) }
        tempoText.text = if (Settings.gameMode) AudioService.runner?.gameLabel?.let { if (it.isEmpty()) "Game mode · listening…" else "Game · $it" }.orEmpty()
                         else tempoLabel(frame)
    }

    /** "128 BPM · Groove" while the tempo is clear; the section only in Auto Show. */
    private fun tempoLabel(f: AudioFrame): String {
        val bpm = if (f.tempoConfidence >= BeatTracker.CONFIDENT && f.bpm > 0f) "${f.bpm.roundToInt()} BPM" else ""
        val section = if (Settings.autoShow && Settings.outputMode == OutputMode.DDP) AudioService.runner?.director?.section?.label.orEmpty() else ""
        return listOf(bpm, section).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    override fun onStatus(text: String, running: Boolean) {
        statusText.text = text
        startButton.text = if (running) "■  Stop the show" else "▶  Start the show"
        startButton.background = if (running) rounded(UiColors.surface2, 30, UiColors.stroke) else accentGradient(30)
        if (!running) {
            spectrum.clear(); strip.clear(); sceneText.text = ""; tempoText.text = ""
            brainFeed.clear(); brainPanel.clear(); brainFull?.clear()
        }
    }

    // ---- shell: pages + bottom navigation ----------------------------------------------------

    private fun buildShell(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(UiColors.bg) }
        val content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val livePage = page()
        buildLive(livePage)
        effectsPage = page(); colorsPage = page(); djPage = page(); setupPage = page()
        for (p in listOf(livePage, effectsPage, colorsPage, djPage, setupPage)) {
            val sv = ScrollView(this).apply { isFillViewport = true; addView(p) }
            pages += sv
            content.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(UiColors.surface)
            setPadding(0, dp(6), 0, dp(6))
        }
        listOf("◉" to "Live", "✦" to "Effects", "◐" to "Colours", "♫" to "DJ", "⚙" to "Setup").forEachIndexed { i, (icon, label) ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, dp(4))
                addView(text(icon, 20f).apply { gravity = Gravity.CENTER })
                addView(text(label, 12f, bold = true).apply { gravity = Gravity.CENTER })
                setOnClickListener { selectTab(i) }
            }
            navItems += item
            nav.addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(nav)
        return root
    }

    private fun page() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(18), dp(16), dp(28))
    }

    private fun selectTab(i: Int) {
        tab = i
        pages.forEachIndexed { k, p -> p.visibility = if (k == i) View.VISIBLE else View.GONE }
        navItems.forEachIndexed { k, item ->
            val c = if (k == i) UiColors.accentB else UiColors.dim
            for (j in 0 until item.childCount) (item.getChildAt(j) as TextView).setTextColor(c)
        }
        if (Settings.outputMode == OutputMode.SOUND_SYNC && (i == 1 || i == 2)) loadWledLists()
        if (i == TAB_DJ) renderDj()
        hideKeyboard()
    }

    private fun renderAll() {
        renderLiveDynamic(); renderEffects(); renderColors(); renderDj(); renderSetup()
    }

    private fun pageHeader(p: LinearLayout, title: String, sub: String) {
        p.addView(text(title, 28f, bold = true))
        p.addView(text(sub, 14f, UiColors.dim).apply { setPadding(0, dp(2), 0, dp(4)) })
    }

    // ---- Live tab ------------------------------------------------------------------------------

    private fun buildLive(p: LinearLayout) {
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text("BeatBridge", 28f, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        deviceChip = text("", 13f, bold = true).apply {
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = rounded(UiColors.surface2, 16)
            // Tap the light's name to control it like the WLED app; no light yet → Setup.
            setOnClickListener { if (Settings.wledIp.isBlank()) selectTab(TAB_SETUP) else WledActivity.open(this@MainActivity, Settings.wledIp, Settings.deviceName) }
        }
        head.addView(deviceChip)
        p.addView(head)
        p.addView(text("Your music, as a light show", 14f, UiColors.dim).apply { setPadding(0, dp(2), 0, dp(4)) })

        val preview = card()
        strip = LedStripView(this)
        preview.addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)))
        spectrum = SpectrumView(this)
        preview.addView(spectrum, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(88)).apply { topMargin = dp(14) })
        sceneText = text("", 13.5f, UiColors.accentB, bold = true).apply { setPadding(0, dp(12), 0, 0) }
        preview.addView(sceneText)
        tempoText = text("", 12.5f, UiColors.dim, bold = true).apply { letterSpacing = 0.05f; setPadding(0, dp(2), 0, 0) }
        preview.addView(tempoText)
        p.addView(preview)

        startButton = text("▶  Start the show", 18f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            background = accentGradient(30)
            setOnClickListener { onStartPressed() }
        }
        p.addView(startButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60)).apply { topMargin = dp(14) })
        statusText = text("", 13.5f, UiColors.dim).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) }
        p.addView(statusText)

        brainPanel = BrainPanel(this, brainFeed, full = false) {
            if (brainFull == null) brainFull = BrainPanel.showFullScreen(this, brainFeed, { AudioService.runner?.brain }) { brainFull = null }
        }
        p.addView(brainPanel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })

        liveDynamic = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        p.addView(liveDynamic)
    }

    private fun renderLiveDynamic() {
        updateDeviceChip()
        spectrum.palette = if (Settings.autoShow) Palettes.byName("Sunset") else Settings.palette
        val d = liveDynamic
        d.removeAllViews()

        if (Settings.wledIp.isBlank()) {
            val c = card()
            c.addView(cardTitle("Connect your lights", "BeatBridge needs to know which WLED to talk to."))
            c.addView(pillButton("Find my WLED", true) { selectTab(TAB_SETUP); startScan() })
            d.addView(c)
        }

        // Show mode
        val show = card()
        show.addView(cardTitle("Show"))
        show.addView(Segmented(this, listOf("Auto Show", "Manual"), if (Settings.autoShow) 0 else 1) {
            Settings.autoShow = it == 0; save(); renderLiveDynamic()
        })
        if (Settings.autoShow) {
            show.addView(text(
                "Runs the lights like a concert lighting operator: new looks every few phrases, a strobe through " +
                "build-ups and a hard cut on the drop.", 13f, UiColors.dim,
            ).apply { setPadding(0, dp(12), 0, dp(10)) })
            val styles = FlowLayout(this)
            for (s in ShowStyle.entries) styles.addView(chip(s.label, s == Settings.showStyle) {
                Settings.showStyle = s; save(); renderLiveDynamic()
            })
            show.addView(styles)
            show.addView(text(Settings.showStyle.blurb, 13f, UiColors.accentB).apply { setPadding(0, dp(10), 0, dp(4)) })
            val acts = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, dp(4)) }
            acts.addView(pillButton("Next scene", false) {
                AudioService.runner?.requestNextScene() ?: toast("Start the show first")
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            acts.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
            acts.addView(pillButton("Flash", false) {
                AudioService.runner?.requestFlash() ?: toast("Start the show first")
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            show.addView(acts)
            show.addView(toggleRow("Strobe & flashes", "Turn off if flashing light bothers anyone", Settings.allowStrobe) {
                Settings.allowStrobe = it; save()
            })
            show.addView(toggleRow("Split long strips into zones", "Runs two effects at once on different parts of the strip, and joins them back up on the drop", Settings.autoZones) {
                Settings.autoZones = it; save()
            })
        } else {
            val zones = if (Settings.zoneLayout.split) " + ${Settings.effect2?.label ?: "auto"} (${Settings.zoneLayout.label})" else ""
            val look = if (Settings.outputMode == OutputMode.DDP) "${Settings.effect.label}$zones · ${Settings.palette.name}"
                       else "Pick an effect and palette from WLED's list"
            show.addView(text(look, 16f, bold = true).apply { setPadding(0, dp(14), 0, dp(10)) })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(pillButton("Effects", false) { selectTab(1) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
            row.addView(pillButton("Colours", false) { selectTab(2) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
            row.addView(pillButton("Shuffle", true) { shuffle() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            show.addView(row)
        }
        d.addView(show)

        // Game mode
        val game = card()
        game.addView(toggleRow(
            "🎮  Game mode (experimental)",
            "The lights react to the game: gunshots flash, explosions burst, engines drive a speed bar, " +
                "sirens bring police lights, and in-game music gets the music show.",
            Settings.gameMode,
        ) { Settings.gameMode = it; save(); renderLiveDynamic() })
        if (Settings.gameMode) {
            game.addView(text(
                if (Settings.source == AudioSource.MICROPHONE)
                    "Listening through the microphone: put the phone near the TV or speakers."
                else
                    "Playing on a console (PS5, Xbox, Switch)? Set Setup → Listen to → Microphone and put the phone near " +
                        "the TV or speakers. For games on this phone, Phone audio works.",
                12.5f, UiColors.dim,
            ).apply { setPadding(0, dp(4), 0, 0) })
            if (Settings.source != AudioSource.MICROPHONE) game.addView(pillButton("Use the microphone", false) {
                Settings.source = AudioSource.MICROPHONE; save(); renderAll()
                if (AudioService.running) toast("Stop and start the show to switch to the microphone")
            }, topMargin(10))
            if (Settings.outputMode != OutputMode.DDP) game.addView(text(
                "Game mode needs \"Phone effects\" (below): WLED's own effects can't show gunshots or a speed bar.",
                12.5f, UiColors.peak,
            ).apply { setPadding(0, dp(8), 0, 0) })
        }
        d.addView(game)

        // Who draws the effects
        val out = card()
        out.addView(cardTitle("Lights by"))
        out.addView(Segmented(this, listOf("Phone effects", "WLED effects"), if (Settings.outputMode == OutputMode.DDP) 0 else 1) {
            Settings.outputMode = if (it == 0) OutputMode.DDP else OutputMode.SOUND_SYNC
            save(); renderAll()
        })
        out.addView(text(
            if (Settings.outputMode == OutputMode.DDP)
                "BeatBridge draws ${Effect.entries.size} LedFx-style effects and streams them to the strip. Works with every WLED."
            else "WLED's own sound-reactive effects follow your music. Needs an ESP32 with Audio Reactive set to Receive (see Setup).",
            13f, UiColors.dim,
        ).apply { setPadding(0, dp(10), 0, 0) })
        d.addView(out)

        // Quick controls
        val quick = card()
        quick.addView(cardTitle("Quick controls"))
        quick.addView(sliderRow("Brightness", 100, (Settings.brightness * 100).toInt(), { "$it%" }, onRelease = {
            save()
            if (Settings.outputMode == OutputMode.SOUND_SYNC && Settings.wledIp.isNotBlank()) WledClient.setBrightness(Settings.wledIp, it * 255 / 100)
        }) { Settings.brightness = it / 100f })
        quick.addView(sliderRow("Sensitivity", 100, (Settings.sensitivity * 100).toInt(), { "$it%" }, onRelease = { save() }) {
            Settings.sensitivity = it / 100f
        })
        quick.addView(sliderRow("Bluetooth delay", 600, Settings.delayMs, { "$it ms" }, onRelease = { save() }) { Settings.delayMs = it })
        d.addView(quick)
    }

    private fun updateDeviceChip() {
        val name = when {
            Settings.wledIp.isBlank() -> "No WLED yet"
            Settings.deviceName.isNotBlank() -> Settings.deviceName
            else -> Settings.wledIp
        }
        deviceChip.text = if (Settings.wledIp.isBlank()) "●  $name" else "●  $name  ›"
        deviceChip.setTextColor(if (Settings.wledIp.isBlank()) UiColors.dim else UiColors.good)
    }

    private fun shuffle() {
        if (Settings.outputMode == OutputMode.DDP) {
            Settings.effect = Effect.entries.filter { it != Settings.effect && Trait.GAME !in it.traits }.random()
            Settings.palette = Palettes.all.filter { it != Settings.palette }.random()
            save(); renderLiveDynamic(); renderEffects(); renderColors()
        } else {
            val fx = wledEffects; val ip = Settings.wledIp
            if (fx == null || ip.isBlank()) { loadWledLists(); toast("Loading WLED's effects, try again in a second"); return }
            val ids = WledClient.soundEffects.values.flatten().map { fx.indexOf(it) }.filter { it >= 0 }
            val pals = wledPalettes?.let { WledClient.showPaletteIds(it) }.orEmpty()
            if (ids.isNotEmpty()) WledClient.setEffect(ip, ids.random(), pals.randomOrNull())
        }
    }

    // ---- Effects tab -------------------------------------------------------------------------

    private fun renderEffects() {
        val p = effectsPage
        p.removeAllViews()
        if (Settings.outputMode == OutputMode.SOUND_SYNC) {
            pageHeader(p, "Effects", "WLED's sound-reactive effects. Tap one to show it.")
            val fx = wledEffects
            if (fx == null) {
                p.addView(card().apply {
                    addView(text(if (Settings.wledIp.isBlank()) "Connect a WLED in Setup first." else "Loading effects from WLED…", 14f, UiColors.dim))
                })
                return
            }
            for (energy in Energy.entries) {
                val names = WledClient.soundEffects[energy].orEmpty().filter { fx.indexOf(it) >= 0 }
                if (names.isEmpty()) continue
                p.addView(groupLabel(energy))
                val flow = FlowLayout(this)
                for (n in names) flow.addView(chip(n, fx.indexOf(n) == Settings.wledFx && !Settings.autoShow) {
                    Settings.wledFx = fx.indexOf(n); pauseAuto()
                    WledClient.setEffect(Settings.wledIp, Settings.wledFx, null)
                    renderEffects()
                })
                p.addView(flow)
            }
            if (WledClient.soundEffects.values.flatten().none { fx.indexOf(it) >= 0 }) {
                p.addView(card().apply {
                    addView(text("This WLED has no sound-reactive effects. Install an ESP32 build with Audio Reactive, or switch to Phone effects on the Live tab.", 14f, UiColors.dim))
                })
            }
            return
        }

        pageHeader(p, "Effects", "Tap an effect to play it. Auto Show pauses while you pick.")
        val mods = card()
        mods.addView(cardTitle("Modifiers"))
        mods.addView(toggleRow("Mirror", "Start in the middle and spread to both ends", Settings.mirror) { Settings.mirror = it; save() })
        mods.addView(toggleRow("Flip", "Reverse the direction", Settings.flip) { Settings.flip = it; save() })
        mods.addView(sliderRow("Speed", 100, (Settings.speed * 100).toInt(), { String.format(java.util.Locale.US, "%.1f×", 0.25f + (it / 100f) * (it / 100f) * 2.25f) }, onRelease = { save() }) {
            Settings.speed = it / 100f
        })
        p.addView(mods)
        p.addView(zonesCard())

        for (energy in Energy.entries) {
            p.addView(groupLabel(energy))
            val list = Effect.entries.filter { it.energy == energy }
            var row: LinearLayout? = null
            list.forEachIndexed { idx, e ->
                if (idx % 2 == 0) {
                    row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    p.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
                }
                val tile = effectTile(e)
                row!!.addView(tile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx % 2 == 0) rightMargin = dp(5) else leftMargin = dp(5)
                })
                if (idx == list.size - 1 && idx % 2 == 0) row!!.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(5) })
            }
        }
    }

    /** Manual zones: split the strip into parts that run two effects at once. */
    private fun zonesCard(): View = card().apply {
        addView(cardTitle("Zones", "Got a long strip? Split it into zones that run two effects at once."))
        val layouts = FlowLayout(this@MainActivity)
        for (z in ZoneLayout.entries) layouts.addView(chip(z.label, z == Settings.zoneLayout) {
            Settings.zoneLayout = z; pauseAuto(); renderEffects()
        })
        addView(layouts)
        val z = Settings.zoneLayout
        val fits = Settings.ledCount >= z.minLeds
        addView(text(
            z.blurb + if (!fits) " (needs ${z.minLeds}+ LEDs; your ${Settings.ledCount} LEDs use a simpler split)" else "",
            13f, if (fits) UiColors.accentB else UiColors.dim,
        ).apply { setPadding(0, dp(10), 0, 0) })
        if (z.split) {
            addView(text("SECOND EFFECT", 12f, UiColors.dim, bold = true).apply { letterSpacing = 0.1f; setPadding(0, dp(16), 0, dp(6)) })
            val flow = FlowLayout(this@MainActivity)
            flow.addView(chip("Auto match", Settings.effect2 == null) { Settings.effect2 = null; save(); renderEffects() })
            for (e in Effect.entries) if (e != Settings.effect) flow.addView(chip(e.label, e == Settings.effect2) {
                Settings.effect2 = e; pauseAuto(); renderEffects()
            })
            addView(flow)
        }
    }

    private fun groupLabel(e: Energy) = text(
        when (e) { Energy.CALM -> "CHILL"; Energy.GROOVE -> "GROOVE"; Energy.PEAK -> "HIGH ENERGY" }, 12f,
        when (e) { Energy.CALM -> UiColors.calm; Energy.GROOVE -> UiColors.groove; Energy.PEAK -> UiColors.peak }, bold = true,
    ).apply { letterSpacing = 0.1f; setPadding(dp(4), dp(22), 0, dp(2)) }

    private fun effectTile(e: Effect): View {
        val selected = e == Settings.effect && !Settings.autoShow
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(14))
            background = rounded(if (selected) UiColors.surface2 else UiColors.surface, 18, if (selected) UiColors.accentB else null, 2)
            addView(PaletteBar(this@MainActivity, Settings.palette), LinearLayout.LayoutParams(dp(36), dp(6)))
            addView(text(e.label, 15.5f, bold = true).apply { setPadding(0, dp(8), 0, dp(2)) })
            addView(text(e.blurb, 12.5f, UiColors.dim))
            setOnClickListener {
                Settings.effect = e; pauseAuto(); renderEffects()
            }
        }
    }

    private fun pauseAuto() {
        if (Settings.autoShow) {
            Settings.autoShow = false
            toast("Auto Show paused: you're in control. Turn it back on from the Live tab.")
        }
        save(); renderLiveDynamic()
    }

    // ---- Colours tab -------------------------------------------------------------------------

    private fun renderColors() {
        val p = colorsPage
        p.removeAllViews()
        if (Settings.outputMode == OutputMode.SOUND_SYNC) {
            pageHeader(p, "Colours", "WLED's palettes. Tap one to use it.")
            val pals = wledPalettes
            if (pals == null) {
                p.addView(card().apply { addView(text(if (Settings.wledIp.isBlank()) "Connect a WLED in Setup first." else "Loading palettes from WLED…", 14f, UiColors.dim)) })
                return
            }
            val flow = FlowLayout(this).apply { setPadding(0, dp(12), 0, 0) }
            for (id in WledClient.showPaletteIds(pals)) flow.addView(chip(pals[id], id == Settings.wledPal) {
                Settings.wledPal = id; save()
                WledClient.setEffect(Settings.wledIp, null, id)
                renderColors()
            })
            p.addView(flow)
            return
        }

        pageHeader(p, "Colours", if (Settings.autoShow) "Auto Show picks palettes itself. Picking one here switches to Manual." else "Pick a palette for your effect.")

        val blend = card()
        blend.addView(cardTitle("Blend", "How softly colours mix and fade"))
        blend.addView(sliderRow("Soft blend", 100, (Settings.blur * 100).toInt(), { "$it%" }, onRelease = { save() }) { Settings.blur = it / 100f })
        blend.addView(sliderRow("Trails", 100, (Settings.trails * 100).toInt(), { "$it%" }, onRelease = { save() }) { Settings.trails = it / 100f })
        blend.addView(sliderRow("Colour shift", 100, (Settings.paletteShift * 100).toInt(), { "$it" }, onRelease = { save() }) { Settings.paletteShift = it / 100f })
        blend.addView(toggleRow("Rich colours", "Gamma correction: deeper, more saturated LEDs", Settings.richColors) { Settings.richColors = it; save() })
        p.addView(blend)

        p.addView(text("PALETTES", 12f, UiColors.accentB, bold = true).apply { letterSpacing = 0.1f; setPadding(dp(4), dp(22), 0, dp(2)) })
        for (pal in Palettes.all) {
            val selected = pal == Settings.palette && !Settings.autoShow
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(14))
                background = rounded(if (selected) UiColors.surface2 else UiColors.surface, 18, if (selected) UiColors.accentB else null, 2)
                addView(text(pal.name, 15f, bold = true).apply { setPadding(0, 0, 0, dp(8)) })
                addView(PaletteBar(this@MainActivity, pal), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(18)))
                setOnClickListener {
                    Settings.palette = pal; pauseAuto(); renderColors(); renderEffects()
                }
            }
            p.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        }
    }

    private fun loadWledLists() {
        val ip = Settings.wledIp.trim()
        if (ip.isEmpty() || (ip == listsFor && wledEffects != null && wledPalettes != null)) return
        listsFor = ip
        WledClient.effects(ip) { r ->
            wledEffects = r.getOrNull()
            if (r.isFailure) toast("Couldn't load effects from WLED at $ip")
            renderEffects()
        }
        WledClient.palettes(ip) { r -> wledPalettes = r.getOrNull(); renderColors() }
    }

    // ---- Setup tab ---------------------------------------------------------------------------

    private fun renderSetup() {
        val p = setupPage
        p.removeAllViews()
        pageHeader(p, "Setup", "Connect your lights and tune the timing")

        // Device
        val dev = card()
        dev.addView(cardTitle("Your WLED", "Phone and WLED must be on the same Wi-Fi"))
        dev.addView(pillButton(if (scanning) "Searching…" else "Search Wi-Fi for WLED", true) { startScan() })
        for (fd in found) {
            val sel = fd.host == Settings.wledIp
            dev.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rounded(UiColors.surface2, 14, if (sel) UiColors.accentB else null, 2)
                addView(text(fd.name, 15f, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(text(if (sel) "Connected" else fd.host, 13f, if (sel) UiColors.good else UiColors.dim))
                setOnClickListener { useDevice(fd.host, fd.name) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        }
        if (!scanning && found.isEmpty()) {
            dev.addView(text("Not found automatically? Type the IP address shown in the WLED app.", 13f, UiColors.dim).apply { setPadding(0, dp(10), 0, 0) })
        }
        val ipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
        val ipEdit = EditText(this).apply {
            hint = "e.g. 192.168.1.50"; setText(Settings.wledIp); textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_DONE
            setTextColor(UiColors.text); setHintTextColor(UiColors.dim)
            background = rounded(UiColors.surface2, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        ipRow.addView(ipEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        ipRow.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
        ipRow.addView(pillButton("Connect", false) { useDevice(ipEdit.text.toString().trim(), "") })
        dev.addView(ipRow)
        if (infoText.isNotEmpty()) dev.addView(text(infoText, 13f, UiColors.dim).apply { setPadding(0, dp(10), 0, 0) })
        if (Settings.wledIp.isNotBlank()) dev.addView(pillButton("Control this WLED (colours, effects, presets, settings)", true) {
            WledActivity.open(this, Settings.wledIp, Settings.deviceName)
        }, topMargin(12))
        if (Settings.outputMode == OutputMode.DDP) {
            val countRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(12), 0, 0) }
            countRow.addView(text("Number of LEDs", 15f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            countRow.addView(EditText(this).apply {
                setText(Settings.ledCount.toString()); inputType = InputType.TYPE_CLASS_NUMBER; textSize = 15f
                setTextColor(UiColors.text); gravity = Gravity.CENTER
                background = rounded(UiColors.surface2, 12)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                addTextChangedListener(watcher { s -> s.toIntOrNull()?.let { Settings.ledCount = it.coerceIn(1, 4096); save() } })
            }, LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT))
            dev.addView(countRow)
        }
        p.addView(dev)

        // Audio source
        val src = card()
        src.addView(cardTitle("Listen to"))
        val sources = listOf(AudioSource.PHONE_AUDIO, AudioSource.NO_PROMPT, AudioSource.MICROPHONE)
        src.addView(Segmented(this, listOf("Phone audio", "No-prompt β", "Microphone"), sources.indexOf(Settings.source)) {
            Settings.source = sources[it]; save(); renderSetup()
        })
        src.addView(text(
            when (Settings.source) {
                AudioSource.PHONE_AUDIO -> "Recommended. Hears Spotify, YouTube and other apps directly, even on Bluetooth earphones. " +
                    "Android asks once per start (\"recording or casting\"); only audio is captured, never the screen."
                AudioSource.NO_PROMPT -> "Experimental. Uses Android's old Visualizer, so there's no prompt at all. Lower quality " +
                    "(about 20 updates a second) and some phones only give silence. If the lights stay still, switch back to Phone audio."
                AudioSource.MICROPHONE -> "Listens to the room through the microphone. For speakers, not earphones."
            } + " Changes apply the next time you start the show.", 13f, UiColors.dim,
        ).apply { setPadding(0, dp(10), 0, 0) })
        src.addView(toggleRow("Battery saver", "Fewer updates and no Wi-Fi boost. Lights stay in sync; animations are a bit less smooth.", Settings.batterySaver) {
            Settings.batterySaver = it; save()
            if (AudioService.running) toast("Applies next time you start the show")
        })
        p.addView(src)

        // Timing
        val timing = card()
        timing.addView(cardTitle("Timing", "Speakers and earphones play sound late. The lights wait so they match what you hear."))
        timing.addView(sliderRow("Delay", 600, Settings.delayMs, { "$it ms" }, onRelease = { save() }) { Settings.delayMs = it })
        timing.addView(sliderRow("Sensitivity", 100, (Settings.sensitivity * 100).toInt(), { "$it%" }, onRelease = { save() }) {
            Settings.sensitivity = it / 100f
        })
        if (autoCalBusy) {
            timing.addView(text(autoCalText ?: "Working…", 14f, UiColors.accentB, bold = true).apply { setPadding(0, dp(10), 0, 0) })
        } else if (!calibrating) {
            timing.addView(pillButton("Auto-calibrate with the microphone", true) { startAutoCal() }, topMargin(8))
            timing.addView(pillButton("Tune sensitivity to what's playing", false) { startTune() }, topMargin(8))
            autoCalText?.let { timing.addView(text(it, 13f, UiColors.dim).apply { setPadding(0, dp(10), 0, 0) }) }
            autoCalReported?.let { ms ->
                timing.addView(pillButton("Use Android's estimate (${Calibration.delayFor(ms)} ms)", false) {
                    Settings.delayMs = Calibration.delayFor(ms); save()
                    autoCalReported = null
                    autoCalText = "Delay set to ${Settings.delayMs} ms from Android's estimate. If the lights still feel early or late, tap to the beat below."
                    renderSetup(); renderLiveDynamic()
                }, topMargin(8))
            }
        }
        if (!calibrating) {
            if (!autoCalBusy) timing.addView(pillButton("Or calibrate by tapping to the beat", false) {
                calibrating = true; taps.clear(); renderSetup()
            }, topMargin(8))
        } else {
            timing.addView(text(
                "Start the show, play a song with a clear beat, then tap the circle along with the kick drum you hear. " +
                "8 taps is enough.", 13f, UiColors.dim,
            ).apply { setPadding(0, dp(10), 0, dp(10)) })
            val tapView = text("TAP\n${taps.size} / 8", 20f, Color.WHITE, bold = true).apply {
                gravity = Gravity.CENTER
                background = GradientDrawableCircle()
                setOnClickListener { onTap(this) }
            }
            val wrap = LinearLayout(this).apply { gravity = Gravity.CENTER }
            wrap.addView(tapView, LinearLayout.LayoutParams(dp(150), dp(150)))
            timing.addView(wrap)
            timing.addView(pillButton("Cancel", false) { calibrating = false; renderSetup() }, topMargin(10))
        }
        p.addView(timing)

        if (Settings.outputMode == OutputMode.SOUND_SYNC) {
            val sync = card()
            sync.addView(cardTitle("WLED effects setup"))
            sync.addView(text(
                "In WLED open Config → Usermods → Audio Reactive. Enable it and set Sync to \"Receive\" (port 11988), then save.",
                13.5f, UiColors.dim,
            ))
            sync.addView(toggleRow("Send to every WLED", "Multicast: all your WLEDs react together. Turn off if nothing reacts.", Settings.multicast) {
                Settings.multicast = it; save()
            })
            p.addView(sync)
        }

        val pc = card()
        pc.addView(cardTitle("BeatBridge on your PC", "Got the Windows app? Control it from here."))
        pc.addView(pillButton(if (pcScanning) "Searching…" else "Find my PC", false) { findPcs() })
        for (fd in pcs) {
            pc.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rounded(UiColors.surface2, 14)
                addView(text(fd.name, 15f, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(text("Open remote ›", 13f, UiColors.accentB, bold = true))
                setOnClickListener {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("http://${fd.host}:${fd.port}/"))) }
                }
            }, topMargin(8))
        }
        if (!pcScanning && pcs.isEmpty()) pc.addView(text(
            "The PC app shows a QR code under Phone remote; scanning it works too.", 13f, UiColors.dim,
        ).apply { setPadding(0, dp(10), 0, 0) })
        p.addView(pc)

        val help = card()
        help.addView(cardTitle("Good to know"))
        help.addView(text(
            "• When you start, Android asks to \"start recording or casting\". Choose the entire screen: that's how Android " +
            "lets an app hear other apps' audio. Nothing is recorded or saved, and no audio leaves your phone.\n\n" +
            "• Some apps block audio capture. If the meter stays flat while music plays, try another player or Microphone.\n\n" +
            "• Stop the show any time from the notification.",
            13.5f, UiColors.dim,
        ))
        p.addView(help)
    }

    @Suppress("FunctionName")
    private fun GradientDrawableCircle() = android.graphics.drawable.GradientDrawable(
        android.graphics.drawable.GradientDrawable.Orientation.TL_BR, intArrayOf(UiColors.accentA, UiColors.accentB),
    ).apply { shape = android.graphics.drawable.GradientDrawable.OVAL }

    private fun micAllowed(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), reqPerms + 20)
        toast("Allow the microphone, then tap again")
        return false
    }

    /** Plays test clicks through the current output and times them with the microphone. */
    private fun startAutoCal() {
        if (autoCalBusy || !micAllowed()) return
        autoCalBusy = true; autoCalReported = null
        autoCalText = "Playing test clicks… keep the room quiet for 5 seconds"
        renderSetup()
        Thread({
            val t = MicCalibrator.measure(applicationContext)
            runOnUiThread { finishAutoCal(t) }
        }, "bb-autocal").apply { isDaemon = true; start() }
    }

    private fun finishAutoCal(t: MicCalibrator.Timing) {
        autoCalBusy = false
        val latency = t.latencyMs
        autoCalText = when {
            t.error != null -> t.error
            latency != null && Settings.source == AudioSource.MICROPHONE -> {
                Settings.delayMs = 0; save()
                "The microphone hears the ${t.route} fine (${latency} ms after playing). In Microphone mode the lights react to " +
                    "what the room hears, so the delay is set to 0 ms. Next: play your music or game and tap Tune sensitivity."
            }
            latency != null -> {
                Settings.delayMs = Calibration.delayFor(latency); save()
                "Heard ${t.located?.matched ?: 0} of ${t.located?.total ?: 0} clicks on the ${t.route}: sound comes out $latency ms late. " +
                    "Delay set to ${Settings.delayMs} ms."
            }
            t.earphones -> {
                autoCalReported = t.reportedMs
                "The microphone can't hear the clicks in your ${t.route}. Hold one earbud right against the phone's microphone " +
                    "(the hole on the bottom edge), turn the volume up and tap Auto-calibrate again." +
                    (t.reportedMs?.let { " Or use the delay Android reports for them." } ?: "")
            }
            else -> {
                autoCalReported = t.reportedMs
                "Couldn't hear the clicks clearly. Pause the music, turn the volume up, keep the phone near the speaker and try again."
            }
        }
        renderSetup(); renderLiveDynamic()
    }

    /** Listens to the music or game for 10 seconds and picks the sensitivity. */
    private fun startTune() {
        if (autoCalBusy) return
        if (!AudioService.running && Settings.source != AudioSource.MICROPHONE) {
            toast("Start the show and play something first"); return
        }
        if (!AudioService.running && !micAllowed()) return
        autoCalBusy = true; autoCalReported = null
        autoCalText = "Listening for 10 seconds… play your music or game as loud as you normally would"
        renderSetup()
        Thread({
            val r = MicCalibrator.tune(10)
            runOnUiThread {
                autoCalBusy = false
                autoCalText = if (r.problem != null && r.contrast <= 0f) r.problem else {
                    Settings.sensitivity = r.sensitivity; save()
                    "Sensitivity set to ${(r.sensitivity * 100).toInt()}%" +
                        (if (r.bpm > 0f) " (heard about ${r.bpm.toInt()} BPM)" else "") + "." + (r.problem?.let { " $it" } ?: "")
                }
                renderSetup(); renderLiveDynamic()
            }
        }, "bb-autotune").apply { isDaemon = true; start() }
    }

    private fun onTap(v: TextView) {
        if (!AudioService.running) { toast("Start the show and play music first"); return }
        val t = System.nanoTime()
        // Each tap is matched with the most recent beat we detected (capture time).
        val beat = AudioService.recentBeats().lastOrNull { it <= t && t - it < 900_000_000L }
        if (beat == null) { toast("No beat detected yet. Is music playing?"); return }
        taps += t - beat
        v.text = "TAP\n${taps.size} / 8"
        v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(60).withEndAction { v.animate().scaleX(1f).scaleY(1f).setDuration(120) }
        if (taps.size >= 8) {
            val median = taps.sorted()[taps.size / 2]
            Settings.delayMs = (median / 1_000_000L).toInt().coerceIn(0, 600)
            save()
            calibrating = false
            toast("Delay set to ${Settings.delayMs} ms")
            renderSetup(); renderLiveDynamic()
        }
    }

    private fun startScan() {
        if (scanning) return
        scanning = true; found.clear(); renderSetup()
        WledClient.discover(this, 6, onFound = { fd ->
            found += fd
            if (Settings.wledIp.isBlank() && found.size == 1) useDevice(fd.host, fd.name) else renderSetup()
        }, onDone = {
            scanning = false
            if (found.isEmpty() && Settings.wledIp.isBlank()) infoText = "No WLED found automatically. Type its IP address above."
            renderSetup()
        })
    }

    private fun useDevice(ip: String, name: String) {
        if (ip.isBlank()) { toast("Enter the IP address first"); return }
        Settings.wledIp = ip
        if (name.isNotBlank()) Settings.deviceName = name
        wledEffects = null; wledPalettes = null; listsFor = ""
        infoText = "Connecting to $ip…"
        save(); renderSetup(); renderLiveDynamic()
        WledClient.info(ip) { r ->
            r.onSuccess { applyInfo(it) }.onFailure {
                infoText = "Couldn't reach WLED at $ip. Check it's on the same Wi-Fi."
                renderSetup()
            }
        }
    }

    private fun applyInfo(i: WledInfo) {
        Settings.deviceName = i.name
        Settings.ledCount = i.ledCount
        infoText = "✓ ${i.name}: WLED ${i.version}, ${i.ledCount} LEDs. " +
            if (i.hasAudioReactive) "Audio Reactive is installed, so both modes work." else "No Audio Reactive, so use Phone effects."
        save(); renderSetup(); renderLiveDynamic()
    }

    // ---- start / stop ------------------------------------------------------------------------

    private fun onStartPressed() {
        save()
        if (AudioService.running) {
            startService(Intent(this, AudioService::class.java).setAction(AudioService.ACTION_STOP))
            return
        }
        if (Settings.wledIp.isBlank() && !(Settings.outputMode == OutputMode.SOUND_SYNC && Settings.multicast)) {
            toast("Connect your WLED first"); selectTab(TAB_SETUP); return
        }
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), reqPerms) else afterPermissions()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != reqPerms) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) afterPermissions()
        else statusText.text = "Audio permission is needed to hear the music"
    }

    private fun afterPermissions() {
        if (Settings.source == AudioSource.PHONE_AUDIO) {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val intent = if (Build.VERSION.SDK_INT >= 34)
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else mpm.createScreenCaptureIntent()
            @Suppress("DEPRECATION")
            startActivityForResult(intent, reqCapture)
        } else {
            startForegroundService(Intent(this, AudioService::class.java).setAction(AudioService.ACTION_START))
        }
    }

    @Deprecated("Activity result API without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != reqCapture) return
        if (resultCode != RESULT_OK || data == null) { statusText.text = "Capture was cancelled"; return }
        startForegroundService(
            Intent(this, AudioService::class.java)
                .setAction(AudioService.ACTION_START)
                .putExtra(AudioService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(AudioService.EXTRA_RESULT_DATA, data),
        )
    }

    private fun findPcs() {
        if (pcScanning) return
        pcScanning = true; pcs.clear(); renderSetup()
        WledClient.discover(this, 5, onFound = { pcs += it; renderSetup() }, onDone = { pcScanning = false; renderSetup() }, type = "_beatbridge._tcp")
    }

    // ---- DJ tab ------------------------------------------------------------------------------

    private fun renderDj() {
        val p = djPage
        p.removeAllViews()
        pageHeader(p, "AI DJ", "Experimental: a lighting DJ that listens to your songs")

        val main = card()
        main.addView(toggleRow("AI DJ", "Reads what's playing and picks the show style and colours for every song", Settings.aiDj) {
            Settings.aiDj = it; save()
            if (it) { Settings.autoShow = true; AiDj.start(this) } else { AiDj.stop(); Settings.djPalettes = emptyList(); Settings.djEffects = emptyList() }
            renderDj(); renderLiveDynamic()
        })
        p.addView(main)
        if (!Settings.aiDj) {
            p.addView(card().apply {
                addView(cardTitle("What it does"))
                addView(text(
                    "• Knows the song from your music app and matches the lights: chill songs get slow ocean colours, " +
                    "techno gets club strobes, rock gets fire.\n\n" +
                    "• Uses the AI built into newer phones (Gemini Nano on Pixel 9/10, Galaxy S25 and newer) when Google offers it. " +
                    "On other phones, like the Galaxy S24, a free backup AI you download once does the job. " +
                    "Both run on the phone: nothing is sent anywhere.\n\n" +
                    "• Talk to it: \"more energy\", \"make it blue\", \"no strobes\", \"play Daft Punk\", \"skip\".\n\n" +
                    "• Can line up the next song in your music app.", 13.5f, UiColors.dim,
                ))
            })
            return
        }

        // Access to the music app
        if (!NowPlaying.hasAccess(this)) {
            p.addView(card().apply {
                addView(cardTitle("Let the DJ see your music", "Android calls this \"notification access\". BeatBridge only reads the song title, artist and controls."))
                addView(pillButton("Allow access", true) { NowPlaying.openAccessSettings(this@MainActivity) }, topMargin(4))
                addView(text(
                    "Installed from an APK? On Android 13+ you may first need: Settings → Apps → BeatBridge → ⋮ → Allow restricted settings.",
                    12.5f, UiColors.dim,
                ).apply { setPadding(0, dp(10), 0, 0) })
            })
        }

        // Now playing
        val now = card()
        now.addView(cardTitle("Now playing"))
        val t = NowPlaying.track
        now.addView(text(t?.title ?: "Nothing yet. Play a song in any music app.", 18f, bold = true))
        if (t != null) now.addView(text(listOf(t.artist, appName(t.app)).filter { it.isNotBlank() }.joinToString(" · "), 13.5f, UiColors.dim))
        AiDj.decision?.let { d ->
            now.addView(text("${d.style.label} · ${d.palettes.joinToString(" / ")}", 15f, UiColors.accentB, bold = true).apply { setPadding(0, dp(12), 0, dp(2)) })
            now.addView(text((if (d.fromAi) "On-device AI: " else "Rules: ") + d.reason, 13f, UiColors.dim))
            val bars = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
            for (n in d.palettes.take(4)) bars.addView(PaletteBar(this, Palettes.byName(n)), LinearLayout.LayoutParams(0, dp(10), 1f).apply { rightMargin = dp(6) })
            now.addView(bars)
        }
        // Live DJ: what it re-picked for the current part of the song
        AiDj.live?.let { l ->
            val fx = l.effects.take(3).map { n -> Effect.entries.firstOrNull { it.name.equals(n, true) }?.label ?: n }
            now.addView(text("Live · ${AiDj.liveSection?.label ?: "—"}: ${l.palettes.joinToString(" / ")} · ${fx.joinToString(" + ")}",
                13.5f, UiColors.accentB).apply { setPadding(0, dp(10), 0, 0) })
            now.addView(text((if (l.fromAi) "On-device AI: " else "Rules: ") + l.reason, 12.5f, UiColors.dim))
        }
        if (t != null) now.addView(pillButton("Re-pick for this song", false) { AiDj.retune() }, topMargin(12))
        now.addView(toggleRow("Follow every song", "Re-pick the look whenever the song changes", Settings.djFollowsSongs) { Settings.djFollowsSongs = it; save() })
        p.addView(now)

        // Talk to the DJ
        val talk = card()
        talk.addView(cardTitle("Talk to the DJ", "Hold the button and speak, or type"))
        talk.addView(pillButton(if (listening) "Listening… release when done" else "🎙  Hold to talk", true) {}.apply {
            setOnTouchListener { v, e ->
                when (e.action) {
                    android.view.MotionEvent.ACTION_DOWN -> { startListening(); true }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> { voice?.stopListening(); v.performClick(); true }
                    else -> false
                }
            }
        }, topMargin(4))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
        val edit = EditText(this).apply {
            hint = "e.g. make it purple"; textSize = 15f; setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEND
            setTextColor(UiColors.text); setHintTextColor(UiColors.dim)
            background = rounded(UiColors.surface2, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val send = { val q = edit.text.toString().trim(); if (q.isNotEmpty()) { edit.setText(""); hideKeyboard(); djSay(q) } }
        edit.setOnEditorActionListener { _, _, _ -> send(); true }
        row.addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
        row.addView(pillButton("Send", false) { send() })
        talk.addView(row)
        if (djReply.isNotEmpty()) talk.addView(text(djReply, 14f, UiColors.accentB, bold = true).apply { setPadding(0, dp(10), 0, 0) })
        p.addView(talk)

        // Next song
        val next = card()
        next.addView(cardTitle("Next song", "Experimental. Android has no \"add to queue\" for other apps, so the DJ asks your music app to play its pick as the current song ends."))
        val up = AiDj.upNext
        next.addView(text(up?.let { "Up next: $it" } ?: "No pick yet. Say \"play …\" or let the on-device AI suggest one.", 14.5f, if (up != null) UiColors.text else UiColors.dim, bold = up != null))
        if (up != null) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
            r.addView(pillButton("Play now", true) { AiDj.playNow(up); renderDj() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
            r.addView(pillButton("Clear", false) { AiDj.upNext = null; renderDj() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            next.addView(r)
        }
        next.addView(toggleRow("Play the DJ's pick when a song ends", "Works best with Spotify and YouTube Music", Settings.djAutoQueue) { Settings.djAutoQueue = it; save() })
        p.addView(next)

        // On-device AI status
        p.addView(aiCard())
    }

    private fun appName(pkg: String): String = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault("")

    // ---- DJ tab: on-device AI (Gemini Nano + backup model) -----------------------------------

    private var aiDetailsOpen = false
    private var nanoChecking = false

    /** Gemini Nano's status with Google's exact reason, and the downloadable backup model. */
    private fun aiCard(): View {
        LocalAi.init(this)
        val self = java.lang.ref.WeakReference(this)
        LocalAi.listener = { self.get()?.let { a -> if (a.tab == TAB_DJ && !a.isFinishing) a.renderDj() } }

        val ai = card()
        ai.addView(cardTitle("On-device AI", "Runs on the phone and works offline. Nothing is sent anywhere."))
        ai.addView(text("DJ is using: ${DjAi.name}", 14.5f, if (DjAi.ready) UiColors.good else UiColors.dim, bold = true))

        // Gemini Nano
        ai.addView(text("Gemini Nano (built into the phone)", 13.5f, UiColors.text, bold = true).apply { setPadding(0, dp(14), 0, dp(2)) })
        val nanoLine = when {
            nanoChecking -> "Checking…"
            NanoAi.state == NanoAi.State.READY -> "Ready" + (NanoAi.modelName?.let { " ($it)" } ?: "") + ". Used while BeatBridge is on screen."
            NanoAi.state == NanoAi.State.UNAVAILABLE && NanoAi.reason.isNotEmpty() -> "Not available: ${NanoAi.reason}."
            NanoAi.state == NanoAi.State.ERROR && NanoAi.reason.isNotEmpty() -> "Problem: ${NanoAi.reason}."
            else -> NanoAi.state.label
        }
        ai.addView(text(nanoLine, 13f, if (NanoAi.state == NanoAi.State.READY) UiColors.good else UiColors.dim))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
        fun rowBtn(t: String, primary: Boolean, onClick: () -> Unit) {
            if (row.childCount > 0) row.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
            row.addView(pillButton(t, primary, onClick), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        if (NanoAi.state == NanoAi.State.DOWNLOADABLE || (NanoAi.state == NanoAi.State.ERROR && NanoAi.reason.isEmpty()))
            rowBtn("Download", true) { downloadModel() }
        rowBtn("Check again", false) { checkNano() }
        if (NanoAi.state != NanoAi.State.READY) rowBtn("Update AICore", false) { openAiCoreStore() }
        ai.addView(row)
        ai.addView(text(if (aiDetailsOpen) "▾ Hide details" else "▸ Details (what the phone answered)", 13f, UiColors.accentB, bold = true).apply {
            setPadding(0, dp(12), 0, dp(4))
            setOnClickListener { aiDetailsOpen = !aiDetailsOpen; renderDj() }
        })
        if (aiDetailsOpen) ai.addView(text(NanoAi.diagnostics, 11.5f, UiColors.dim).apply {
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            background = rounded(UiColors.surface2, 12)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        })

        // Backup model
        ai.addView(text("Backup AI (works on any phone)", 13.5f, UiColors.text, bold = true).apply { setPadding(0, dp(16), 0, dp(2)) })
        ai.addView(text(
            "For phones where Google doesn't offer Gemini Nano to apps (like the Galaxy S24). Download a free open model " +
            "(Qwen 2.5, from Hugging Face) once over Wi-Fi; after that it works offline and even while BeatBridge is in the background.",
            12.5f, UiColors.dim,
        ))
        val pick = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
        for (m in LocalAi.Model.entries) {
            if (pick.childCount > 0) pick.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
            pick.addView(chip(m.label, LocalAi.model == m) {
                if (LocalAi.state == LocalAi.State.DOWNLOADING) toast("Cancel the download first") else { LocalAi.select(this, m); renderDj() }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        ai.addView(pick)
        val st = LocalAi.state
        val statusColor = when (st) { LocalAi.State.READY, LocalAi.State.DOWNLOADED -> UiColors.good; LocalAi.State.ERROR -> UiColors.peak; else -> UiColors.dim }
        var status = LocalAi.statusLabel
        if (st == LocalAi.State.NOT_DOWNLOADED) LocalAi.partialMb(this).takeIf { it > 0 }?.let { status = "Paused at $it of ${LocalAi.model.mb} MB" }
        if (st == LocalAi.State.READY && LocalAi.message.isNotEmpty()) status += " · ${LocalAi.message}"
        if (st == LocalAi.State.NOT_DOWNLOADED && LocalAi.message.isNotEmpty()) status += "\n${LocalAi.message}"
        ai.addView(text(status, 13.5f, statusColor, bold = true).apply { setPadding(0, dp(10), 0, 0) })
        if (st == LocalAi.State.DOWNLOADING) {
            val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000; progress = (LocalAi.progress * 1000).toInt()
            }
            ai.addView(bar, topMargin(6))
        }
        val b2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
        fun b2Btn(t: String, primary: Boolean, onClick: () -> Unit) {
            if (b2.childCount > 0) b2.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
            b2.addView(pillButton(t, primary, onClick), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        when (st) {
            LocalAi.State.DOWNLOADING -> b2Btn("Cancel", false) { LocalAi.cancel() }
            LocalAi.State.NOT_DOWNLOADED, LocalAi.State.ERROR ->
                if (LocalAi.state == LocalAi.State.ERROR && LocalAi.partialMb(this) == 0 && java.io.File(filesDir, "models").listFiles()?.any { it.name == LocalAi.model.file } == true) {
                    b2Btn("Try again", true) { LocalAi.retry(this); renderDj() }
                    b2Btn("Delete model", false) { LocalAi.delete(this) }
                }
                else b2Btn("Download (${if (LocalAi.model.mb >= 1000) "%.1f GB".format(LocalAi.model.mb / 1000f) else "${LocalAi.model.mb} MB"})", true) { startLocalDownload() }
            else -> {}
        }
        if (st == LocalAi.State.DOWNLOADED || st == LocalAi.State.READY || (st == LocalAi.State.NOT_DOWNLOADED && LocalAi.partialMb(this) > 0))
            b2Btn("Delete model", false) { LocalAi.delete(this) }
        if (b2.childCount > 0) ai.addView(b2)

        if (AiDj.log.isNotEmpty()) ai.addView(text(AiDj.log.joinToString("\n"), 12f, UiColors.dim).apply { setPadding(0, dp(14), 0, 0) })
        return ai
    }

    private fun checkNano() {
        if (nanoChecking) return
        nanoChecking = true; renderDj()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            NanoAi.check(this@MainActivity)
            nanoChecking = false
            renderDj()
        }
    }

    private fun openAiCoreStore() {
        val pkg = "com.google.android.aicore"
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=$pkg"))) }
            .onFailure { runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://play.google.com/store/apps/details?id=$pkg"))) } }
    }

    private fun startLocalDownload() {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val metered = cm?.isActiveNetworkMetered ?: false
        if (metered) toast("You're on mobile data: the model is ${LocalAi.model.mb} MB. Wi-Fi is recommended.")
        LocalAi.download(this)
        renderDj()
    }

    private fun downloadModel() {
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            NanoAi.download { msg -> runOnUiThread { djReply = msg; renderDj() } }
            djReply = if (NanoAi.state == NanoAi.State.READY) "Gemini Nano ready" else "Download didn't finish" +
                (NanoAi.reason.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: ". Try again on Wi-Fi.")
            renderDj()
        }
        djReply = "Starting download…"; renderDj()
    }

    private fun djSay(q: String) {
        djReply = "…"; renderDj()
        AiDj.command(q, this) { msg -> runOnUiThread { djReply = msg; renderDj(); renderLiveDynamic() } }
    }

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), reqPerms + 10); return
        }
        val sr = voice ?: run {
            val r = if (Build.VERSION.SDK_INT >= 31 && android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(this))
                android.speech.SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            else if (android.speech.SpeechRecognizer.isRecognitionAvailable(this)) android.speech.SpeechRecognizer.createSpeechRecognizer(this)
            else null
            if (r == null) { djReply = "Speech recognition isn't available on this phone. Type instead."; renderDj(); return }
            voice = r; r
        }
        sr.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onReadyForSpeech(b: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {}
            override fun onEvent(t: Int, b: Bundle?) {}
            override fun onError(code: Int) { listening = false; djReply = "Didn't hear anything. Hold the button while you speak."; renderDj() }
            override fun onResults(b: Bundle?) {
                listening = false
                val heard = b?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (heard.isNullOrBlank()) { djReply = "Didn't catch that."; renderDj() } else djSay(heard)
            }
        })
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(android.speech.RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        listening = true; renderDj()
        runCatching { sr.startListening(intent) }.onFailure { listening = false; djReply = "Couldn't start listening."; renderDj() }
    }

    // ---- helpers -----------------------------------------------------------------------------

    private fun save() = Settings.save(this)

    private fun topMargin(d: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(d) }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun hideKeyboard() {
        currentFocus?.let { getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private fun watcher(onText: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { onText(s?.toString() ?: "") }
    }
}
