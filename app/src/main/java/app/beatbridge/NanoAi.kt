package app.beatbridge

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig

/**
 * Gemini Nano, the language model built into recent phones (Pixel 9/10, Galaxy S25/S26 and
 * others with AICore), through ML Kit's Prompt API. Runs fully on the phone: no account, no
 * internet, nothing leaves the device.
 *
 * Android only allows it while our app is on screen (background calls are refused), so the DJ
 * asks it when you open the app or tap "Ask the AI", and uses [DjBrain]'s rules (or the backup
 * model, [LocalAi]) otherwise.
 *
 * Phones differ in which Gemini Nano variants they offer, so [check] tries every model
 * configuration ML Kit knows (default, stable fast/full, preview full/fast) and keeps the best
 * one. Whatever Google answers is kept in [reason] and [diagnostics], so the screen can say
 * exactly why it isn't available instead of a generic message.
 */
object NanoAi {
    enum class State(val label: String) {
        UNKNOWN("Checking…"), UNAVAILABLE("Not available on this phone"), DOWNLOADABLE("Ready to download"),
        DOWNLOADING("Downloading model…"), READY("Gemini Nano ready"), ERROR("AI error"),
    }

    @Volatile var state = State.UNKNOWN; private set
    /** One plain-English sentence on why Gemini Nano isn't usable (empty when it is). */
    @Volatile var reason = ""; private set
    /** Multi-line report: AICore and Private Compute Services versions, each config's answer, model name. */
    @Volatile var diagnostics = "Not checked yet."; private set
    /** Name of the model the phone reports (e.g. "nano-v2"), when it does. */
    @Volatile var modelName: String? = null; private set

    private var model: GenerativeModel? = null

    private class Config(val label: String, val stage: Int?, val pref: Int?)

    private val configs = listOf(
        Config("default", null, null),
        Config("stable / fast", ModelReleaseStage.STABLE, ModelPreference.FAST),
        Config("stable / full", ModelReleaseStage.STABLE, ModelPreference.FULL),
        Config("preview / full", ModelReleaseStage.PREVIEW, ModelPreference.FULL),
        Config("preview / fast", ModelReleaseStage.PREVIEW, ModelPreference.FAST),
    )

    private fun clientFor(c: Config): GenerativeModel =
        if (c.stage == null) Generation.getClient()
        else Generation.getClient(generationConfig {
            modelConfig = modelConfig {
                releaseStage = c.stage
                preference = c.pref ?: ModelPreference.FULL
            }
        })

    /** Plain English for ML Kit / AICore error codes. */
    fun explain(code: Int): String = when (code) {
        GenAiException.ErrorCode.NOT_AVAILABLE -> "Gemini Nano isn't available on this phone or for this app (yet)"
        GenAiException.ErrorCode.NOT_SUPPORTED -> "Google doesn't support this phone for Gemini Nano in apps"
        GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE -> "AICore needs an update (Play Store → AICore → Update), or the phone needs a system update"
        GenAiException.ErrorCode.FEATURE_NOT_FOUND -> "AICore on this phone doesn't have the Prompt API (update AICore, or the phone isn't on Google's list yet)"
        GenAiException.ErrorCode.AICORE_INCOMPATIBLE -> "the AICore app is missing or too old (install/update AICore from the Play Store)"
        GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED -> "Android only allows it while BeatBridge is on screen"
        GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> "Android's AI battery quota for this app is used up; try again later"
        GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE -> "not enough free storage to download the model"
        GenAiException.ErrorCode.BUSY -> "the AI is busy with another app; try again in a moment"
        else -> "error code $code"
    }

    private fun statusName(s: Int) = when (s) {
        FeatureStatus.AVAILABLE -> "AVAILABLE"
        FeatureStatus.DOWNLOADABLE -> "DOWNLOADABLE"
        FeatureStatus.DOWNLOADING -> "DOWNLOADING"
        FeatureStatus.UNAVAILABLE -> "UNAVAILABLE"
        else -> "status $s"
    }

    private fun rank(s: Int) = when (s) {
        FeatureStatus.AVAILABLE -> 3
        FeatureStatus.DOWNLOADING -> 2
        FeatureStatus.DOWNLOADABLE -> 1
        else -> 0
    }

    private fun pkgLine(ctx: Context, label: String, pkg: String): String = try {
        val pm = ctx.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                   else @Suppress("DEPRECATION") pm.getPackageInfo(pkg, 0)
        val enabled = info.applicationInfo?.enabled != false
        "$label: installed, version ${info.versionName ?: "?"}${if (enabled) "" else " (DISABLED: turn it on in Settings → Apps)"}"
    } catch (e: PackageManager.NameNotFoundException) {
        "$label: not installed"
    } catch (e: Throwable) {
        "$label: couldn't check (${e.javaClass.simpleName})"
    }

    /** Asks the phone which Gemini Nano variant is usable. Safe to call again ("Check again"). */
    suspend fun check(ctx: Context): State {
        state = State.UNKNOWN
        val lines = ArrayList<String>()
        lines += "Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val aicore = pkgLine(ctx, "AICore", "com.google.android.aicore")
        lines += aicore
        lines += pkgLine(ctx, "Private Compute Services", "com.google.android.as.oss")

        var best: GenerativeModel? = null
        var bestStatus = FeatureStatus.UNAVAILABLE
        var firstErrorText: String? = null
        for (c in configs) {
            val m = try { clientFor(c) } catch (e: Throwable) {
                lines += "• ${c.label}: couldn't create (${e.javaClass.simpleName}: ${e.message?.take(80)})"
                continue
            }
            lines += try {
                val s = m.checkStatus()
                if (rank(s) > rank(bestStatus)) {
                    best?.let { runCatching { it.close() } }
                    best = m; bestStatus = s
                } else runCatching { m.close() }
                "• ${c.label}: ${statusName(s)}"
            } catch (e: GenAiException) {
                runCatching { m.close() }
                if (firstErrorText == null) firstErrorText = explain(e.errorCode)
                "• ${c.label}: error ${e.errorCode} (AICore ${e.aiCoreErrorCode}): ${explain(e.errorCode)}" +
                    (e.message?.let { "\n    ${it.take(120)}" } ?: "")
            } catch (e: Throwable) {
                runCatching { m.close() }
                "• ${c.label}: ${e.javaClass.simpleName}: ${e.message?.take(100)}"
            }
            if (bestStatus == FeatureStatus.AVAILABLE) break
        }

        model?.let { old -> if (old !== best) runCatching { old.close() } }
        model = best
        state = when (bestStatus) {
            FeatureStatus.AVAILABLE -> State.READY
            FeatureStatus.DOWNLOADABLE -> State.DOWNLOADABLE
            FeatureStatus.DOWNLOADING -> State.DOWNLOADING
            else -> State.UNAVAILABLE
        }
        modelName = null
        if (state == State.READY) {
            modelName = try { best?.getBaseModelName()?.takeIf { it.isNotBlank() } } catch (e: Throwable) { null }
            modelName?.let { lines += "Model: $it" }
        }
        reason = if (state != State.UNAVAILABLE) "" else firstErrorText ?: when {
            aicore.endsWith("not installed") -> "the AICore app isn't on this phone, so Android doesn't offer Gemini Nano to apps"
            aicore.contains("DISABLED") -> "the AICore app is turned off (Settings → Apps → AICore → Enable)"
            else -> "Google doesn't offer Gemini Nano to apps on this phone yet (every model option answered UNAVAILABLE)"
        }
        lines += "Result: ${state.label}${if (reason.isNotEmpty()) " – $reason" else ""}"
        diagnostics = lines.joinToString("\n")
        return state
    }

    /** Downloads the model (Android does it over Wi-Fi; it's shared with other apps). */
    suspend fun download(onProgress: (String) -> Unit): Boolean {
        val m = model ?: return false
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
        } catch (e: GenAiException) {
            reason = explain(e.errorCode)
        } catch (e: Throwable) { ok = false }
        state = if (ok) State.READY else State.ERROR
        return ok
    }

    /** Asks the model; null if it isn't ready, is busy, or we're in the background. */
    suspend fun ask(prompt: String, maxTokens: Int = 120): String? {
        if (state != State.READY) return null
        val m = model ?: return null
        return try {
            val req = generateContentRequest(TextPart(prompt)) {
                temperature = 0.6f
                topK = 16
                maxOutputTokens = maxTokens
            }
            m.generateContent(req).candidates.firstOrNull()?.text?.trim()
        } catch (e: GenAiException) {
            if (e.errorCode != GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED && e.errorCode != GenAiException.ErrorCode.BUSY)
                reason = explain(e.errorCode)
            null
        } catch (e: Throwable) { null }
    }
}
