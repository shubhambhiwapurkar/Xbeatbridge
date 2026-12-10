package app.beatbridge

import android.content.Context

/** Where the phone gets its audio. */
enum class AudioSource {
    /** Other apps' playback via Android's capture permission (best quality, default). */
    PHONE_AUDIO,
    /** The room, through the microphone. */
    MICROPHONE,
    /**
     * Experimental: Android's old Visualizer on the global output mix. No "recording or casting"
     * prompt, but lower quality (8-bit, ~20 updates/s) and some phones return silence.
     */
    NO_PROMPT,
}

/**
 * The phone's settings: the shared [ShowConfig] plus phone-only options, saved in
 * SharedPreferences under the same keys the remote API uses.
 */
object Settings : ShowConfig() {
    @Volatile var source = AudioSource.PHONE_AUDIO

    // Experimental AI DJ
    @Volatile var aiDj = false
    @Volatile var djFollowsSongs = true      // retune the show for every new song
    @Volatile var djVoice = false
    @Volatile var djAutoQueue = false        // ask the music app to play the DJ's pick when a song ends

    private const val PREFS = "beatbridge"

    override fun toMap(): MutableMap<String, Any?> = super.toMap().apply {
        put("source", source.name); put("aiDj", aiDj); put("djFollowsSongs", djFollowsSongs); put("djVoice", djVoice); put("djAutoQueue", djAutoQueue)
    }

    override fun applyMap(m: Map<String, Any?>) {
        super.applyMap(m)
        m["source"]?.let { v -> runCatching { source = AudioSource.valueOf(v.toString()) } }
        m["aiDj"]?.let { aiDj = bool(it) }
        m["djFollowsSongs"]?.let { djFollowsSongs = bool(it) }
        m["djVoice"]?.let { djVoice = bool(it) }
        m["djAutoQueue"]?.let { djAutoQueue = bool(it) }
    }

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = p.getString("config", null)
        if (saved != null) {
            runCatching { (MiniJson.parse(saved) as? Map<*, *>)?.let { m -> applyMap(m.mapKeys { it.key.toString() }) } }
            runCatching { (MiniJson.parse(p.getString("devices", "[]") ?: "[]") as? List<*>)?.let { devicesFromList(it) } }
        } else {
            // Settings from version 1/2 of the app.
            runCatching {
                wledIp = p.getString("ip", "") ?: ""
                deviceName = p.getString("device", "") ?: ""
                ledCount = p.getInt("leds", 60)
                delayMs = p.getInt("delay", 200)
            }
            if (wledIp.isBlank()) devices.clear()
        }
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("config", MiniJson.stringify(toMap()))
            .putString("devices", MiniJson.stringify(devicesToList()))
            .apply()
    }
}
