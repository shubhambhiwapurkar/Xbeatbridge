package app.beatbridge

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mediapipe.tasks.genai.llminference.PromptTemplates

/**
 * Runs the backup language model in its own process (":ai", see the manifest).
 *
 * The AI engine is native code: if it crashes on some phone (a driver, memory, an
 * unexpected model file), Android can't turn that into an exception: it kills the whole
 * process. Keeping the model here means a crash only takes this little process down; the
 * app and the light show keep running and [LocalAi] tells the user what happened.
 *
 * Protocol (Messenger): the app sends [ASK] with "path", "prompt" and arg1 = request id;
 * this service answers [STATUS] ("status" = loading/ready) and [ANSWER] with "text" or "error".
 */
class LlmService : Service() {
    companion object {
        const val ASK = 1
        const val STATUS = 2
        const val ANSWER = 3
    }

    private lateinit var thread: HandlerThread
    private lateinit var messenger: Messenger
    private var engine: LlmInference? = null
    private var enginePath = ""

    // Qwen 2.5's chat format, set explicitly so it doesn't depend on what the model file carries.
    private val qwenTemplates: PromptTemplates by lazy {
        PromptTemplates.builder()
            .setUserPrefix("<|im_start|>user\n").setUserSuffix("<|im_end|>\n")
            .setModelPrefix("<|im_start|>assistant\n").setModelSuffix("<|im_end|>\n")
            .setSystemPrefix("<|im_start|>system\n").setSystemSuffix("<|im_end|>\n")
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("bb-llm").apply { start() }
        messenger = Messenger(Worker(thread.looper))
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        runCatching { engine?.close() }
        engine = null
        thread.quitSafely()
        super.onDestroy()
    }

    private inner class Worker(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            if (msg.what != ASK) return
            val reply = msg.replyTo ?: return
            val path = msg.data.getString("path").orEmpty()
            val prompt = msg.data.getString("prompt").orEmpty()
            val out = Bundle()
            try {
                val e = load(path, reply)
                val opts = LlmInferenceSession.LlmInferenceSessionOptions.builder()
                    .setTemperature(0.6f)
                    .setTopK(20)
                    .setPromptTemplates(qwenTemplates)
                    .build()
                val text = LlmInferenceSession.createFromOptions(e, opts).use { s ->
                    s.addQueryChunk(prompt)
                    s.generateResponse()
                }
                out.putString("text", text)
            } catch (t: Throwable) {
                out.putString("error", t.message?.take(160) ?: t.javaClass.simpleName)
            }
            runCatching { reply.send(Message.obtain(null, ANSWER, msg.arg1, 0).apply { data = out }) }
        }
    }

    /** Loads (or reuses) the model. CPU only: these model files are built for the CPU, and the GPU path is what crashes on some phones. */
    private fun load(path: String, reply: Messenger): LlmInference {
        engine?.let { if (enginePath == path) return it }
        runCatching { engine?.close() }
        engine = null
        status(reply, "loading")
        val opts = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(path)
            .setMaxTokens(1024)
            .setMaxTopK(40)
            .setPreferredBackend(LlmInference.Backend.CPU)
            .build()
        val e = LlmInference.createFromOptions(this, opts)
        engine = e
        enginePath = path
        status(reply, "ready")
        return e
    }

    private fun status(reply: Messenger, s: String) {
        runCatching { reply.send(Message.obtain(null, STATUS).apply { data = Bundle().apply { putString("status", s) } }) }
    }
}
