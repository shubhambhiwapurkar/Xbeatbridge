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

class MainActivity : Activity(), AudioService.Listener {

    private val reqPerms = 1
    private val reqCapture = 2

    // Live tab
    private lateinit var statusText: TextView
    private lateinit var startButton: TextView
    private lateinit var spectrum: SpectrumView
    private lateinit var strip: LedStripView
    private lateinit var sceneText: TextView
    private lateinit var deviceChip: TextView
    private lateinit var liveDynamic: LinearLayout

    // Pages and navigation
    private val pages = ArrayList<ScrollView>()
    private val navItems = ArrayList<LinearLayout>()
    private var tab = 0
    private lateinit var effectsPage: LinearLayout
    private lateinit var colorsPage: LinearLayout
    private lateinit var setupPage: LinearLayout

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
    private var lastPreviewPixels = 60

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Settings.load(this)
        window.statusBarColor = UiColors.bg
        window.navigationBarColor = UiColors.surface
        setContentView(buildShell())
        renderAll()
        selectTab(if (Settings.wledIp.isBlank()) 3 else 0)
        if (Settings.wledIp.isBlank()) startScan()
        else WledClient.info(Settings.wledIp) { r -> r.getOrNull()?.let { applyInfo(it) } }
    }

    override fun onResume() {
        super.onResume()
        AudioService.listener = this
        onStatus(AudioService.lastStatus, AudioService.running)
    }

    override fun onPause() {
        super.onPause()
        Settings.save(this)
        if (AudioService.listener === this) AudioService.listener = null
    }

    // ---- service callbacks -------------------------------------------------------------------

    override fun onFrame(frame: AudioFrame, rgb: ByteArray?, scene: String) {
        spectrum.update(frame)
        if (rgb != null) { lastPreviewPixels = rgb.size / 3; strip.update(rgb, lastPreviewPixels) } else strip.clear()
        sceneText.text = scene
    }

    override fun onStatus(text: String, running: Boolean) {
        statusText.text = text
        startButton.text = if (running) "■  Stop the show" else "▶  Start the show"
        startButton.background = if (running) rounded(UiColors.surface2, 30, UiColors.stroke) else accentGradient(30)
        if (!running) { spectrum.clear(); strip.clear(); sceneText.text = "" }
    }

    // ---- shell: pages + bottom navigation ----------------------------------------------------

    private fun buildShell(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(UiColors.bg) }
        val content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val livePage = page()
        buildLive(livePage)
        effectsPage = page(); colorsPage = page(); setupPage = page()
        for (p in listOf(livePage, effectsPage, colorsPage, setupPage)) {
            val sv = ScrollView(this).apply { isFillViewport = true; addView(p) }
            pages += sv
            content.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(UiColors.surface)
            setPadding(0, dp(6), 0, dp(6))
        }
        listOf("◉" to "Live", "✦" to "Effects", "◐" to "Colours", "⚙" to "Setup").forEachIndexed { i, (icon, label) ->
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
        hideKeyboard()
    }

    private fun renderAll() {
        renderLiveDynamic(); renderEffects(); renderColors(); renderSetup()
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
            setOnClickListener { selectTab(3) }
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
        p.addView(preview)

        startButton = text("▶  Start the show", 18f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            background = accentGradient(30)
            setOnClickListener { onStartPressed() }
        }
        p.addView(startButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60)).apply { topMargin = dp(14) })
        statusText = text("", 13.5f, UiColors.dim).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) }
        p.addView(statusText)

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
            c.addView(pillButton("Find my WLED", true) { selectTab(3); startScan() })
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
            show.addView(toggleRow("Strobe & flashes", "Turn off if flashing light bothers anyone", Settings.allowStrobe) {
                Settings.allowStrobe = it; save()
            })
        } else {
            val look = if (Settings.outputMode == OutputMode.DDP) "${Settings.effect.label} · ${Settings.palette.name}"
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
        deviceChip.text = "●  $name"
        deviceChip.setTextColor(if (Settings.wledIp.isBlank()) UiColors.dim else UiColors.good)
    }

    private fun shuffle() {
        if (Settings.outputMode == OutputMode.DDP) {
            Settings.effect = Effect.entries.filter { it != Settings.effect }.random()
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
        src.addView(Segmented(this, listOf("Phone audio", "Microphone"), if (Settings.source == AudioSource.PHONE_AUDIO) 0 else 1) {
            Settings.source = if (it == 0) AudioSource.PHONE_AUDIO else AudioSource.MICROPHONE; save()
        })
        src.addView(text(
            "Phone audio hears Spotify, YouTube and other apps directly, even on Bluetooth earphones. " +
            "Microphone listens to the room. Changes apply the next time you start the show.", 13f, UiColors.dim,
        ).apply { setPadding(0, dp(10), 0, 0) })
        p.addView(src)

        // Timing
        val timing = card()
        timing.addView(cardTitle("Bluetooth delay", "Earphones play sound late. The lights wait so they match what you hear."))
        timing.addView(sliderRow("Delay", 600, Settings.delayMs, { "$it ms" }, onRelease = { save() }) { Settings.delayMs = it })
        if (!calibrating) {
            timing.addView(pillButton("Calibrate by tapping to the beat", false) {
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
            toast("Connect your WLED first"); selectTab(3); return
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
