package app.beatbridge

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * The WLED app, inside BeatBridge. Three tabs:
 *  - Controls: quick native controls (power, brightness, colours, WLED effects/palettes, presets).
 *  - WLED app: WLED's own web app in a WebView, so everything the official app does works here.
 *  - Settings: WLED's setting pages (Wi-Fi, LEDs, sync, usermods, updates…), also in the WebView.
 */
class WledActivity : Activity() {
    companion object {
        private const val EXTRA_HOST = "host"
        private const val EXTRA_NAME = "name"
        private const val REQ_FILE = 7

        fun open(ctx: Context, host: String, name: String) =
            ctx.startActivity(Intent(ctx, WledActivity::class.java).putExtra(EXTRA_HOST, host).putExtra(EXTRA_NAME, name))
    }

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var host: String
    private var snap: WledSnapshot? = null
    private var presets: List<WledPreset> = emptyList()
    private var error: String? = null
    private var tab = 0
    private var colourSlot = 0
    private var fxQuery = ""
    private var palQuery = ""

    private lateinit var title: TextView
    private lateinit var sub: TextView
    private lateinit var power: Switch
    private lateinit var banner: LinearLayout
    private lateinit var controls: LinearLayout
    private lateinit var controlsScroll: ScrollView
    private lateinit var settingsScroll: ScrollView
    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var webLoaded = false

    private val poll = object : Runnable {
        override fun run() { if (tab == 0) refresh(false); main.postDelayed(this, 4000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        window.statusBarColor = UiColors.bg
        window.navigationBarColor = UiColors.bg
        setContentView(buildUi(intent.getStringExtra(EXTRA_NAME).orEmpty()))
        refresh(true)
    }

    override fun onResume() { super.onResume(); main.post(poll) }
    override fun onPause() { super.onPause(); main.removeCallbacks(poll) }
    override fun onDestroy() { super.onDestroy(); io.shutdownNow(); web.destroy() }

    @Deprecated("Back handling without AndroidX")
    override fun onBackPressed() {
        if (tab != 0 && web.visibility == View.VISIBLE && web.canGoBack()) web.goBack()
        else if (tab == 2 && web.visibility == View.VISIBLE) { web.visibility = View.GONE; settingsScroll.visibility = View.VISIBLE }
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---- layout ----------------------------------------------------------------------------------

    private fun buildUi(name: String): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(UiColors.bg) }

        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(14), dp(16), dp(8)) }
        top.addView(text("‹", 30f, bold = true).apply { setPadding(dp(8), 0, dp(14), dp(4)); setOnClickListener { finish() } })
        val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        title = text(name.ifBlank { "WLED" }, 22f, bold = true)
        sub = text(host, 12.5f, UiColors.dim)
        names.addView(title); names.addView(sub)
        top.addView(names, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        power = Switch(this).apply {
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            trackTintList = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(UiColors.accentB, UiColors.stroke))
            setOnClickListener { act { WledControl.power(it, isChecked) } }
        }
        top.addView(power)
        root.addView(top)

        banner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(0x33FF8A3D, 14)
        }
        root.addView(banner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(16), 0, dp(16), dp(8)) })

        root.addView(Segmented(this, listOf("Controls", "WLED app", "Settings"), 0) { selectTab(it) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(16), dp(4), dp(16), dp(10)) })

        val content = FrameLayout(this)
        controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(28)) }
        controlsScroll = ScrollView(this).apply { addView(controls) }
        val settings = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(28)) }
        buildSettings(settings)
        settingsScroll = ScrollView(this).apply { addView(settings); visibility = View.GONE }
        web = buildWeb().apply { visibility = View.GONE }
        val mp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        content.addView(controlsScroll, mp); content.addView(settingsScroll, mp); content.addView(web, mp)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        renderControls()
        return root
    }

    private fun selectTab(i: Int) {
        tab = i
        controlsScroll.visibility = if (i == 0) View.VISIBLE else View.GONE
        settingsScroll.visibility = if (i == 2) View.VISIBLE else View.GONE
        web.visibility = if (i == 1) View.VISIBLE else View.GONE
        if (i == 1 && (!webLoaded || web.url?.contains("/settings") == true)) loadWeb("http://$host/")
        if (i == 0) refresh(true)
    }

    private fun loadWeb(url: String) { webLoaded = true; web.loadUrl(url) }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWeb() = WebView(this).apply {
        setBackgroundColor(Color.BLACK)
        settings.javaScriptEnabled = true          // WLED's app is a JavaScript page
        settings.domStorageEnabled = true          // it keeps its UI settings in localStorage
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        webViewClient = object : WebViewClient() {
            // Stay inside BeatBridge for the WLED itself; send other links (docs, GitHub) to the browser.
            override fun shouldOverrideUrlLoading(view: WebView, req: android.webkit.WebResourceRequest): Boolean {
                val u = req.url
                if (u.host == host.substringBefore(':')) return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, u)) }
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            // WLED settings can upload config/preset backups and firmware: hand the picker to Android.
            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                return runCatching { @Suppress("DEPRECATION") startActivityForResult(params.createIntent(), REQ_FILE); true }
                    .getOrElse { fileCallback = null; false }
            }
        }
    }

    @Deprecated("Activity result API without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
        }
    }

    private fun buildSettings(p: LinearLayout) {
        val c = card()
        c.addView(cardTitle("WLED settings", "WLED's own setting pages, inside BeatBridge"))
        for ((label, path) in WledControl.settingsPages) c.addView(navRow(label) { openSettingsPage("http://$host$path") })
        p.addView(c)
        val d = card()
        d.addView(cardTitle("Device"))
        d.addView(navRow("Firmware update") { openSettingsPage("http://$host/update") })
        d.addView(navRow("Info and live view") { selectTab(1) })
        var armed = false
        d.addView(navRow("Reboot WLED") {
            if (!armed) { armed = true; toast("Tap again to reboot") }
            else { armed = false; io.execute { WledControl.reboot(host) }; toast("Rebooting…") }
        })
        p.addView(d)
    }

    private fun openSettingsPage(url: String) {
        settingsScroll.visibility = View.GONE
        web.visibility = View.VISIBLE
        loadWeb(url)
    }

    private fun navRow(label: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), dp(14), dp(4), dp(14))
        addView(text(label, 15.5f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(text("›", 20f, UiColors.dim))
        setOnClickListener { onClick() }
    }

    // ---- data ------------------------------------------------------------------------------------

    private fun refresh(lists: Boolean) = io.execute {
        val s = runCatching { WledControl.snapshot(host) }
        val p = if (lists) runCatching { WledControl.presets(host) }.getOrNull() else null
        main.post {
            if (isFinishing) return@post
            s.onSuccess { snap = it; error = null }.onFailure { error = "Can't reach the WLED at $host. Is it on and on this Wi-Fi?" }
            if (p != null) presets = p
            renderHeader()
            if (tab == 0) renderControls()
        }
    }

    /** Runs a change; WLED replies with its new state, which redraws the screen. */
    private fun act(block: (String) -> WledState) = io.execute {
        val r = runCatching { block(host) }
        main.post {
            if (isFinishing) return@post
            r.onSuccess { st -> snap = snap?.let { WledSnapshot(st, it.info, it.effects, it.palettes) }; renderHeader(); renderControls() }
                .onFailure { toast("WLED didn't respond") }
        }
    }

    private fun segPatch(patch: Map<String, Any?>) {
        val ids = snap?.state?.segments?.map { it.id }.orEmpty().ifEmpty { listOf(0) }
        act { WledControl.set(it, mapOf("on" to true, "seg" to ids.map { id -> patch + ("id" to id) })) }
    }

    // ---- rendering -------------------------------------------------------------------------------

    private fun renderHeader() {
        val s = snap ?: return
        title.text = s.info.name
        sub.text = "WLED ${s.info.version} · ${s.info.leds} LEDs · $host"
        power.isChecked = s.state.on
        val showDriving = s.info.live || (AudioService.running && Settings.outputMode == OutputMode.DDP)
        banner.visibility = if (showDriving) View.VISIBLE else View.GONE
        banner.removeAllViews()
        if (showDriving) {
            banner.addView(text("BeatBridge's music show is driving these lights, so WLED's own effects won't show until it stops.", 13f))
            if (AudioService.running) banner.addView(pillButton("Stop the show", true) {
                startService(Intent(this, AudioService::class.java).setAction(AudioService.ACTION_STOP))
                main.postDelayed({ refresh(false) }, 1500)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        }
    }

    private val swatches = intArrayOf(
        0xFF0000, 0xFF4000, 0xFF8000, 0xFFC000, 0xFFFF00, 0x80FF00, 0x00FF00, 0x00FF80,
        0x00FFFF, 0x0080FF, 0x0000FF, 0x8000FF, 0xFF00FF, 0xFF0080, 0xFFB070, 0xFFFFFF,
    )

    private fun renderControls() {
        val p = controls
        // Keep the search boxes' focus: only rebuild when no search field is being typed in.
        if (currentFocus is EditText && p.hasFocus()) return
        p.removeAllViews()
        error?.let { p.addView(text(it, 14f, UiColors.peak).apply { setPadding(0, dp(4), 0, dp(10)) }) }
        val s = snap ?: run { if (error == null) p.addView(text("Connecting…", 14f, UiColors.dim)); return }
        val st = s.state
        val seg = st.mainSegment

        val b = card()
        b.addView(sliderRow("Brightness", 255, st.bri, { "${it * 100 / 255}%" }, onRelease = { v -> act { WledControl.brightness(it, v) } }) {})
        b.addView(toggleRow("Nightlight", "Fade out slowly over ${st.nightlightMinutes} min", st.nightlight) { on -> act { WledControl.nightlight(it, on, st.nightlightMinutes) } })
        p.addView(b)

        if (presets.isNotEmpty()) {
            val c = card()
            c.addView(cardTitle("Presets"))
            val flow = FlowLayout(this)
            for (pr in presets) flow.addView(chip((if (pr.quickLabel.isNotBlank()) pr.quickLabel + " " else "") + pr.name, pr.id == st.preset) {
                act { WledControl.preset(it, pr.id) }
            })
            c.addView(flow)
            p.addView(c, topMargin(12))
        }

        val col = card()
        col.addView(cardTitle("Colour"))
        col.addView(Segmented(this, listOf("Colour 1", "Colour 2", "Colour 3"), colourSlot) { colourSlot = it; renderControls() })
        val sw = FlowLayout(this, 10).apply { setPadding(0, dp(12), 0, dp(4)) }
        for (c in swatches) {
            val cur = seg?.colors?.getOrNull(colourSlot) == c
            sw.addView(View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(0xFF000000.toInt() or c)
                    setStroke(dp(if (cur) 3 else 1), if (cur) Color.WHITE else UiColors.stroke)
                }
                layoutParams = ViewGroup.LayoutParams(dp(34), dp(34))
                setOnClickListener { setColour(c) }
            })
        }
        col.addView(sw)
        col.addView(sliderRow("Any colour", 359, 0, { "${it}°" }, onRelease = { h -> setColour(Color.HSVToColor(floatArrayOf(h.toFloat(), 1f, 1f)) and 0xFFFFFF) }) {})
        p.addView(col, topMargin(12))

        val fx = card()
        fx.addView(cardTitle("Effect", "WLED's built-in effects"))
        if (seg != null) {
            fx.addView(sliderRow("Speed", 255, seg.speed, { "${it * 100 / 255}%" }, onRelease = { v -> segPatch(mapOf("sx" to v)) }) {})
            fx.addView(sliderRow("Intensity", 255, seg.intensity, { "${it * 100 / 255}%" }, onRelease = { v -> segPatch(mapOf("ix" to v)) }) {})
        }
        fx.addView(searchChips(s.effects, seg?.fx ?: -1, fxQuery, "Search ${s.effects.size} effects", { fxQuery = it }) { i -> segPatch(mapOf("fx" to i)) })
        p.addView(fx, topMargin(12))

        val pal = card()
        pal.addView(cardTitle("Palette"))
        pal.addView(searchChips(s.palettes, seg?.pal ?: -1, palQuery, "Search ${s.palettes.size} palettes", { palQuery = it }) { i -> segPatch(mapOf("pal" to i)) })
        p.addView(pal, topMargin(12))

        if (st.segments.size > 1) {
            val sg = card()
            sg.addView(cardTitle("Segments", "Changes above apply to all segments. Edit them one by one in the WLED app tab."))
            for (x in st.segments) sg.addView(toggleRow(x.label, "LEDs ${x.start}–${x.stop - 1}", x.on) { on -> act { WledControl.segment(it, x.id, mapOf("on" to on)) } })
            p.addView(sg, topMargin(12))
        }
        if (seg != null) {
            val ex = card()
            ex.addView(toggleRow("Reverse", "Run effects the other way", seg.reverse) { v -> segPatch(mapOf("rev" to v)) })
            ex.addView(toggleRow("Mirror", "Mirror effects from the middle", seg.mirror) { v -> segPatch(mapOf("mi" to v)) })
            p.addView(ex, topMargin(12))
        }
    }

    private fun setColour(rgb: Int) {
        val ids = snap?.state?.segments?.map { it.id }.orEmpty().ifEmpty { listOf(0) }
        val cols = MutableList<Any?>(colourSlot + 1) { emptyList<Int>() }
        cols[colourSlot] = listOf((rgb shr 16) and 255, (rgb shr 8) and 255, rgb and 255)
        act { WledControl.set(it, mapOf("on" to true, "seg" to ids.map { id -> mapOf("id" to id, "col" to cols) })) }
    }

    /** A search box plus chips; the chip list refreshes as you type without losing the keyboard. */
    private fun searchChips(names: List<String>, selected: Int, query: String, hint: String, onQuery: (String) -> Unit, onPick: (Int) -> Unit): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
        val flow = FlowLayout(this, 6).apply { setPadding(0, dp(10), 0, 0) }
        fun fill(q: String) {
            flow.removeAllViews()
            names.withIndex().filter { (_, n) -> n.isNotBlank() && n != "RSVD" && n != "-" && (q.isBlank() || n.contains(q, true)) }
                .take(if (q.isBlank()) 400 else 120)
                .forEach { (i, n) -> flow.addView(chip(n, i == selected) { currentFocus?.clearFocus(); onPick(i) }) }
        }
        box.addView(EditText(this).apply {
            setText(query); this.hint = hint; textSize = 15f; setSingleLine()
            setTextColor(UiColors.text); setHintTextColor(UiColors.dim)
            background = rounded(UiColors.surface2, 14)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { val q = s?.toString().orEmpty(); onQuery(q); fill(q) }
            })
        })
        fill(query)
        box.addView(flow)
        return box
    }

    private fun topMargin(d: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(d) }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
}
