package app.beatbridge

import android.content.Context

enum class OutputMode { SOUND_SYNC, DDP }
enum class AudioSource { PHONE_AUDIO, MICROPHONE }

/**
 * Live settings shared by the UI and the service. The service reads these every frame, so
 * moving a slider changes the lights immediately.
 */
object Settings {
    @Volatile var wledIp = ""
    @Volatile var outputMode = OutputMode.SOUND_SYNC
    @Volatile var source = AudioSource.PHONE_AUDIO
    @Volatile var multicast = true        // sound sync: all WLEDs on the network, else only wledIp
    @Volatile var delayMs = 200           // Bluetooth latency compensation
    @Volatile var sensitivity = 0.5f
    @Volatile var brightness = 1f
    @Volatile var effect = Effect.SPECTRUM
    @Volatile var mirror = true
    @Volatile var hueShift = 0f
    @Volatile var ledCount = 60

    private const val PREFS = "beatbridge"

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        wledIp = p.getString("ip", "") ?: ""
        outputMode = runCatching { OutputMode.valueOf(p.getString("mode", null)!!) }.getOrDefault(OutputMode.SOUND_SYNC)
        source = runCatching { AudioSource.valueOf(p.getString("source", null)!!) }.getOrDefault(AudioSource.PHONE_AUDIO)
        multicast = p.getBoolean("multicast", true)
        delayMs = p.getInt("delay", 200)
        sensitivity = p.getFloat("sens", 0.5f)
        brightness = p.getFloat("bright", 1f)
        effect = runCatching { Effect.valueOf(p.getString("effect", null)!!) }.getOrDefault(Effect.SPECTRUM)
        mirror = p.getBoolean("mirror", true)
        hueShift = p.getFloat("hue", 0f)
        ledCount = p.getInt("leds", 60)
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("ip", wledIp)
            .putString("mode", outputMode.name)
            .putString("source", source.name)
            .putBoolean("multicast", multicast)
            .putInt("delay", delayMs)
            .putFloat("sens", sensitivity)
            .putFloat("bright", brightness)
            .putString("effect", effect.name)
            .putBoolean("mirror", mirror)
            .putFloat("hue", hueShift)
            .putInt("leds", ledCount)
            .apply()
    }
}
