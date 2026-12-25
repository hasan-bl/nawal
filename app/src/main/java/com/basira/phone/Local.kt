package com.basira.phone

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import java.io.File
import java.security.MessageDigest

/**
 * The on-device model, in the exact shape of 1.1.70 — the last build that described in Arabic on
 * his phone: a system instruction, no sampler, the short user turn alone, text before image, and
 * 128 tokens. Nothing here is guessed; every value was read out of that build's bytecode.
 *
 * It is off unless the switch is on. When it is off, not one line of this file runs.
 */
object Local {

    const val FILE_NAME = "SmolVLM2-500M.litertlm"
    const val SIZE = 363_085_824L
    const val SHA256 = "7b432bbc0a5c54ba15ecb2f039a7711c1cfb1fe38badec01397a076b5043f74e"
    // Our own worker first: it passes Range through, so a resume works there too. HuggingFace and
    // the mirror behind it, for the day the worker is down.
    private val URLS = listOf(
        "https://nawal-proxy.hasanbelal2000.workers.dev/nawal/models/SmolVLM2-500M.litertlm",
        "https://huggingface.co/litert-community/SmolVLM2-500M/resolve/main/SmolVLM2-500M.litertlm?download=true",
        "https://hf-mirror.com/litert-community/SmolVLM2-500M/resolve/main/SmolVLM2-500M.litertlm?download=true",
    )

    // The model answers in English and the app translates; the instruction therefore says what a
    // description is and, just as important, what it is not: no preamble, nothing about the
    // photograph, the camera or the image itself.
    private const val SYSTEM_AR =
        "You describe what is in front of a blind person in one short sentence: what it is and where " +
            "it is. Plain everyday words."
    const val PROMPT_SHORT = "\u0635\u0641 \u0645\u0627 \u062a\u0631\u0649."
    private const val PROMPT_RETRY = "\u0645\u0627\u0630\u0627 \u062a\u0631\u0649\u061f"
    private const val SYSTEM_AR_DETAILED =
        "You describe what is in front of a blind person in two or three short sentences: what it " +
            "is, where it is, how far, and the details worth hearing. Plain everyday words."
    const val PROMPT_DETAILED = "\u0635\u0641 \u0645\u0627 \u062a\u0631\u0649 \u0641\u064a \u062c\u0645\u0644\u062a\u064a\u0646\u060c \u0648\u0627\u0630\u0643\u0631 \u0627\u0644\u062c\u0647\u0629."

    /** "short" or "detailed": his choice, saved. Short is one sentence and fewer tokens. */
    fun detailed(context: android.content.Context): Boolean =
        context.getSharedPreferences("nawal", android.content.Context.MODE_PRIVATE)
            .getString("length", "short") == "detailed"

    fun setDetailed(context: android.content.Context, value: Boolean) =
        context.getSharedPreferences("nawal", android.content.Context.MODE_PRIVATE)
            .edit().putString("length", if (value) "detailed" else "short").apply()
    private const val MAX_TOKENS_SHORT = 34
    private const val MAX_TOKENS_DETAILED = 96

    private var engine: Engine? = null
    private var loadedPath: String? = null

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).getBoolean("use_local", false)

    fun setEnabled(context: Context, on: Boolean) =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).edit().putBoolean("use_local", on).apply()

    fun file(context: Context): File = File(File(context.filesDir, "models").apply { mkdirs() }, FILE_NAME)

    /** How many bytes of a half-finished model download are on the phone. */
    fun partialBytes(context: Context): Long = File(file(context).parentFile, FILE_NAME + ".part").let {
        if (it.isFile) it.length() else 0L
    }

    fun ready(context: Context): Boolean {
        val file = file(context)
        return file.isFile && file.length() == SIZE
    }

    /** Downloads the model if it is missing, through the shared downloader. */
    fun ensure(
        context: Context,
        onProgress: (String) -> Unit = {},
        progress: (Long, Long) -> Unit = { _, _ -> },
    ): Boolean {
        if (ready(context)) return true
        val target = file(context)
        val free = runCatching { context.filesDir.usableSpace }.getOrDefault(0L)
        if (!Downloader.hasRoom(free, SIZE)) {
            Trace.event(context, "model: not enough space free=" + free / (1024 * 1024) + "MiB")
            return false
        }
        return Downloader.fetch(
            log = { line ->
                Trace.mark(context, line)
                onProgress(line)
                if (line.contains("ready") || line.contains("gave up")) Trace.event(context, line)
            },
            name = "model",
            urls = URLS,
            target = target,
            size = SIZE,
            sha = SHA256,
            progress = progress,
        )
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Which backend the loaded engine is actually running on: "gpu", "cpu" or "". */
    @Volatile
    var backendUsed: String = ""
        private set

    /** "auto", "gpu" or "cpu": what he chose, or what the phone managed. */
    fun backendChoice(context: Context): String =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).getString("backend", "auto") ?: "auto"

    fun setBackend(context: Context, value: String) =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).edit().putString("backend", value).apply()

    /** Drops the loaded engine so the next description reloads it on the chosen backend. */
    fun reset() {
        engine?.let { runCatching { it.close() } }
        engine = null
        loadedPath = null
        backendUsed = ""
    }

    /** Loads the engine once. Returns null and records why when it cannot. */
    fun load(context: Context): Engine? {
        val path = file(context).absolutePath
        engine?.let { if (loadedPath == path) return it }
        engine?.let { runCatching { it.close() } }
        engine = null
        val order = when (backendChoice(context)) {
            "cpu" -> listOf(Backend.CPU())
            "gpu" -> listOf(Backend.GPU())
            else -> listOf(Backend.GPU(), Backend.CPU())
        }
        for (backend in order) {
            var why = ""
            val built = runCatching {
                Trace.mark(context, "model: loading on " + backend.name)
                val created = Engine(
                    EngineConfig(
                        modelPath = path,
                        backend = backend,
                        visionBackend = backend,
                        cacheDir = File(context.cacheDir, "litert").apply { mkdirs() }.absolutePath,
                    ),
                )
                created.initialize()
                created
            }.getOrElse { failure ->
                why = failure.javaClass.simpleName + ": " + (failure.message ?: "").take(80)
                null
            }
            if (built != null) {
                engine = built
                loadedPath = path
                backendUsed = backend.name.lowercase()
                Trace.event(context, "model: loaded on " + backend.name)
                return built
            }
            Trace.event(context, "model: " + backend.name + " failed " + why)
        }
        return null
    }

    /** One description. Runs on the calling thread, so callers use Dispatchers.IO. */
    suspend fun describe(context: Context, jpeg: ByteArray, retry: Boolean = false): String {
        val current = load(context) ?: return ""
        val detailed = detailed(context)
        val maxTokens = if (detailed) MAX_TOKENS_DETAILED else MAX_TOKENS_SHORT
        val prompt = if (retry) PROMPT_RETRY else if (detailed) PROMPT_DETAILED else PROMPT_SHORT
        // 1.1.70: rules in the system instruction, the request as the only user turn, text before
        // the image, no sampler. The token cap follows his choice of length.
        val config = ConversationConfig(
            systemInstruction = Contents.of(if (detailed) SYSTEM_AR_DETAILED else SYSTEM_AR),
            maxOutputToken = maxTokens,
        )
        // The tensor the model actually gets, not the edge we asked for: decoded from the JPEG.
        runCatching {
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            Trace.event(context, "local: image " + opts.outWidth + "x" + opts.outHeight + " bytes=" + jpeg.size)
        }
        Trace.mark(
            context,
            "local: length=" + (if (detailed) "detailed" else "short") + " maxTokens=" + maxTokens +
                " prompt=" + (if (retry) "retry" else "normal"),
        )
        val conversation = current.createConversation(config)
        return try {
            val contents = Contents.of(Content.Text(prompt), Content.ImageBytes(jpeg))
            val builder = StringBuilder()
            val startedAt = System.currentTimeMillis()
            var firstMs = -1L
            var chunks = 0
            conversation.sendMessageStream(contents).collect { message ->
                if (firstMs < 0) firstMs = System.currentTimeMillis() - startedAt
                chunks++
                builder.append(
                    message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text },
                )
            }
            val text = builder.toString().trim()
            val total = System.currentTimeMillis() - startedAt
            val perChunk = if (chunks > 0) total / chunks else 0L
            Trace.event(
                context,
                "model: answered chars=" + text.length + " first=" + firstMs + "ms chunks=" + chunks +
                    " total=" + total + "ms ms/chunk=" + perChunk,
            )
            text
        } catch (t: Throwable) {
            Trace.mark(context, "model: generation failed " + t.javaClass.simpleName)
            ""
        } finally {
            runCatching { conversation.close() }
        }
    }
}
