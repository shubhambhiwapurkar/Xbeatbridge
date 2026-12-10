package app.beatbridge.desktop

import app.beatbridge.MiniJson
import app.beatbridge.ShowConfig
import java.io.File

/**
 * Desktop settings: the shared [ShowConfig] plus desktop-only options. Saved as JSON in
 * %APPDATA%\BeatBridge\config.json (or ~/.config/beatbridge on other systems).
 */
object DesktopConfig : ShowConfig() {
    /** "system" = what the PC is playing (WASAPI loopback on Windows), else a Java Sound input name. */
    @Volatile var audioInput = "system"
    @Volatile var autoStartShow = true        // start the show as soon as the app opens
    @Volatile var minimizeToTray = true
    @Volatile var startWithWindows = false
    @Volatile var remotePort = 8787
    @Volatile var aiDj = false                // experimental: match the show to each song
    @Volatile var djFollowsSongs = true

    init {
        delayMs = 40          // wired speakers: much less latency than Bluetooth earphones
    }

    val dir: File by lazy {
        val base = System.getenv("APPDATA")?.let { File(it, "BeatBridge") }
            ?: File(System.getProperty("user.home"), ".config/beatbridge")
        base.apply { mkdirs() }
    }
    private val file get() = File(dir, "config.json")

    override fun toMap(): MutableMap<String, Any?> = super.toMap().apply {
        put("audioInput", audioInput); put("autoStartShow", autoStartShow); put("minimizeToTray", minimizeToTray)
        put("startWithWindows", startWithWindows); put("remotePort", remotePort)
        put("aiDj", aiDj); put("djFollowsSongs", djFollowsSongs)
    }

    override fun applyMap(m: Map<String, Any?>) {
        super.applyMap(m)
        m["audioInput"]?.let { audioInput = it.toString() }
        m["autoStartShow"]?.let { autoStartShow = bool(it) }
        m["minimizeToTray"]?.let { minimizeToTray = bool(it) }
        m["startWithWindows"]?.let { startWithWindows = bool(it) }
        m["remotePort"]?.let { remotePort = num(it).toInt().coerceIn(1024, 65535) }
        m["aiDj"]?.let { aiDj = bool(it) }
        m["djFollowsSongs"]?.let { djFollowsSongs = bool(it) }
    }

    fun load() {
        runCatching {
            if (!file.exists()) return
            val m = MiniJson.parse(file.readText()) as? Map<*, *> ?: return
            (m["config"] as? Map<*, *>)?.let { c -> applyMap(c.mapKeys { it.key.toString() }) }
            (m["devices"] as? List<*>)?.let { devicesFromList(it) }
        }
    }

    @Synchronized fun save() {
        runCatching {
            val tmp = File(dir, "config.json.tmp")
            tmp.writeText(MiniJson.stringify(mapOf("config" to toMap(), "devices" to devicesToList())))
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }
    }
}
