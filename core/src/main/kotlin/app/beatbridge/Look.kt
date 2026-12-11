package app.beatbridge

/**
 * How the strip is split into zones, so long strips can run several effects at once.
 * Zones are mirrored so the strip stays symmetric. Each layout needs a minimum number of
 * LEDs per zone; on shorter strips the engine falls back to [fallback].
 */
enum class ZoneLayout(val label: String, val blurb: String, val minLeds: Int) {
    WHOLE("Whole strip", "One effect on every LED", 1),
    LAYERED("Layered", "A second effect glows on top of the first", 1),
    HALVES("Two halves", "Two effects meeting in the middle", 30),
    CENTRE("Centre + sides", "One effect in the middle, another on both sides", 45),
    THIRDS("Three zones", "A · B · A", 54),
    QUARTERS("Four zones", "A · B · B · A", 80);

    /** The best layout that fits [leds] LEDs. */
    fun fit(leds: Int): ZoneLayout = when {
        leds >= minLeds -> this
        this == QUARTERS -> THIRDS.fit(leds)
        this == THIRDS || this == CENTRE -> HALVES.fit(leds)
        this == HALVES -> LAYERED
        else -> WHOLE
    }

    /** True if this layout runs two effects. */
    val split get() = this != WHOLE
}

/** Extra layers that follow the drums on top of any effect. */
enum class Accent(val label: String) {
    NONE("None"),
    KICK_PUMP("Kick pump"),          // the whole strip ducks and pumps with the kick (like sidechain)
    HAT_SPARKLE("Hi-hat sparkle"),   // glitter on every hi-hat
    SNARE_FLASH("Snare flash"),      // a colour (or white) hit on every snare/clap
    BEAT_EDGES("Beat edges"),        // the ends of the strip light up on every beat
    DOWNBEAT_SWEEP("Bar sweep"),     // a bright band sweeps the strip on beat 1 of every bar
}

/**
 * Everything that describes what the strip shows: one or two effects, their palettes and the
 * zone layout. [second] is used when [layout] splits the strip; [palette2] colours it.
 */
data class Look(
    val main: Effect,
    val palette: Palette,
    val second: Effect? = null,
    val palette2: Palette = palette,
    val layout: ZoneLayout = ZoneLayout.WHOLE,
) {
    val label: String get() = when {
        second == null || !layout.split -> "${main.label} · ${palette.name}"
        else -> "${main.label} + ${second.label} · ${palette.name} (${layout.label})"
    }

    companion object {
        fun single(e: Effect, p: Palette) = Look(e, p)
    }
}
