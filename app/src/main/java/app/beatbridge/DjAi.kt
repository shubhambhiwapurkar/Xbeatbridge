package app.beatbridge

/**
 * The AI the DJ talks to: Gemini Nano when the phone offers it and the app is on screen
 * (Android refuses it in the background), otherwise the downloaded backup model ([LocalAi]),
 * which also works in the background. Null answers mean "no AI right now": the DJ falls back
 * to [DjBrain]'s rules.
 */
object DjAi {
    private val nanoNow get() = NanoAi.state == NanoAi.State.READY && AiDj.foreground

    /** Whether a question asked now can get an answer. */
    val ready get() = nanoNow || LocalAi.usable

    /** Which AI is answering right now, for the screen. */
    val name: String get() = when {
        nanoNow -> "Gemini Nano"
        LocalAi.usable -> LocalAi.model.short
        NanoAi.state == NanoAi.State.READY -> "Gemini Nano (only while BeatBridge is open)"
        else -> "none: using the built-in rules"
    }

    suspend fun ask(prompt: String, maxTokens: Int = 120): String? {
        if (nanoNow) NanoAi.ask(prompt, maxTokens)?.let { return it }
        if (LocalAi.usable) return LocalAi.ask(prompt, maxTokens)
        return null
    }
}
