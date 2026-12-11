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
            // A wider pool (up to 6 effects) so the live DJ has room to move during the song.
            val pool = (fx + effectsFor(style)).distinct().take(6)
            return DjDecision(style, rule.palettes, rule.why, effects = pool.map { it.name })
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
        append("Pick 3-4 palettes and 4-6 effects. ")
        append("Reply with JSON only: {\"style\":\"...\",\"palettes\":[\"...\",\"...\",\"...\"],\"effects\":[\"...\",\"...\",\"...\",\"...\"],\"reason\":\"max 8 words\",\"next\":[\"Artist - Title\",\"Artist - Title\"]}")
    }

    /** Parses the model's JSON reply; tolerant of code fences and chatter around it. Null if unusable. */
    fun parseAnswer(text: String, defaultStyle: ShowStyle? = null): DjDecision? {
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val m = runCatching { MiniJson.parse(text.substring(start, end + 1)) as? Map<*, *> }.getOrNull() ?: return null
        val style = ShowStyle.entries.firstOrNull { it.name.equals(m["style"]?.toString()?.trim(), true) } ?: defaultStyle ?: return null
        val pals = (m["palettes"] as? List<*>).orEmpty().mapNotNull { n ->
            Palettes.all.firstOrNull { it.name.equals(n?.toString()?.trim(), true) }?.name
        }.distinct().take(4)
        val next = (m["next"] as? List<*>).orEmpty().mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.length in 3..80 } }.take(3)
        val fx = (m["effects"] as? List<*>).orEmpty().mapNotNull { n ->
            val q = n?.toString()?.trim().orEmpty().replace(' ', '_')
            Effect.entries.firstOrNull { it.name.equals(q, true) || it.label.replace(' ', '_').equals(q, true) }?.name
        }.distinct().take(6)
        val reason = m["reason"]?.toString()?.take(60).orEmpty().ifBlank { "picked by on-device AI" }
        return DjDecision(style, pals.ifEmpty { forTrackPalettes(style) }, reason, next, fromAi = true,
            effects = fx.ifEmpty { effectsFor(style).map { it.name } })
    }

    private fun forTrackPalettes(style: ShowStyle) = style.palettes.take(3)

    // ---- the live DJ: re-picks for every part of the song -------------------------------------

    /** Palettes that sit close together (hue family), so a section change keeps the song's identity. */
    private val family: Map<String, List<String>> = mapOf(
        "Rainbow" to listOf("Party", "Candy", "Vaporwave"),
        "Sunset" to listOf("Gold", "Fire", "Candy", "Lava"),
        "Ocean" to listOf("Deep sea", "Ice", "Aurora"),
        "Neon" to listOf("Cyberpunk", "Vaporwave", "Toxic"),
        "Fire" to listOf("Lava", "Blood moon", "Sunset", "Gold"),
        "Aurora" to listOf("Ocean", "Forest", "Vaporwave", "Deep sea"),
        "Cyberpunk" to listOf("Neon", "Vaporwave", "Deep sea"),
        "Vaporwave" to listOf("Candy", "Cyberpunk", "Aurora"),
        "Forest" to listOf("Aurora", "Toxic", "Ocean"),
        "Lava" to listOf("Fire", "Blood moon", "Sunset"),
        "Ice" to listOf("Ocean", "Deep sea", "Warm white"),
        "Party" to listOf("Rainbow", "Candy", "Neon"),
        "Candy" to listOf("Vaporwave", "Party", "Sunset"),
        "Gold" to listOf("Sunset", "Warm white", "Fire"),
        "Blood moon" to listOf("Fire", "Lava", "Cyberpunk"),
        "Toxic" to listOf("Forest", "Neon", "Ice"),
        "Deep sea" to listOf("Ocean", "Cyberpunk", "Aurora"),
        "Warm white" to listOf("Gold", "Sunset", "Ice"),
    )
    private val calmPalettes = setOf("Ocean", "Deep sea", "Ice", "Aurora", "Forest", "Warm white", "Vaporwave", "Lava")
    private val brightPalettes = setOf("Ice", "Neon", "Toxic", "Gold", "Candy", "Rainbow", "Cyberpunk", "Warm white")
    private val hotPalettes = setOf("Fire", "Blood moon", "Neon", "Party", "Toxic", "Cyberpunk", "Lava", "Rainbow", "Sunset")

    /** The traits that suit each part of a song. */
    private fun sectionTraits(section: Section): Set<Trait> = when (section) {
        Section.BREAKDOWN, Section.INTRO -> setOf(Trait.FLOW, Trait.MELODY)
        Section.BUILD -> setOf(Trait.GRID, Trait.SNARE)
        Section.DROP, Section.PEAK -> setOf(Trait.KICK, Trait.BASS, Trait.HITS)
        Section.GROOVE -> emptySet()
    }

    /**
     * Varies the song's look for the part of the song that is playing now, like a lighting DJ
     * riding the faders: breakdowns go cool and flowing, build-ups brighten and lock to the grid,
     * drops and peaks get the hottest colours of the song's family and punchy effects, grooves
     * mix the song's own set with fresh picks. At least one palette always comes from the song's
     * family so the song keeps its identity. [turn] rotates the picks so the same section type
     * doesn't get the same subset twice in a row (pass a counter that grows with each call).
     */
    fun forSection(base: DjDecision, section: Section, energy: Float, bpm: Float = 0f, turn: Int = 0): DjDecision {
        val rnd = java.util.Random(31L * turn + section.ordinal * 7L + base.palettes.hashCode())
        val known = base.palettes.filter { n -> Palettes.all.any { it.name == n } }
        val songFamily = (known + known.flatMap { family[it].orEmpty() }).distinct()

        val mood: Set<String>? = when (section) {
            Section.BREAKDOWN, Section.INTRO -> calmPalettes
            Section.BUILD -> brightPalettes
            Section.DROP, Section.PEAK -> hotPalettes
            Section.GROOVE -> null
        }
        val pals = ArrayList<String>()
        if (mood == null) {
            // Groove: the song's own palettes plus one fresh neighbour.
            pals += known.shuffled(rnd).take(2)
            songFamily.filter { it !in known }.shuffled(rnd).firstOrNull()?.let { pals += it }
        } else {
            pals += songFamily.filter { it in mood }.shuffled(rnd).take(2)
            if (pals.isEmpty()) pals += mood.shuffled(rnd).take(2)
            // Identity: keep one palette from the song's family.
            if (pals.none { it in songFamily }) songFamily.shuffled(rnd).firstOrNull()?.let { pals += it }
            mood.filter { it !in pals }.shuffled(rnd).firstOrNull()?.let { if (pals.size < 3) pals += it }
        }
        if (pals.isEmpty()) pals += base.palettes.ifEmpty { listOf("Party") }

        // Style escalates when the music clearly disagrees with the song's base style.
        val style = when {
            base.style == ShowStyle.CHILL && (section == Section.DROP || section == Section.PEAK) && energy > 0.6f -> ShowStyle.PARTY
            base.style == ShowStyle.CHILL && section == Section.BUILD && energy > 0.7f -> ShowStyle.PARTY
            else -> base.style
        }

        val baseFx = base.effects.mapNotNull { n -> Effect.entries.firstOrNull { it.name.equals(n, true) } }
        val want = sectionTraits(section)
        val calmOnly = style == ShowStyle.CHILL
        fun ok(e: Effect) = !(calmOnly && (Trait.FLASHY in e.traits || e.energy == Energy.PEAK))
        val fx = ArrayList<Effect>()
        if (want.isEmpty()) {
            fx += baseFx.filter { ok(it) }.shuffled(rnd).take(3)
        } else {
            fx += baseFx.filter { ok(it) && it.traits.any { t -> t in want } }.shuffled(rnd).take(2)
            if (section == Section.BREAKDOWN || section == Section.INTRO) fx.removeAll { Trait.FLASHY in it.traits }
        }
        val fresh = Effect.entries.filter { e ->
            e !in fx && ok(e) && (want.isEmpty() || e.traits.any { it in want }) &&
                !((section == Section.BREAKDOWN || section == Section.INTRO) && (Trait.FLASHY in e.traits || e.energy == Energy.PEAK))
        }.shuffled(rnd)
        fx += fresh.take((5 - fx.size).coerceAtLeast(2))
        val tempo = if (bpm > 0f) ", ${bpm.toInt()} BPM" else ""
        return DjDecision(style, pals.distinct().take(4), "${section.label}$tempo", base.nextSongs, fromAi = false,
            effects = fx.distinct().take(6).map { it.name })
    }

    /**
     * A short question for the on-device model during the song: what should the lights do for the
     * part that is starting now? ~200 tokens, so even the small backup model answers in seconds.
     */
    fun livePrompt(track: Track, section: Section, energy: Float, bpm: Float, recentLooks: List<String> = emptyList()): String = buildString {
        append("Live LED light DJ. Song \"${track.title.take(60)}\"")
        if (track.artist.isNotBlank()) append(" by ${track.artist.take(40)}")
        append(". Now: ${section.label}, energy ${"%.1f".format(java.util.Locale.US, energy)}")
        if (bpm > 0f) append(", ${bpm.toInt()} BPM")
        append(".\n")
        if (recentLooks.isNotEmpty()) append("Just used: ${recentLooks.takeLast(2).joinToString("; ").take(120)}. Change it up.\n")
        append("Palettes: ${Palettes.all.joinToString(",") { it.name }}.\n")
        append("Effects: ${Effect.entries.joinToString(",") { it.name.lowercase() }}.\n")
        append("JSON only: {\"palettes\":[2-3 names],\"effects\":[3-5 names],\"reason\":\"max 6 words\"}")
    }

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
