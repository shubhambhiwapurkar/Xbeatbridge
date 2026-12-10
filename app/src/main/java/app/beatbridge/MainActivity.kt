package app.beatbridge

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : Activity(), AudioService.Listener {

    private val reqPerms = 1
    private val reqCapture = 2

    private lateinit var statusText: TextView
    private lateinit var startButton: Button
    private lateinit var spectrum: SpectrumView
    private lateinit var ddpSection: LinearLayout
    private lateinit var syncSection: LinearLayout
    private lateinit var ledCountEdit: EditText
    private lateinit var findResult: TextView

    private val accent = Color.parseColor("#FF8A3D")
    private val textMain = Color.parseColor("#E8EAF0")
    private val textDim = Color.parseColor("#9AA0AE")
    private val card = Color.parseColor("#181B22")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Settings.load(this)
        setContentView(buildUi())
        refreshSections()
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

    override fun onFrame(frame: AudioFrame) = spectrum.update(frame)

    override fun onStatus(text: String, running: Boolean) {
        statusText.text = text
        startButton.text = if (running) "Stop" else "Start light sync"
        (startButton.background as? GradientDrawable)?.setColor(if (running) Color.parseColor("#3A3F4B") else accent)
        if (!running) spectrum.clear()
    }

    // ---- start / stop ------------------------------------------------------------------------

    private fun onStartPressed() {
        Settings.save(this)
        if (AudioService.running) {
            startService(Intent(this, AudioService::class.java).setAction(AudioService.ACTION_STOP))
            return
        }
        if (Settings.outputMode == OutputMode.DDP && Settings.wledIp.isBlank()) {
            statusText.text = "Enter your WLED's IP address first"
            return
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
            // Android shows a "start recording/casting" prompt. Audio capture needs the whole
            // screen option, so ask for that one directly where Android supports it.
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
        if (resultCode != RESULT_OK || data == null) {
            statusText.text = "Capture was cancelled"
            return
        }
        startForegroundService(
            Intent(this, AudioService::class.java)
                .setAction(AudioService.ACTION_START)
                .putExtra(AudioService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(AudioService.EXTRA_RESULT_DATA, data),
        )
    }

    // ---- WLED lookup -------------------------------------------------------------------------

    private fun findWled() {
        val ip = Settings.wledIp.trim()
        if (ip.isEmpty()) { findResult.text = "Enter the IP shown in the WLED app first"; return }
        findResult.text = "Contacting $ip…"
        Thread {
            val msg = try {
                val conn = URL("http://$ip/json/info").openConnection() as HttpURLConnection
                conn.connectTimeout = 3000; conn.readTimeout = 3000
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val info = JSONObject(body)
                val count = info.getJSONObject("leds").getInt("count")
                val name = info.optString("name", "WLED")
                val ver = info.optString("ver", "?")
                val arch = info.optString("arch", "")
                val hasAudio = info.optJSONObject("u")?.has("AudioReactive") == true
                Settings.ledCount = count
                runOnUiThread { ledCountEdit.setText(count.toString()) }
                buildString {
                    append("Found \"$name\" (WLED $ver${if (arch.isNotEmpty()) ", $arch" else ""}), $count LEDs.\n")
                    append(
                        if (hasAudio) "Audio Reactive is installed: WLED sound effects mode will work. Set its Sync to Receive."
                        else "Audio Reactive not detected: use Phone effects mode (works on every WLED).",
                    )
                }
            } catch (e: Exception) {
                "Couldn't reach WLED at $ip (${e.javaClass.simpleName}). Same Wi-Fi?"
            }
            runOnUiThread { findResult.text = msg }
        }.start()
    }

    // ---- UI construction ---------------------------------------------------------------------

    private fun refreshSections() {
        ddpSection.visibility = if (Settings.outputMode == OutputMode.DDP) View.VISIBLE else View.GONE
        syncSection.visibility = if (Settings.outputMode == OutputMode.SOUND_SYNC) View.VISIBLE else View.GONE
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(32))
        }

        root.addView(TextView(this).apply {
            text = "BeatBridge"; textSize = 28f; setTextColor(textMain); typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "Your phone's music → WLED lights. Works with Bluetooth earphones."
            textSize = 14f; setTextColor(textDim); setPadding(0, dp(2), 0, dp(14))
        })

        spectrum = SpectrumView(this)
        root.addView(spectrum, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120)))

        statusText = TextView(this).apply {
            textSize = 14f; setTextColor(textMain); setPadding(0, dp(10), 0, dp(10))
        }
        root.addView(statusText)

        startButton = Button(this).apply {
            text = "Start light sync"; textSize = 18f; setTextColor(Color.WHITE); isAllCaps = false
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(accent) }
            setOnClickListener { onStartPressed() }
        }
        root.addView(startButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)))

        // --- WLED address
        val wled = section(root, "WLED")
        val ipEdit = EditText(this).apply {
            hint = "IP address, e.g. 192.168.1.50"; setText(Settings.wledIp)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_DONE; setTextColor(textMain); setHintTextColor(textDim)
            addTextChangedListener(watcher { Settings.wledIp = it })
        }
        wled.addView(ipEdit)
        wled.addView(Button(this).apply {
            text = "Check connection"; isAllCaps = false; setOnClickListener { Settings.wledIp = ipEdit.text.toString(); findWled() }
        })
        findResult = small("")
        wled.addView(findResult)

        // --- audio source
        val src = section(root, "Listen to")
        src.addView(radio(
            listOf("Phone audio (Spotify, YouTube…, even on Bluetooth)", "Microphone (music in the room)"),
            if (Settings.source == AudioSource.PHONE_AUDIO) 0 else 1,
        ) { Settings.source = if (it == 0) AudioSource.PHONE_AUDIO else AudioSource.MICROPHONE })
        src.addView(small("Changing this takes effect the next time you press Start."))

        // --- light mode
        val mode = section(root, "Light effects")
        mode.addView(radio(
            listOf("WLED's own sound effects (Sound Sync)", "Phone effects, LedFx style (any WLED)"),
            if (Settings.outputMode == OutputMode.SOUND_SYNC) 0 else 1,
        ) {
            Settings.outputMode = if (it == 0) OutputMode.SOUND_SYNC else OutputMode.DDP
            refreshSections()
        })

        syncSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        syncSection.addView(CheckBox(this).apply {
            text = "Send to every WLED on the Wi-Fi (multicast)"; isChecked = Settings.multicast; setTextColor(textMain)
            setOnCheckedChangeListener { _, c -> Settings.multicast = c }
        })
        syncSection.addView(small(
            "In WLED: Config → Usermods → Audio Reactive: enable it and set Sync to \"Receive\" (port 11988). " +
            "Then choose any effect marked ♪ or ♫. Needs an ESP32 build with Audio Reactive. " +
            "If nothing reacts, untick multicast so packets go straight to the IP above.",
        ))
        mode.addView(syncSection)

        ddpSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ddpSection.addView(label("Effect"))
        ddpSection.addView(Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, Effect.entries.map { it.label })
            setSelection(Settings.effect.ordinal)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { Settings.effect = Effect.entries[pos] }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        })
        ddpSection.addView(label("Number of LEDs"))
        ledCountEdit = EditText(this).apply {
            setText(Settings.ledCount.toString()); inputType = InputType.TYPE_CLASS_NUMBER; setTextColor(textMain)
            addTextChangedListener(watcher { s -> s.toIntOrNull()?.let { Settings.ledCount = it.coerceIn(1, 4096) } })
        }
        ddpSection.addView(ledCountEdit)
        ddpSection.addView(CheckBox(this).apply {
            text = "Mirror from the centre"; isChecked = Settings.mirror; setTextColor(textMain)
            setOnCheckedChangeListener { _, c -> Settings.mirror = c }
        })
        ddpSection.addView(slider("Brightness", 100, (Settings.brightness * 100).toInt(), { "$it%" }) { Settings.brightness = it / 100f })
        ddpSection.addView(slider("Colour shift", 100, (Settings.hueShift * 100).toInt(), { "$it" }) { Settings.hueShift = it / 100f })
        ddpSection.addView(small("WLED switches to live mode while this runs and goes back to normal a few seconds after you stop."))
        mode.addView(ddpSection)

        // --- tuning
        val tune = section(root, "Timing and feel")
        tune.addView(slider("Bluetooth delay", 600, Settings.delayMs, { "$it ms" }) { Settings.delayMs = it })
        tune.addView(small(
            "Bluetooth earphones play sound late (often 150 to 300 ms). The lights wait this long so they match " +
            "what you hear. Raise it if the lights flash before the beat, lower it if they flash after.",
        ))
        tune.addView(slider("Sensitivity", 100, (Settings.sensitivity * 100).toInt(), { "$it%" }) { Settings.sensitivity = it / 100f })

        // --- help
        val help = section(root, "Good to know")
        help.addView(small(
            "• Android asks to \"start recording or casting\". Choose the entire screen: that's how Android lets an app hear " +
            "other apps' audio. Nothing is recorded or saved, and no audio leaves the phone; only light levels are sent to WLED.\n" +
            "• Some apps block audio capture. If the meter stays flat while music plays, try another player or Microphone mode.\n" +
            "• Phone and WLED must be on the same Wi-Fi.",
        ))

        return ScrollView(this).apply { addView(root) }
    }

    private fun section(root: LinearLayout, title: String): LinearLayout {
        root.addView(TextView(this).apply {
            text = title.uppercase(); textSize = 12f; setTextColor(accent); typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f; setPadding(dp(4), dp(22), 0, dp(6))
        })
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(12))
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(card) }
        }
        root.addView(box)
        return box
    }

    private fun label(t: String) = TextView(this).apply {
        text = t; textSize = 14f; setTextColor(textMain); setPadding(0, dp(10), 0, dp(2))
    }

    private fun small(t: String) = TextView(this).apply {
        text = t; textSize = 13f; setTextColor(textDim); setPadding(0, dp(6), 0, dp(4)); setLineSpacing(0f, 1.15f)
    }

    private fun radio(options: List<String>, selected: Int, onPick: (Int) -> Unit): RadioGroup {
        val g = RadioGroup(this)
        options.forEachIndexed { i, o ->
            g.addView(RadioButton(this).apply { text = o; id = View.generateViewId(); setTextColor(textMain); tag = i })
        }
        (g.getChildAt(selected) as RadioButton).isChecked = true
        g.setOnCheckedChangeListener { grp, id -> onPick(grp.findViewById<View>(id).tag as Int) }
        return g
    }

    private fun slider(name: String, max: Int, value: Int, fmt: (Int) -> String, onChange: (Int) -> Unit): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(label(name), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val v = label(fmt(value)).apply { gravity = Gravity.END; setTextColor(accent) }
        row.addView(v)
        box.addView(row)
        box.addView(SeekBar(this).apply {
            this.max = max; progress = value
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { v.text = fmt(p); onChange(p) }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) { Settings.save(this@MainActivity) }
            })
        })
        return box
    }

    private fun watcher(onText: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { onText(s?.toString() ?: "") }
    }
}

/** 16-band meter plus a beat light, drawn from the same (delayed) frames the LEDs get. */
class SpectrumView(ctx: Context) : View(ctx) {
    private val bands = FloatArray(AudioAnalyzer.NUM_BANDS)
    private var beatGlow = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bg = Paint().apply { color = Color.parseColor("#181B22") }
    private val rect = RectF()
    private val colors = IntArray(AudioAnalyzer.NUM_BANDS) {
        Color.HSVToColor(floatArrayOf(it * 300f / AudioAnalyzer.NUM_BANDS, 0.85f, 1f))
    }

    fun update(f: AudioFrame) {
        for (i in bands.indices) bands[i] = f.bands[i] / 254f
        beatGlow = if (f.beat) 1f else beatGlow * 0.8f
        invalidate()
    }

    fun clear() { bands.fill(0f); beatGlow = 0f; invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val r = 14f * resources.displayMetrics.density
        rect.set(0f, 0f, w, h); c.drawRoundRect(rect, r, r, bg)
        val pad = 10f * resources.displayMetrics.density
        val dot = 12f * resources.displayMetrics.density
        val n = bands.size
        val gap = 4f * resources.displayMetrics.density
        val bw = (w - 2 * pad - dot * 2 - gap * (n - 1)) / n
        for (i in 0 until n) {
            val x = pad + i * (bw + gap)
            val bh = (h - 2 * pad) * bands[i].coerceAtLeast(0.02f)
            paint.color = colors[i]
            rect.set(x, h - pad - bh, x + bw, h - pad)
            c.drawRoundRect(rect, bw / 3, bw / 3, paint)
        }
        paint.color = Color.argb((60 + 195 * beatGlow).toInt(), 255, 138, 61)
        c.drawCircle(w - pad - dot / 2, pad + dot / 2, dot / 2, paint)
    }
}
