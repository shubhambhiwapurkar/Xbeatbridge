package app.beatbridge

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest

/**
 * Gemini Nano, the language model built into recent phones (Pixel 9/10, Galaxy S25/S26 and
 * others with AICore), through ML Kit's Prompt API. Runs fully on the phone: no account, no
 * internet, nothing leaves the device.
 *
 * Android only allows it while our app is on screen (background calls are refused), so the DJ
 * asks it when you open the app or tap "Ask the AI", and uses [DjBrain]'s rules otherwise.
 */
object NanoAi {
    enum class State(val label: String) {
        UNKNOWN("Checking…"), UNAVAILABLE("Not available on this phone"), DOWNLOADABLE("Ready to download"),
        DOWNLOADING("Downloading model…"), READY("On-device AI ready"), ERROR("AI error"),
    }

    @Volatile var state = State.UNKNOWN; private set
    private var model: GenerativeModel? = null

    private fun client(): GenerativeModel? = model ?: runCatching { Generation.getClient() }.getOrNull()?.also { model = it }

    suspend fun check(): State {
        val m = client() ?: return State.UNAVAILABLE.also { state = it }
        state = try {
            when (m.checkStatus()) {
                FeatureStatus.AVAILABLE -> State.READY
                FeatureStatus.DOWNLOADABLE -> State.DOWNLOADABLE
                FeatureStatus.DOWNLOADING -> State.DOWNLOADING
                else -> State.UNAVAILABLE
            }
        } catch (e: Throwable) { State.UNAVAILABLE }
        return state
    }

    /** Downloads the model (Android does it over Wi-Fi; it's shared with other apps). */
    suspend fun download(onProgress: (String) -> Unit): Boolean {
        val m = client() ?: return false
        state = State.DOWNLOADING
        var ok = false
        try {
            m.download().collect { s ->
                when (s) {
                    is DownloadStatus.DownloadStarted -> onProgress("Download started")
                    is DownloadStatus.DownloadProgress -> onProgress("Downloaded ${s.totalBytesDownloaded / 1_000_000} MB")
                    is DownloadStatus.DownloadCompleted -> ok = true
                    is DownloadStatus.DownloadFailed -> ok = false
                }
            }
        } catch (e: Throwable) { ok = false }
        state = if (ok) State.READY else State.ERROR
        return ok
    }

    /** Asks the model; null if it isn't ready, is busy, or we're in the background. */
    suspend fun ask(prompt: String, maxTokens: Int = 120): String? {
        if (state != State.READY) return null
        val m = client() ?: return null
        return try {
            val req = generateContentRequest(TextPart(prompt)) {
                temperature = 0.6f
                topK = 16
                maxOutputTokens = maxTokens
            }
            m.generateContent(req).candidates.firstOrNull()?.text?.trim()
        } catch (e: Throwable) { null }
    }
}
