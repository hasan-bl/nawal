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
    private val URLS = listOf(
        "https://huggingface.co/litert-community/SmolVLM2-500M/resolve/main/SmolVLM2-500M.litertlm?download=true",
        "https://hf-mirror.com/litert-community/SmolVLM2-500M/resolve/main/SmolVLM2-500M.litertlm?download=true",
    )

    private const val SYSTEM_AR =
        "تصف المشاهد لشخص كفيف بجملة واحدة قصيرة، واذكر الجهة. بلا مقدمة. " +
            "بكلمات عربية شائعة فقط: بلا أسماء ماركات غير مؤكدة، وبلا رموز أو أرقام طرازات."
    private const val PROMPT_SHORT = "صف ما تراه بجملة واحدة قصيرة، واذكر الجهة."
    private const val MAX_TOKENS = 128

    private var engine: Engine? = null
    private var loadedPath: String? = null

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).getBoolean("use_local", false)

    fun setEnabled(context: Context, on: Boolean) =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).edit().putBoolean("use_local", on).apply()

    fun file(context: Context): File = File(File(context.filesDir, "models").apply { mkdirs() }, FILE_NAME)

    fun ready(context: Context): Boolean {
        val file = file(context)
        return file.isFile && file.length() == SIZE
    }

    /** Downloads the model if it is missing, verifying the hash it was always pinned to. */
    fun ensure(context: Context): Boolean {
        val target = file(context)
        if (target.isFile && target.length() == SIZE) return true
        for (url in URLS) {
            val temp = File(target.parentFile, FILE_NAME + ".part")
            runCatching {
                Trace.mark(context, "model: downloading from " + url.substringAfter("//").take(28))
                java.net.URL(url).openStream().use { input ->
                    temp.outputStream().use { output -> input.copyTo(output, 1 shl 16) }
                }
                if (temp.length() != SIZE) {
                    Trace.mark(context, "model: wrong size " + temp.length())
                    temp.delete()
                    return@runCatching false
                }
                if (sha256(temp) != SHA256) {
                    Trace.mark(context, "model: wrong hash")
                    temp.delete()
                    return@runCatching false
                }
                temp.renameTo(target)
                Trace.mark(context, "model: ready " + target.length())
                true
            }.getOrElse { failure ->
                Trace.mark(context, "model: download failed " + failure.javaClass.simpleName)
                temp.delete()
                false
            }.let { if (it) return true }
        }
        return false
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

    /** Loads the engine once. Returns null and records why when it cannot. */
    fun load(context: Context): Engine? {
        val path = file(context).absolutePath
        engine?.let { if (loadedPath == path) return it }
        engine?.let { runCatching { it.close() } }
        engine = null
        for (backend in listOf(Backend.GPU(), Backend.CPU())) {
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
            }.getOrNull()
            if (built != null) {
                engine = built
                loadedPath = path
                Trace.mark(context, "model: loaded on " + backend.name)
                return built
            }
            Trace.mark(context, "model: " + backend.name + " failed")
        }
        return null
    }

    /** One description. Runs on the calling thread, so callers use Dispatchers.IO. */
    suspend fun describe(context: Context, jpeg: ByteArray): String {
        val current = load(context) ?: return ""
        // 1.1.70: rules in the system instruction, the short request as the only user turn, text
        // before the image, no sampler, 128 tokens.
        val config = ConversationConfig(
            systemInstruction = Contents.of(SYSTEM_AR),
            maxOutputToken = MAX_TOKENS,
        )
        val conversation = current.createConversation(config)
        return try {
            val contents = Contents.of(Content.Text(PROMPT_SHORT), Content.ImageBytes(jpeg))
            val builder = StringBuilder()
            conversation.sendMessageStream(contents).collect { message ->
                builder.append(
                    message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text },
                )
            }
            val text = builder.toString().trim()
            Trace.mark(context, "model: answered chars=" + text.length)
            text
        } catch (t: Throwable) {
            Trace.mark(context, "model: generation failed " + t.javaClass.simpleName)
            ""
        } finally {
            runCatching { conversation.close() }
        }
    }
}
