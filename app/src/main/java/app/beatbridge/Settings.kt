package app.beatbridge

import android.content.Context

enum class OutputMode { SOUND_SYNC, DDP }
enum class AudioSource { PHONE_AUDIO, MICROPHONE }

/**
 * Live settings shared by the UI and the service. The service reads these every frame, so
 * every change shows on the lights immediately.
 */
object Settings {
    @Volatile var wledIp = ""
    @Volatile var deviceName = ""
    @Volatile var outputMode = OutputMode.DDP
    @Volatile var source = AudioSource.PHONE_AUDIO
    @Volatile var multicast = true
    @Volatile var delayMs = 200
    @Volatile var sensitivity = 0.5f
    @Volatile var brightness = 0.85f
    @Volatile var ledCount = 60

    // Show
    @Volatile var autoShow = true
    @Volatile var showStyle = ShowStyle.CONCERT
    @Volatile var allowStrobe = true

    // Manual look (phone effects)
    @Volatile var effect = Effect.SPECTRUM
    @Volatile var palette: Palette = Palettes.byName("Sunset")
    @Volatile var mirror = true
    @Volatile var flip = false
    @Volatile var speed = 0.5f            // slider 0..1 → 0.25x..2.5x
    @Volatile var blur = 0.3f
    @Volatile var trails = 0.4f
    @Volatile var richColors = true
    @Volatile var paletteShift = 0f

    // Manual look (WLED effects)
    @Volatile var wledFx = -1
    @Volatile var wledPal = -1

    fun speedMultiplier() = 0.25f + speed * speed * 2.25f

    private const val PREFS = "beatbridge"

    private inline fun <reified T : Enum<T>> enumOr(name: String?, def: T): T =
        runCatching { enumValueOf<T>(name!!) }.getOrDefault(def)

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        wledIp = p.getString("ip", "") ?: ""
        deviceName = p.getString("device", "") ?: ""
        outputMode = enumOr(p.getString("mode", null), OutputMode.DDP)
        source = enumOr(p.getString("source", null), AudioSource.PHONE_AUDIO)
        multicast = p.getBoolean("multicast", true)
        delayMs = p.getInt("delay", 200)
        sensitivity = p.getFloat("sens", 0.5f)
        brightness = p.getFloat("bright", 0.85f)
        ledCount = p.getInt("leds", 60)
        autoShow = p.getBoolean("auto", true)
        showStyle = enumOr(p.getString("style", null), ShowStyle.CONCERT)
        allowStrobe = p.getBoolean("strobe", true)
        effect = enumOr(p.getString("effect", null), Effect.SPECTRUM)
        palette = Palettes.byName(p.getString("palette", "Sunset") ?: "Sunset")
        mirror = p.getBoolean("mirror", true)
        flip = p.getBoolean("flip", false)
        speed = p.getFloat("speed", 0.5f)
        blur = p.getFloat("blur", 0.3f)
        trails = p.getFloat("trails", 0.4f)
        richColors = p.getBoolean("rich", true)
        paletteShift = p.getFloat("hue", 0f)
        wledFx = p.getInt("wledFx", -1)
        wledPal = p.getInt("wledPal", -1)
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("ip", wledIp)
            .putString("device", deviceName)
            .putString("mode", outputMode.name)
            .putString("source", source.name)
            .putBoolean("multicast", multicast)
            .putInt("delay", delayMs)
            .putFloat("sens", sensitivity)
            .putFloat("bright", brightness)
            .putInt("leds", ledCount)
            .putBoolean("auto", autoShow)
            .putString("style", showStyle.name)
            .putBoolean("strobe", allowStrobe)
            .putString("effect", effect.name)
            .putString("palette", palette.name)
            .putBoolean("mirror", mirror)
            .putBoolean("flip", flip)
            .putFloat("speed", speed)
            .putFloat("blur", blur)
            .putFloat("trails", trails)
            .putBoolean("rich", richColors)
            .putFloat("hue", paletteShift)
            .putInt("wledFx", wledFx)
            .putInt("wledPal", wledPal)
            .apply()
    }
}
