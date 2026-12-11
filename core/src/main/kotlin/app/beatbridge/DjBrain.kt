package app.beatbridge

/** What is playing in the music app (from Android's media session or the PC). */
data class Track(val title: String, val artist: String = "", val album: String = "", val app: String = "") {
    val label get() = if (artist.isBlank()) title else "$artist – $title"
}

/** How the DJ wants the lights for a song. */
data class DjDecision(
    val style: ShowStyle,
    val palettes: List<String>,
    val reason: String,
    /** Songs the DJ would play next ("Artist - Title"), if it has ideas. */
    val nextSongs: List<String> = emptyList(),
    val fromAi: Boolean = false,
    /** Effects that suit the song (Effect names); Auto Show favours them. */
    val effects: List<String> = emptyList(),
)

/** A spoken or typed command for the DJ. */
sealed class DjCommand {
    data class Style(val style: ShowStyle) : DjCommand()
    data class Colours(val palettes: List<String>) : DjCommand()
    data class UseEffect(val effect: Effect) : DjCommand()
    data class Strobe(val on: Boolean) : DjCommand()
    data class Brightness(val delta: Float) : DjCommand()
    data class Play(val query: String) : DjCommand()
    object Skip : DjCommand()
    object NextScene : DjCommand()
    object Flash : DjCommand()
    object StartShow : DjCommand()
    object StopShow : DjCommand()
    object AutoShow : DjCommand()
    /** Not understood by the rules; the on-device AI may still handle it. */
    data class Unknown(val text: String) : DjCommand()
}

/**
 * The AI DJ's rule-based half. Works on every phone and PC with no model: reads the song's
 * title/artist/album for genre and mood words and mixes in how loud and busy the music is.
 * When an on-device model (Gemini Nano) is available, [prompt] asks it the same question and
 * [parseAnswer] turns its reply into a [DjDecision]; anything it gets wrong falls back here.
 */
object DjBrain {
    private class Rule(
        val words: List<String>, val style: ShowStyle, val palettes: List<String>, val why: String,
        val effects: List<Effect> = emptyList(),
    )

    private val chillFx = listOf(Effect.LAVA, Effect.BREATHE, Effect.AURORA, Effect.WAVELENGTH, Effect.PLASMA)
    private val clubFx = listOf(Effect.STROBE_CHASE, Effect.GLITCH, Effect.SHOCKWAVE, Effect.CHASE)
    private val festivalFx = listOf(Effect.HEARTBEAT, Effect.FIREWORKS, Effect.COMETS, Effect.KALEIDO)
    private val rockFx = listOf(Effect.FIRE, Effect.DRUMS, Effect.POWER, Effect.METEORS)
    private val hipHopFx = listOf(Effect.DRUMS, Effect.HEARTBEAT, Effect.PULSE, Effect.BANDS)
    private val popFx = listOf(Effect.CHASE, Effect.KALEIDO, Effect.RIPPLES, Effect.SPARKLE)

    // Order matters: the first matching rule wins. Words are matched on word boundaries.
    private val rules = listOf(
        Rule(listOf("lofi", "lo-fi", "chillhop", "sleep", "rain sounds", "study", "ambient", "meditation", "spa", "acoustic", "unplugged", "piano"),
            ShowStyle.CHILL, listOf("Ocean", "Deep sea", "Aurora", "Warm white"), "calm, slow song", chillFx),
        Rule(listOf("jazz", "soul", "blues", "bossa", "r&b", "rnb", "neo soul", "candle", "romantic", "love song"),
            ShowStyle.CHILL, listOf("Gold", "Warm white", "Lava", "Sunset"), "warm, smooth sound", listOf(Effect.LAVA, Effect.BREATHE, Effect.PITCH, Effect.WAVELENGTH)),
        Rule(listOf("techno", "hardstyle", "dubstep", "drum and bass", "dnb", "trance", "psytrance", "rave", "bass house", "hard dance", "industrial"),
            ShowStyle.CLUB, listOf("Neon", "Ice", "Toxic", "Cyberpunk"), "club music: hard cuts and strobes", clubFx),
        Rule(listOf("edm", "house", "remix", "mix", "festival", "drop", "big room", "electro", "tomorrowland", "ultra"),
            ShowStyle.CONCERT, listOf("Neon", "Cyberpunk", "Party", "Ice"), "festival energy: builds and drops", festivalFx),
        Rule(listOf("metal", "rock", "punk", "grunge", "hardcore", "metalcore"),
            ShowStyle.CONCERT, listOf("Fire", "Blood moon", "Lava"), "rock show: fire and red", rockFx),
        Rule(listOf("synthwave", "retrowave", "vaporwave", "outrun", "80s", "city pop"),
            ShowStyle.PARTY, listOf("Vaporwave", "Cyberpunk", "Sunset"), "retro synth colours", listOf(Effect.SCANNER, Effect.MARCHING, Effect.CENTRE, Effect.WATERFALL)),
        Rule(listOf("christmas", "xmas", "holiday", "jingle", "santa"),
            ShowStyle.PARTY, listOf("Forest", "Blood moon", "Gold"), "holiday colours", listOf(Effect.STARFIELD, Effect.SPARKLE, Effect.FIREWORKS)),
        Rule(listOf("bollywood", "bhangra", "punjabi", "desi", "garba", "dandiya", "latin", "reggaeton", "salsa", "afrobeat", "afrobeats", "k-pop", "kpop", "j-pop"),
            ShowStyle.PARTY, listOf("Party", "Rainbow", "Candy", "Gold"), "dance party colours", popFx + Effect.FIREWORKS),
        Rule(listOf("hip hop", "hip-hop", "rap", "trap", "drill", "grime"),
            ShowStyle.CLUB, listOf("Blood moon", "Gold", "Cyberpunk", "Neon"), "heavy beats", hipHopFx),
        Rule(listOf("pop", "dance", "party", "summer", "disco", "funk"),
            ShowStyle.PARTY, listOf("Candy", "Party", "Rainbow", "Sunset"), "bright pop colours", popFx),
        Rule(listOf("ocean", "sea", "wave", "blue", "rain", "water"), ShowStyle.CHILL, listOf("Ocean", "Deep sea", "Ice"), "a song about water", listOf(Effect.RIPPLES, Effect.WAVELENGTH, Effect.RAIN)),
        Rule(listOf("fire", "flame", "burn", "hell", "inferno"), ShowStyle.CONCERT, listOf("Fire", "Lava", "Blood moon"), "a song about fire", listOf(Effect.FIRE, Effect.FIREWORKS)),
        Rule(listOf("night", "midnight", "moon", "dark", "neon"), ShowStyle.CLUB, listOf("Deep sea", "Neon", "Cyberpunk"), "night-time mood", listOf(Effect.STARFIELD, Effect.SCANNER, Effect.COMETS)),
        Rule(listOf("sun", "sunset", "sunrise", "golden", "gold"), ShowStyle.PARTY, listOf("Sunset", "Gold"), "sunny mood", listOf(Effect.FLOW, Effect.KALEIDO, Effect.BREATHE)),
        Rule(listOf("forest", "green", "jungle", "nature"), ShowStyle.CHILL, listOf("Forest", "Aurora"), "green and natural", listOf(Effect.AURORA, Effect.LAVA, Effect.RAIN)),
        Rule(listOf("ice", "snow", "winter", "frozen", "cold"), ShowStyle.CHILL, listOf("Ice", "Ocean"), "icy colours", listOf(Effect.STARFIELD, Effect.AURORA, Effect.SPARKLE)),
    )

    /** Picks a look for [track]. [energy] is 0–1: how loud/busy the music has been recently. */
    fun forTrack(track: Track, energy: Float = 0.5f): DjDecision {
        val text = " " + "${track.title} ${track.artist} ${track.album}".lowercase().replace(Regex("[^a-z0-9&\\- ]"), " ") + " "
        val rule = rules.firstOrNull { r -> r.words.any { w -> text.contains(" $w ") } }
        if (rule != null) {
            // A "chill" keyword on a pounding track (or the other way round) is overruled by the audio.
            val style = when {
                rule.style == ShowStyle.CHILL && energy > 0.75f -> ShowStyle.PARTY
                rule.style != ShowStyle.CHILL && energy < 0.2f -> ShowStyle.CHILL
                else -> rule.style
            }
            // Effects follow the style the audio settled on, so a pounding "piano" track doesn't get lava lamps.
            val fx = if (style == rule.style) rule.effects else effectsFor(style)
            return DjDecision(style, rule.palettes, rule.why, effects = fx.map { it.name })
        }
        return when {
            energy > 0.7f -> DjDecision(ShowStyle.CONCERT, listOf("Neon", "Party", "Cyberpunk"), "high-energy song", effects = festivalFx.map { it.name })
            energy > 0.45f -> DjDecision(ShowStyle.PARTY, listOf("Sunset", "Candy", "Vaporwave", "Aurora"), "upbeat song", effects = popFx.map { it.name })
            else -> DjDecision(ShowStyle.CHILL, listOf("Aurora", "Ocean", "Lava"), "mellow song", effects = chillFx.map { it.name })
        }
    }

    private fun effectsFor(style: ShowStyle) = when (style) {
        ShowStyle.CHILL -> chillFx
        ShowStyle.CLUB -> clubFx
        ShowStyle.CONCERT -> festivalFx
        ShowStyle.PARTY -> popFx
    }

    /**
     * The question for an on-device language model. Short (~300 tokens): Gemini Nano has a
     * ~4k token window and the backup models are small. [bpm] is the measured tempo (0 = unknown).
     */
    fun prompt(track: Track, energy: Float, previous: List<String> = emptyList(), bpm: Float = 0f): String = buildString {
        append("You are a lighting DJ for LED strips. Song: \"${track.title}\"")
        if (track.artist.isNotBlank()) append(" by ${track.artist}")
        append(". Measured energy ${"%.1f".format(java.util.Locale.US, energy)} (0 calm .. 1 intense)")
        if (bpm > 0f) append(", tempo ${bpm.toInt()} BPM")
        append(".\n")
        append("Styles: ${ShowStyle.entries.joinToString { it.name.lowercase() }}.\n")
        append("Palettes: ${Palettes.all.joinToString { it.name }}.\n")
        append("Effects: ${Effect.entries.joinToString { it.name.lowercase() }}.\n")
        if (previous.isNotEmpty()) append("Recently played: ${previous.takeLast(5).joinToString("; ")}.\n")
        append("Reply with JSON only: {\"style\":\"...\",\"palettes\":[\"...\",\"...\"],\"effects\":[\"...\",\"...\",\"...\"],\"reason\":\"max 8 words\",\"next\":[\"Artist - Title\",\"Artist - Title\"]}")
    }

    /** Parses the model's JSON reply; tolerant of code fences and chatter around it. Null if unusable. */
    fun parseAnswer(text: String): DjDecision? {
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val m = runCatching { MiniJson.parse(text.substring(start, end + 1)) as? Map<*, *> }.getOrNull() ?: return null
        val style = ShowStyle.entries.firstOrNull { it.name.equals(m["style"]?.toString()?.trim(), true) } ?: return null
        val pals = (m["palettes"] as? List<*>).orEmpty().mapNotNull { n ->
            Palettes.all.firstOrNull { it.name.equals(n?.toString()?.trim(), true) }?.name
        }.distinct()
        val next = (m["next"] as? List<*>).orEmpty().mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.length in 3..80 } }.take(3)
        val fx = (m["effects"] as? List<*>).orEmpty().mapNotNull { n ->
            val q = n?.toString()?.trim().orEmpty().replace(' ', '_')
            Effect.entries.firstOrNull { it.name.equals(q, true) || it.label.replace(' ', '_').equals(q, true) }?.name
        }.distinct().take(5)
        val reason = m["reason"]?.toString()?.take(60).orEmpty().ifBlank { "picked by on-device AI" }
        return DjDecision(style, pals.ifEmpty { forTrackPalettes(style) }, reason, next, fromAi = true,
            effects = fx.ifEmpty { effectsFor(style).map { it.name } })
    }

    private fun forTrackPalettes(style: ShowStyle) = style.palettes.take(3)

    private val colourWords = mapOf(
        "red" to listOf("Blood moon", "Fire"), "orange" to listOf("Fire", "Sunset"), "yellow" to listOf("Gold"),
        "gold" to listOf("Gold"), "green" to listOf("Forest", "Toxic"), "blue" to listOf("Ocean", "Deep sea"),
        "purple" to listOf("Cyberpunk", "Vaporwave"), "pink" to listOf("Candy", "Vaporwave"), "white" to listOf("Warm white", "Ice"),
        "rainbow" to listOf("Rainbow"), "warm" to listOf("Warm white", "Sunset", "Gold"), "cool" to listOf("Ice", "Ocean"),
    )

    /** Understands short commands such as "more energy", "make it blue", "play Daft Punk", "skip". */
    fun parseCommand(raw: String): DjCommand {
        val t = raw.lowercase().trim().trimEnd('.', '!', '?')
        fun has(vararg w: String) = w.any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(t) }

        Regex("^(?:hey dj,? |dj,? )?(?:play|put on|queue)\\s+(.+)$").find(t)?.let { return DjCommand.Play(it.groupValues[1].trim()) }
        if (has("skip", "next song", "next track", "change the song")) return DjCommand.Skip
        if (has("stop the show", "lights off", "stop lights")) return DjCommand.StopShow
        if (has("start the show", "lights on", "start lights")) return DjCommand.StartShow
        if (has("no strobe", "no strobes", "stop strobe", "stop strobes", "stop the strobe", "strobe off", "strobes off", "stop flashing", "no flashing", "no flashes"))
            return DjCommand.Strobe(false)
        if (has("strobe", "strobes", "strobes on")) return DjCommand.Strobe(true)
        if (has("flash", "boom")) return DjCommand.Flash
        if (has("auto show", "you choose", "your choice", "surprise me")) return DjCommand.AutoShow
        if (has("brighter", "more light", "turn it up", "louder lights")) return DjCommand.Brightness(+0.2f)
        if (has("dimmer", "darker", "less light", "too bright", "turn it down")) return DjCommand.Brightness(-0.2f)
        if (has("less energy", "calm", "chill", "relax", "slow", "sleep", "mellow")) return DjCommand.Style(ShowStyle.CHILL)
        if (has("club", "rave", "harder", "techno")) return DjCommand.Style(ShowStyle.CLUB)
        if (has("party", "fun", "colourful", "colorful", "dance")) return DjCommand.Style(ShowStyle.PARTY)
        if (has("concert", "more energy", "hype", "go crazy", "festival", "energy")) return DjCommand.Style(ShowStyle.CONCERT)
        Palettes.all.firstOrNull { has(it.name.lowercase()) }?.let { return DjCommand.Colours(listOf(it.name)) }
        colourWords.entries.firstOrNull { has(it.key) }?.let { return DjCommand.Colours(it.value) }
        Effect.entries.firstOrNull { has(it.label.lowercase()) }?.let { return DjCommand.UseEffect(it) }
        if (has("next", "change", "switch it up", "something else", "different")) return DjCommand.NextScene
        return DjCommand.Unknown(raw)
    }
}
