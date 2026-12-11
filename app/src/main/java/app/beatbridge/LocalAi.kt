package app.beatbridge

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Backup on-device AI for phones where Google doesn't offer Gemini Nano to apps (e.g. some
 * Galaxy S24s). Downloads a small open model once (Qwen 2.5, Apache 2.0, from Hugging Face) and
 * runs it on the phone with Google's MediaPipe LLM Inference. After the download it works offline,
 * nothing leaves the phone, and, unlike Gemini Nano, it also works while the app is in the background.
 *
 * The model runs in a separate process ([LlmService]) so a crash in the native engine can't
 * take the app down.
 *
 * Only 64-bit ARM phones (every phone from the last ~8 years) get the native library; anywhere
 * else loading fails cleanly and the DJ keeps using its rules.
 */
object LocalAi {
    enum class Model(val label: String, val short: String, val file: String, val url: String, val mb: Int) {
        SMALL("Qwen 2.5 0.5B (550 MB, quicker)", "Qwen 2.5 0.5B", "qwen2.5-0.5b-q8.task",
            "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task", 547),
        LARGE("Qwen 2.5 1.5B (1.6 GB, smarter)", "Qwen 2.5 1.5B", "qwen2.5-1.5b-q8.task",
            "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task", 1598),
    }

    enum class State { NOT_DOWNLOADED, DOWNLOADING, DOWNLOADED, LOADING, READY, ERROR }

    @Volatile var state = State.NOT_DOWNLOADED; private set
    @Volatile var model = Model.LARGE; private set
    /** 0..1 while downloading. */
    @Volatile var progress = 0f; private set
    /** Last error or note, in plain English. */
    @Volatile var message = ""; private set
    /** Called on the main thread on every state change and about every 1 % of download progress. */
    @Volatile var listener: (() -> Unit)? = null

    /** Whether the DJ can use it (it loads itself on the first question). */
    val usable get() = state == State.DOWNLOADED || state == State.LOADING || state == State.READY

    val statusLabel: String get() = when (state) {
        State.NOT_DOWNLOADED -> "Not downloaded"
        State.DOWNLOADING -> "Downloading ${(progress * 100).toInt()} %"
        State.DOWNLOADED -> "Downloaded, loads on first use"
        State.LOADING -> "Loading the model…"
        State.READY -> "Ready"
        State.ERROR -> "Problem: $message"
    }

    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private var initialised = false
    @Volatile private var cancel = false
    @Volatile private var downloadThread: Thread? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("local_ai", Context.MODE_PRIVATE)
    private fun dir(ctx: Context) = File(ctx.filesDir, "models").apply { mkdirs() }
    private fun fileFor(ctx: Context, m: Model) = File(dir(ctx), m.file)
    private fun partFor(ctx: Context, m: Model) = File(dir(ctx), m.file + ".part")

    private fun changed() { main.post { listener?.invoke() } }

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        if (initialised) return
        initialised = true
        model = runCatching { Model.valueOf(prefs(ctx).getString("model", Model.LARGE.name)!!) }.getOrDefault(Model.LARGE)
        refreshState(ctx)
    }

    private fun refreshState(ctx: Context) {
        if (state == State.DOWNLOADING || state == State.LOADING || state == State.READY) return
        state = if (fileFor(ctx, model).exists()) State.DOWNLOADED else State.NOT_DOWNLOADED
        if (state == State.NOT_DOWNLOADED) {
            val part = partFor(ctx, model)
            progress = if (part.exists()) part.length().toFloat() / (model.mb * 1_000_000f) else 0f
        }
    }

    /** Megabytes of a half-finished download (it resumes from there), or 0. */
    fun partialMb(ctx: Context): Int = (partFor(ctx, model).takeIf { it.exists() }?.length() ?: 0L).div(1_000_000).toInt()

    /** Switches between the small and large model (the other one's file is kept unless deleted). */
    fun select(ctx: Context, m: Model) {
        if (m == model || state == State.DOWNLOADING) return
        unbind()
        model = m
        prefs(ctx).edit().putString("model", m.name).apply()
        state = State.NOT_DOWNLOADED
        message = ""
        refreshState(ctx)
        changed()
    }

    fun delete(ctx: Context) {
        if (state == State.DOWNLOADING) cancel()
        val m = model
        unbind()
        Thread {
            fileFor(ctx, m).delete(); partFor(ctx, m).delete()
            dir(ctx).listFiles()?.filter { it.name.startsWith(m.file) && it.name != m.file }?.forEach { it.delete() }   // engine caches
            state = State.NOT_DOWNLOADED; progress = 0f; message = ""
            changed()
        }.start()
    }

    fun cancel() { cancel = true; downloadThread?.interrupt() }

    /** Downloads the selected model in the background, resuming a partial download. */
    fun download(ctx: Context) {
        if (state == State.DOWNLOADING) return
        val m = model
        val target = fileFor(ctx, m)
        if (target.exists()) { state = State.DOWNLOADED; changed(); return }
        cancel = false
        state = State.DOWNLOADING
        message = ""
        changed()
        downloadThread = Thread({
            val result = runCatching { fetch(ctx, m) }
            downloadThread = null
            result.onSuccess {
                state = State.DOWNLOADED; progress = 1f; message = ""
            }.onFailure { e ->
                if (cancel) { state = State.NOT_DOWNLOADED; message = "Download paused. Tap Download to continue." }
                else { state = State.ERROR; message = e.message ?: e.javaClass.simpleName }
            }
            changed()
        }, "bb-model-download").apply { isDaemon = true; start() }
    }

    private fun fetch(ctx: Context, m: Model) {
        val part = partFor(ctx, m)
        val expected = m.mb * 1_000_000L
        var have = if (part.exists()) part.length() else 0L
        val free = dir(ctx).usableSpace
        if (free < expected - have + 200_000_000L)
            throw IllegalStateException("Not enough free storage: needs about ${(expected - have) / 1_000_000 + 200} MB, ${free / 1_000_000} MB free")

        // Hugging Face answers with a redirect to its CDN on another host; HttpURLConnection
        // won't follow cross-host redirects by itself, so follow them by hand.
        var url = URL(m.url)
        var conn: HttpURLConnection
        var hops = 0
        while (true) {
            conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "BeatBridge")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location") ?: throw IllegalStateException("Download server sent a redirect without a location")
                conn.disconnect()
                url = URL(url, loc)
                if (++hops > 8) throw IllegalStateException("Too many redirects")
                continue
            }
            if (code == 416 && have > 0) {   // asked past the end: the part file is already complete
                conn.disconnect()
                part.renameTo(fileFor(ctx, m)); return
            }
            if (code != 200 && code != 206) { conn.disconnect(); throw IllegalStateException("Download failed: server answered $code") }
            if (code == 200) have = 0L       // server ignored the Range: start over
            break
        }

        val total = (if (conn.responseCode == 206) have else 0L) + conn.contentLengthLong.coerceAtLeast(0L)
        val totalOrGuess = if (total > 0) total else expected
        conn.inputStream.use { input ->
            RandomAccessFile(part, "rw").use { out ->
                out.setLength(have)
                out.seek(have)
                val buf = ByteArray(256 * 1024)
                var lastStep = -1
                while (true) {
                    if (cancel) throw InterruptedException("cancelled")
                    val r = input.read(buf)
                    if (r < 0) break
                    out.write(buf, 0, r)
                    have += r
                    progress = (have.toFloat() / totalOrGuess).coerceIn(0f, 1f)
                    val step = (progress * 100).toInt()
                    if (step != lastStep) { lastStep = step; changed() }
                }
            }
        }
        conn.disconnect()
        if (total > 0 && have < total) throw IllegalStateException("Download was cut off. Tap Download to continue.")
        if (have < 50_000_000L) { part.delete(); throw IllegalStateException("Downloaded file is too small; try again") }
        if (!part.renameTo(fileFor(ctx, m))) throw IllegalStateException("Couldn't save the model file")
    }

    // ---- talking to the AI process -------------------------------------------------------------
    //
    // The model runs in LlmService, in a separate process: a crash inside the native AI engine
    // then can't take BeatBridge (and the light show) down with it. If that process dies while
    // loading or answering, we tell the user and stop trying until they tap "Try again".

    private var service: Messenger? = null
    private var binding: CompletableDeferred<Messenger?>? = null
    private var busy = false
    private var nextId = 1
    private val pending = HashMap<Int, CompletableDeferred<String?>>()
    private var lastUse = 0L

    private val replies = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                LlmService.STATUS -> when (msg.data.getString("status")) {
                    "loading" -> { state = State.LOADING; message = ""; changed() }
                    "ready" -> { state = State.READY; message = "Running on the CPU"; appCtx?.let { prefs(it).edit().putInt("crashes", 0).apply() }; changed() }
                }
                LlmService.ANSWER -> {
                    val d = pending.remove(msg.arg1) ?: return
                    val err = msg.data.getString("error")
                    if (err != null) {
                        message = "last answer failed: $err"
                        if (state == State.LOADING) { state = State.ERROR; message = "couldn't load the model ($err). Try Delete and download again." }
                        changed()
                    }
                    d.complete(msg.data.getString("text"))
                }
            }
        }
    })

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, b: IBinder?) {
            service = b?.let { Messenger(it) }
            binding?.complete(service)
        }
        /** Only called when the AI process died: it crashed or Android killed it for memory. */
        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            val wasWorking = busy || pending.isNotEmpty() || state == State.LOADING
            pending.values.forEach { it.complete(null) }
            pending.clear()
            if (wasWorking) {
                val ctx = appCtx
                val n = (ctx?.let { prefs(it).getInt("crashes", 0) } ?: 0) + 1
                ctx?.let { prefs(it).edit().putInt("crashes", n).apply() }
                state = State.ERROR
                message = "the AI engine stopped while ${if (busy) "thinking" else "loading"} on this phone. " +
                    "BeatBridge kept running. Tap Try again" + (if (model == Model.LARGE) ", or pick the smaller model" else "") + "."
            } else if (state == State.READY) state = State.DOWNLOADED
            changed()
        }
    }

    private val idle = Runnable {
        // Free the model's memory when the DJ hasn't asked anything for a while.
        if (System.currentTimeMillis() - lastUse >= 170_000 && pending.isEmpty()) unbind()
    }

    private fun unbind() {
        val ctx = appCtx ?: return
        if (service != null || binding != null) runCatching { ctx.unbindService(conn) }
        service = null
        binding = null
        if (state == State.READY || state == State.LOADING) { state = State.DOWNLOADED; message = ""; changed() }
    }

    private suspend fun connect(ctx: Context): Messenger? {
        service?.let { return it }
        val b = binding ?: CompletableDeferred<Messenger?>().also { d ->
            binding = d
            val ok = runCatching { ctx.bindService(Intent(ctx, LlmService::class.java), conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
            if (!ok) { binding = null; d.complete(null) }
        }
        return withTimeoutOrNull(15_000) { b.await() }
    }

    /** After a crash: allow another attempt. */
    fun retry(ctx: Context) {
        message = ""
        state = State.NOT_DOWNLOADED
        refreshState(ctx)
        changed()
    }

    /** Asks the model. Null when it isn't downloaded, fails to load, crashes or takes too long. */
    suspend fun ask(prompt: String, maxTokens: Int = 160): String? = withContext(Dispatchers.Main) {
        if (!usable) return@withContext null
        val ctx = appCtx ?: return@withContext null
        val file = fileFor(ctx, model)
        if (!file.exists()) return@withContext null
        if (busy) return@withContext null                 // one question at a time
        busy = true
        lastUse = System.currentTimeMillis()
        main.removeCallbacks(idle)
        try {
            val svc = connect(ctx) ?: run { message = "couldn't start the AI process"; changed(); return@withContext null }
            val id = nextId++
            val answer = CompletableDeferred<String?>()
            pending[id] = answer
            val msg = Message.obtain(null, LlmService.ASK, id, 0).apply {
                data = Bundle().apply { putString("path", file.absolutePath); putString("prompt", prompt) }
                replyTo = replies
            }
            runCatching { svc.send(msg) }.onFailure { pending.remove(id); return@withContext null }
            // The first question also loads the model (a few seconds to ~30 s on older phones).
            val text = withTimeoutOrNull(120_000) { answer.await() }
            if (text == null && pending.remove(id) != null) { message = "the AI took too long to answer"; changed() }
            text?.replace("<|im_end|>", "")?.replace("<|endoftext|>", "")?.trim()
                ?.let { if (it.length > maxTokens * 6) it.take(maxTokens * 6) else it }
        } finally {
            busy = false
            lastUse = System.currentTimeMillis()
            main.postDelayed(idle, 180_000)
        }
    }
}
