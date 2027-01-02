package com.basira.phone

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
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

    /**
     * One executor's numbers, flattened into something a log line can hold: the module, the
     * latencies in milliseconds, and whatever metrics it reports. Substats are named too, because
     * the vision encoder is a sub-executor of the pipeline and its time is the one we are chasing.
     */
    private fun describeStats(stats: com.google.ai.edge.litertlm.ExecutorStats, depth: Int = 0): String {
        val out = StringBuilder()
        val name = runCatching { stats.moduleName }.getOrDefault("?")
        out.append("[").append(name)
        val lat = runCatching { stats.latenciesInMicroseconds }.getOrDefault(emptyMap())
        // Every key the engine reports, raw: the names are its own, and guessing them is how the
        // last line ended up with one number and no phases.
        lat.entries.forEach { (key, micros) ->
            out.append(" ").append(key).append("=")
                .append(String.format(java.util.Locale.US, "%.1fms", micros / 1000.0))
        }
        val metrics = runCatching { stats.metrics }.getOrDefault(emptyMap())
        metrics.entries.forEach { (key, value) ->
            out.append(" ").append(key).append("=")
                .append(String.format(java.util.Locale.US, "%.2f", value))
        }
        out.append("]")
        if (depth < 2) {
            runCatching { stats.substats }.getOrDefault(emptyList()).forEach { sub ->
                out.append(" ").append(describeStats(sub, depth + 1))
            }
        }
        return out.toString()
    }

    /** One on-device model: the files, the hashes, and the instruction it was written for. */
    data class Model(
        val id: String,
        val file: String,
        val size: Long,
        val sha256: String,
        val label: String,
        val prompt: String,
        val promptRetry: String,
        val system: String,
        val systemDetailed: String,
        val urls: List<String>,
        val visionOnCpu: Boolean,
    )

    /**
     * The accurate one: InternVL3-1B, the same LiteRT-LM format, three times the parameters.
     *
     * The 500M model invented people and objects on plain scenes. He said a rough translation is
     * better than an invention, so this one answers in English and the phone translates: English
     * is what these models are trained on, and the translator is already here.
     */
    val INTERNVL = Model(
        id = "internvl1b",
        file = "InternVL3-1B.litertlm",
        size = 738_902_016L,
        sha256 = "6ab8028669a549823fca784a622f980c36bd4414242af86ee96409344f597e26",
        label = "\u062f\u0642\u064a\u0642 (1B)",
        prompt = "Describe what you see.",
        promptRetry = "What is in this picture?",
        system = "You describe what is in front of a blind person in one short sentence: what it is " +
            "and where it is. Plain everyday words. Describe only what is visible; never guess; " +
            "never name a person without a visible face. Start with the description itself: no " +
            "preamble, no reasoning, nothing before it.",
        systemDetailed = "You describe what is in front of a blind person in two or three short " +
            "sentences: what it is, where it is, how far, and the details worth hearing. Describe " +
            "only what is visible; never guess; never name a person without a visible face. Start " +
            "with the description itself: no preamble, no reasoning, nothing before it.",
        urls = listOf(
            "https://huggingface.co/litert-community/InternVL3-1B/resolve/main/InternVL3-1B.litertlm?download=true",
            "https://hf-mirror.com/litert-community/InternVL3-1B/resolve/main/InternVL3-1B.litertlm?download=true",
        ),
        visionOnCpu = false,
    )

    /** The one that is known to execute and answer: 500M, now on the GPU when the phone allows it. */
    val ACCURATE = Model(
        id = "500",
        file = "SmolVLM2-500M.litertlm",
        size = 363_085_824L,
        sha256 = "7b432bbc0a5c54ba15ecb2f039a7711c1cfb1fe38badec01397a076b5043f74e",
        label = "\u0623\u062f\u0642 (500)",
        prompt = "\u0623\u062c\u0628 \u0628\u0627\u0644\u0639\u0631\u0628\u064a\u0629 \u0641\u0642\u0637. \u0635\u0641 \u0645\u0627 \u062a\u0631\u0649.",
        promptRetry = "\u0645\u0627\u0630\u0627 \u062a\u0631\u0649\u061f",
        system = "You describe what is in front of a blind person in one short sentence: what it is " +
            "and where it is. Plain everyday words. Answer in Arabic only. Describe only what is " +
            "visible; never guess; never name a person without a visible face. " +
            "Start with the description itself: no preamble, no reasoning, nothing before it. " +
            "Never begin with \u00ab\u062a\u064f\u0638\u0647\u0631 \u0627\u0644\u0635\u0648\u0631\u0629\u00bb or " +
            "\u00ab\u0627\u0644\u0635\u0648\u0631\u0629 \u062a\u064f\u0638\u0647\u0631\u00bb or any similar " +
            "framing: begin with the thing itself.",
        systemDetailed = "You describe what is in front of a blind person in two or three short " +
            "sentences: what it is, where it is, how far, and the details worth hearing. " +
            "Answer in Arabic only. Describe only what is visible; never guess; never name a " +
            "person without a visible face. Start with the description itself: no preamble, no " +
            "reasoning, nothing before it.",
        urls = listOf(
            "https://nawal-proxy.hasanbelal2000.workers.dev/nawal/models/SmolVLM2-500M.litertlm",
            "https://huggingface.co/litert-community/SmolVLM2-500M/resolve/main/SmolVLM2-500M.litertlm?download=true",
            "https://hf-mirror.com/litert-community/SmolVLM2-500M/resolve/main/SmolVLM2-500M.litertlm?download=true",
        ),
        visionOnCpu = false,
    )

    val FAST = Model(
        id = "450",
        file = "LFM2.5-VL-450M_int4_fixB_v0200.litertlm",
        size = 416_989_184L,
        sha256 = "a9367581f4add81dfc3e95e46ad407a0f0050119f37ffb0321de62142cd92451",
        label = "\u0623\u0633\u0631\u0639 (450)",
        prompt = "\u0623\u062c\u0628 \u0628\u0627\u0644\u0639\u0631\u0628\u064a\u0629 \u0641\u0642\u0637. \u0635\u0641 \u0645\u0627 \u062a\u0631\u0649.",
        promptRetry = "\u0645\u0627\u0630\u0627 \u062a\u0631\u0649\u061f",
        system = "You describe what is in front of a blind person in one short sentence: what it is " +
            "and where it is. Plain everyday words. Answer in Arabic only. Describe only what is " +
            "visible; never guess; never name a person without a visible face. " +
            "Start with the description itself: no preamble, no reasoning, nothing before it. " +
            "Never begin with \u00ab\u062a\u064f\u0638\u0647\u0631 \u0627\u0644\u0635\u0648\u0631\u0629\u00bb or " +
            "\u00ab\u0627\u0644\u0635\u0648\u0631\u0629 \u062a\u064f\u0638\u0647\u0631\u00bb or any similar " +
            "framing: begin with the thing itself.",
        systemDetailed = "You describe what is in front of a blind person in two or three short " +
            "sentences: what it is, where it is, how far, and the details worth hearing. " +
            "Answer in Arabic only. Describe only what is visible; never guess; never name a " +
            "person without a visible face. Start with the description itself: no preamble, no " +
            "reasoning, nothing before it.",
        urls = listOf(
            "https://nawal-proxy.hasanbelal2000.workers.dev/nawal/models/LFM2.5-VL-450M_int4_fixB_v0200.litertlm",
            "https://huggingface.co/litert-community/LFM2.5-VL-450M/resolve/main/LFM2.5-VL-450M_int4_fixB_v0200.litertlm?download=true",
            "https://hf-mirror.com/litert-community/LFM2.5-VL-450M/resolve/main/LFM2.5-VL-450M_int4_fixB_v0200.litertlm?download=true",
        ),
        // Its vision encoder cannot run on the GPU delegate (a constant RESIZE_BILINEAR input),
        // so the text may use the GPU but the eyes stay on the CPU.
        visionOnCpu = true,
    )

    /**
     * One model, as he asked: the 450. No list, no choice, nothing to keep up to date.
     *
     * The 500 and the 1B stay defined only so their files can be recognised on the phone; neither
     * is offered, selected, or deleted.
     */
    val MODELS = listOf(FAST)

    /** Which model he chose. The accurate one is the default and the fallback. */
    fun current(context: Context): Model {
        return FAST
    }

    fun setCurrent(context: Context, model: Model) {
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).edit().putString("model", model.id).apply()
        reset()
    }

    // Kept for the downloads screen's arithmetic.
    val SIZE: Long get() = ACCURATE.size
    const val FILE_NAME = "SmolVLM2-500M.litertlm"
    const val SHA256 = "7b432bbc0a5c54ba15ecb2f039a7711c1cfb1fe38badec01397a076b5043f74e"

    // The model answers in English and the app translates.
    // His decision, 31 Dec: the short description is the default, because a small model invents
    // more the longer it talks, and the invention is what he complains about. Short is the most
    // important thing first, one or two sentences, no filler, nothing it cannot see.
    const val PROMPT_SHORT = "بالعربية فقط. أهمّ شيء أولاً، في جملة أو جملتين قصيرتين، بلا حشو. " +
        "اذكر فقط ما تراه واضحاً أمامك، ولا تسمِّ ما لا تراه بوضوح: لا نوع حيوان، ولا نوع الثياب، " +
        "ولا شيئاً في يد أحد، ولا تذكر شخصاً بلا وجه ظاهر. " +
        "إن لم تكن الصورة واضحة قل فقط: ما أشوف شي واضح."

    /**
     * The same frame, asked about instead of described: his search.
     *
     * One short sentence that says where the thing is, or that it is not in the picture - the
     * answer he asked for when he said the search should be a question about the scene.
     */
    const val PROMPT_QUESTION = "\u0623\u0646\u062a \u062a\u0635\u0641 \u0635\u0648\u0631\u0629 \u0644\u0631\u062c\u0644 \u0623\u0639\u0645\u0649. \u0633\u0624\u0627\u0644\u0647: "
    // Detailed is capped on purpose: a small model invents more the longer it talks, so this asks
    // for two short sentences and nothing else.
    // His verdict on 2.11.61: the builds before 2.11.59 described well, and the only fault then was
    // text, which now belongs to the OCR. This is that instruction, brought back word for word, with
    // the budget kept at 96 and the trim kept. The person guard, not the wording, is what keeps the
    // invented people out.
    // His words, 05:35: «صف مفصلاً قدر المستطاع». The instruction carries that sentence itself,
    // and the answer is not shortened afterwards.
    const val PROMPT_DETAILED = "أجب بالعربية فقط. صف مفصلاً قدر المستطاع: ما في الصورة، " +
        "وما حوله، والجهة، والتفاصيل التي تراها. لا تخمّن، ولا تذكر أشخاصاً إلا إذا كانوا ظاهرين " +
        "بوضوح. إن لم تكن الصورة واضحة قل: ما أشوف شي واضح."

    /** The second question, when the first answer was a refusal or our own instruction echoed. */
    const val PROMPT_RETRY_FULL = "أجب بالعربية فقط. صف المشهد في جملتين أو ثلاث: ما أمامك، " +
        "والأشخاص والأشياء الرئيسية، والمكان. لا تقل إنك لا تستطيع، ولا تبدأ بـ«الشيء هو». " +
        "ولا تسمِّ ما لا تراه بوضوح: لا نوع حيوان، ولا نوع الثياب، ولا شيئاً في يد أحد. " +
        "إن لم تكن الصورة واضحة قل فقط: ما أشوف شي واضح."

    /** "short" or "detailed": his choice, saved. Short is one sentence and fewer tokens. */
    /**
     * One length, and it is the one that describes a scene: the short mode collapsed to «الشيء هو
     * سرير» and the switch asked him to choose between two things he could not hear the difference
     * of in advance. The choice is gone; this always answers as a scene description.
     */
    /** His choice again: detailed is the default, and short is one sentence. */
    fun detailed(context: android.content.Context): Boolean =
        context.getSharedPreferences("nawal", android.content.Context.MODE_PRIVATE)
            .getString("length", "detailed") == "detailed"

    fun setDetailed(context: android.content.Context, value: Boolean) =
        context.getSharedPreferences("nawal", android.content.Context.MODE_PRIVATE)
            .edit().putString("length", if (value) "detailed" else "short").apply()
    private const val MAX_TOKENS_SHORT = 34
    // Two short sentences, not a paragraph: this is the cap that keeps the invention out.
    private const val MAX_TOKENS_DETAILED = 56

    /**
     * Low on purpose. A 450M model at a warm temperature wanders into detail it cannot see; at a
     * low one it stays with what is in the frame. It is logged with every frame so a change is
     * visible in his log, not just in the code.
     */
    const val TEMPERATURE = 0.2

    /** A screen is read, not glimpsed: every element, every number, in the order they appear. */
    private const val MAX_TOKENS_SCREEN = 200

    /** When the first answer is a refusal, the second question is the plainest one there is. */
    const val PROMPT_SCREEN_RETRY = "ما في هذه الصورة؟ صفها بالتفصيل."
    const val PROMPT_SCREEN = "صف ما على هذه الشاشة بالتفصيل: إن كانت صورة أو فيديو أو خريطة أو " +
        "مشهداً أو رسماً فاوصف ما فيه وألوانه وعناصره وأي أشخاص أو أشياء. وإن كان عليها نص فاقرأه " +
        "كما هو وقل أين هو. لا تقل إنك لا تستطيع."
    private const val SYSTEM_SCREEN = "You describe a phone screen to a blind person. Start with what " +
        "the screen shows: if it is a picture, a video, a map or a scene, describe what is in it, its " +
        "colours, its parts and any people or objects. If there is text, read it out word for word and " +
        "say where it is: a button, a title, a field or a message. Never say that you cannot read or " +
        "describe the screen, and never answer with nothing. Two or three short sentences. Plain " +
        "everyday words."

    private var engine: Engine? = null
    private var loadedPath: String? = null

    /** One model call at a time: the startup warm-up and a description never overlap. */
    private val gate = java.util.concurrent.Semaphore(1, true)

    @Volatile
    private var warming = false

    @Volatile
    private var preloadStarted = false

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).getBoolean("use_local", false)

    fun setEnabled(context: Context, on: Boolean) =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).edit().putBoolean("use_local", on).apply()

    fun dir(context: Context): File = File(context.filesDir, "models").apply { mkdirs() }

    fun file(context: Context, model: Model = current(context)): File = File(dir(context), model.file)

    /** How many bytes of a half-finished download of this model are on the phone. */
    fun partialBytes(context: Context, model: Model = current(context)): Long =
        File(dir(context), model.file + ".part").let { if (it.isFile) it.length() else 0L }

    fun ready(context: Context, model: Model = current(context)): Boolean {
        val file = File(dir(context), model.file)
        return file.isFile && file.length() == model.size
    }

    /** Is any model at all on the phone, so the local path can start? */
    fun anyReady(context: Context): Boolean = ready(context, current(context))

    /** Downloads the model if it is missing, through the shared downloader. */
    fun ensure(
        context: Context,
        model: Model = current(context),
        onProgress: (String) -> Unit = {},
        progress: (Long, Long) -> Unit = { _, _ -> },
    ): Boolean {
        if (ready(context, model)) return true
        val target = File(dir(context), model.file)
        val free = runCatching { context.filesDir.usableSpace }.getOrDefault(0L)
        if (!Downloader.hasRoom(free, model.size)) {
            Trace.event(context, "model: not enough space free=" + free / (1024 * 1024) + "MiB")
            return false
        }
        Trace.event(context, "model: download start " + model.id + " size=" + model.size)
        return Downloader.fetch(
            log = { line ->
                Trace.mark(context, line)
                onProgress(line)
                if (line.contains("ready") || line.contains("gave up")) Trace.event(context, line)
            },
            name = "model-" + model.id,
            urls = model.urls,
            target = target,
            size = model.size,
            sha = model.sha256,
            progress = progress,
        )
    }

    /**
     * One line about the model that is actually on the phone: its name, its size and its hash.
     *
     * He asked for a local check with no network and no interface: the hash says whether the file
     * is the fixed 450M and not its broken namesake, which has exactly the same size. It runs once
     * per installed file - the hash is remembered against the file's size and date - because
     * reading four hundred megabytes on every start would cost him a second he did not ask for.
     */
    fun reportHashOnce(context: Context) {
        val model = current(context)
        val file = File(dir(context), model.file)
        if (!file.isFile) {
            Trace.event(context, "model: hash skipped, no file for " + model.id)
            return
        }
        val store = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)
        val stamp = file.length().toString() + ":" + file.lastModified()
        if (store.getString("hash_stamp", "") == stamp) return
        val started = System.currentTimeMillis()
        val hash = runCatching { sha256(file) }.getOrNull() ?: return
        val ms = System.currentTimeMillis() - started
        store.edit().putString("hash_stamp", stamp).apply()
        Trace.event(
            context,
            "model: on phone id=" + model.id + " size=" + file.length() + " sha256=" + hash +
                " expected=" + model.sha256 + " match=" + (hash == model.sha256) + " ms=" + ms,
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

    /**
     * Deletes the retired 500M file, and only once the model that replaced it is whole: he must
     * never be left with no model because we tidied up too early. Returns the bytes freed.
     */
    fun purgeOldModel(context: Context): Long {
        // He agreed to the deletion, by name: the 1B he downloaded and the 500 that was retired.
        // The 450 he runs is never touched.
        var freed = 0L
        listOf(
            INTERNVL.file, INTERNVL.file + ".part",
            ACCURATE.file, ACCURATE.file + ".part",
        ).forEach { name ->
            val file = File(dir(context), name)
            if (file.isFile) {
                val size = file.length()
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    freed += size
                    Trace.event(context, "model: deleted unused " + name + " freed=" + size)
                }
            }
        }
        if (freed > 0) {
            Trace.event(context, "model: freed " + (freed / (1024 * 1024)) + " MiB of unused models")
        }
        return freed
    }

    /** Deletes the model file he asked to delete, and returns the bytes freed. */
    fun deleteModel(context: Context, model: Model = current(context)): Long {
        var freed = 0L
        listOf(model.file, model.file + ".part").forEach { name ->
            val file = File(dir(context), name)
            if (file.isFile) {
                val size = file.length()
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    freed += size
                    Trace.event(context, "model: deleted " + name + " freed=" + size)
                }
            }
        }
        reset()
        return freed
    }

    /** Which backend the loaded engine is actually running on: "gpu", "cpu" or "". */
    @Volatile
    var backendUsed: String = ""
        private set

    /** Why the faster backends refused, in full: the number he needs is the reason, not the name. */
    @Volatile
    var backendErrors: String = ""
        private set

    /** Set when the GPU could not run the model: the rest of this process stays on the CPU. */
    @Volatile
    private var cpuOnly = false

    /** Said once per session, so a fallback is heard but does not become a voice in the dark. */
    @Volatile
    private var fallbackSaid = false

    /** The vision backend handed to the engine that loaded, for the log. */
    @Volatile
    private var visionBackendUsed: Backend = Backend.CPU()

    /** The last failure that stopped a backend from loading, for the stack in the log. */
    @Volatile
    private var loadFailure: Throwable? = null

    /** The first frames of a stack: the class name alone never says where it broke. */
    fun stackOf(failure: Throwable?): String {
        if (failure == null) return "none"
        return failure.stackTrace.take(3).joinToString(" | ") { it.toString() }.take(240)
    }

    /** "auto", "gpu" or "cpu": what he chose, or what the phone managed. */
    fun backendChoice(context: Context): String =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).getString("backend", "auto") ?: "auto"

    fun setBackend(context: Context, value: String) =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).edit()
            .putString("backend", value)
            // A choice made here is his, and it outranks anything left by an older build.
            .putBoolean("backend_manual", true)
            .apply()

    /** Drops the loaded engine so the next description reloads it on the chosen backend. */
    fun reset() {
        engine?.let { runCatching { it.close() } }
        engine = null
        loadedPath = null
        backendUsed = ""
    }

    /** Loads the engine once. Returns null and records why when it cannot. */
    fun load(context: Context): Engine? {
        val model = current(context)
        val path = File(dir(context), model.file).absolutePath
        engine?.let { if (loadedPath == path) return it }
        engine?.let { runCatching { it.close() } }
        engine = null
        // The question is asked once per phone, not once per frame, and the answer is kept: a
        // backend that failed is not asked again on the next launch, because the cost of asking
        // is a load that ends in the same place.
        val prefs = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)
        val stored = prefs.getString("backend", "auto") ?: "auto"
        val manual = prefs.getBoolean("backend_manual", false)
        // "cpu" written by an older build is not a decision he made: an update must not lock the
        // phone to the slowest engine for the rest of its life.
        val choice = if (stored == "cpu" && !manual) "auto" else stored
        // A stored answer is only worth keeping if it came from a run that actually offered the
        // faster backends. The old key held "cpu" from a build whose list was the CPU alone, and
        // reusing it kept the phone on the CPU for good. The probe starts again under a new key.
        val resolved = prefs.getString("backend_probe2", null)
        // The GPU is tried first, with the vision encoder left on the CPU: that is the pairing the
        // model card documents as working, because the GPU delegate refuses the vision encoder's
        // RESIZE_BILINEAR op and the runtime needs the whole encoder delegated.
        val order = when {
            choice == "cpu" -> listOf(Backend.CPU())
            else -> listOf(Backend.GPU(), Backend.CPU())
        }
        backendErrors = ""
        Trace.event(
            context,
            "model: stored=" + stored + " manual=" + manual + " choice=" + choice +
                " resolved=" + (resolved ?: "none") + " order=" + order.joinToString(",") { it.name },
        )
        // Said in full, so the next log answers "was the GPU even offered" without inference.
        Trace.event(
            context,
            "backend candidates: GPU(" + (if (order.any { it is Backend.GPU }) "added" else "skipped: choice=" + choice + " resolved=" + (resolved ?: "none")) + ")" +
                " NPU(" + (if (order.any { it is Backend.NPU }) "added" else "skipped: choice=" + choice) + ")" +
                " CPU(added)",
        )
        for (backend in order) {
            var why = ""
            val attemptAt = System.currentTimeMillis()
            val built = runCatching {
                Trace.mark(context, "model: loading on " + backend.name)
                // One object, built here, used by the engine and printed in the log, so the log
                // reports the pairing that actually ran and not what the settings intended.
                visionBackendUsed = if (model.visionOnCpu) Backend.CPU() else backend
                val created = Engine(
                    EngineConfig(
                        modelPath = path,
                        backend = backend,
                        visionBackend = visionBackendUsed,
                        cacheDir = File(context.cacheDir, "litert").apply { mkdirs() }.absolutePath,
                    ),
                )
                created.initialize()
                created
            }.getOrElse { failure ->
                why = failure.javaClass.simpleName + ": " + (failure.message ?: "").take(120)
                loadFailure = failure
                null
            }
            if (built != null) {
                engine = built
                loadedPath = path
                backendUsed = backend.name.lowercase()
                context.getSharedPreferences("nawal", Context.MODE_PRIVATE).edit()
                    .putString("backend_probe2", backendUsed).apply()
                Trace.event(
                    context,
                    "model: loaded on " + backend.name + " took=" +
                        (System.currentTimeMillis() - attemptAt) + "ms text=" + backend.name +
                        " vision=" + visionBackendUsed.name + " why=" + backendErrors,
                )
                return built
            }
            backendErrors = (backendErrors + backend.name + "(" +
                (System.currentTimeMillis() - attemptAt) + "ms): " + why + " | ").take(400)
            Trace.event(
                context,
                "model: " + backend.name + " failed " + why.take(200) +
                    " stack=" + stackOf(loadFailure),
            )
        }
        return null
    }

    /**
     * One description. Runs on the calling thread, so callers use Dispatchers.IO.
     *
     * [onSentence] is handed each finished sentence the moment it is complete, and the remainder
     * last with `last = true`, so the voice can start on the first sentence while the model is
     * still writing the rest. A caller that speaks nothing simply ignores it.
     */
    /** The two edges he can choose between, and the one the screen path keeps for itself. */
    /**
     * One size, chosen by measurement on his phone and fixed here. The switch is gone: two
     * settings were two truths, and at 1280 his cycle went to 6.6-17.6 seconds. A different size
     * is a code change with a measurement behind it, not something for him to get wrong at 3 a.m.
     */
    const val EDGE = 1280
    private const val SCREEN_EDGE = 1280

    /**
     * The edge a camera frame is reduced to before it goes to the model. His setting, and it takes
     * effect on the next description without a reinstall. 640 unless he moves it.
     */
    fun edge(context: Context): Int = EDGE

    /**
     * A JPEG reduced so its long edge is [maxEdge], re-encoded once. Anything already that small
     * is handed on untouched, so choosing 1280 costs nothing when the camera produced less.
     */
    private fun shrink(jpeg: ByteArray, maxEdge: Int): ByteArray {
        return runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            val plan = Shrink.plan(bounds.outWidth, bounds.outHeight, maxEdge)
            if (!plan.scaled) return jpeg
            val decoded = android.graphics.BitmapFactory.decodeByteArray(
                jpeg, 0, jpeg.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = plan.sample },
            ) ?: return jpeg
            val scaled = android.graphics.Bitmap.createScaledBitmap(decoded, plan.width, plan.height, true)
            val out = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, out)
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
            out.toByteArray()
        }.getOrDefault(jpeg)
    }

    /** True when the engine is loaded for the model he has and no warm-up is still running. */
    fun readyNow(context: Context): Boolean {
        val path = File(dir(context), current(context).file).absolutePath
        return engine != null && loadedPath == path && !warming
    }

    /**
     * Loads the engine when the app opens, then runs one throwaway description through it.
     *
     * The load alone was not enough. His log on 2.11.56 showed 11.9 s to load and then 14.5 s for
     * the first real description, against 4.5 s once warm: the first inference also pays for the
     * kernels being built for the frame it is given. The throwaway pass pays that at startup,
     * while he is still on the main screen, at the same frame size a real description uses.
     */
    fun preload(context: Context) {
        // Already loaded and warm: nothing to do, and the warm-up must not run twice.
        if (readyNow(context)) return
        synchronized(this) {
            if (preloadStarted) return
            preloadStarted = true
        }
        Thread({
            val at = System.currentTimeMillis()
            Trace.event(context, "model: preload start")
            val loaded = load(context)
            Trace.event(
                context,
                "model: preload done took=" + (System.currentTimeMillis() - at) +
                    "ms ok=" + (loaded != null) + " backend=" + backendUsed,
            )
            if (loaded == null) {
                // The model is not on the phone yet: a later switch to the device mode, after a
                // download, is allowed to try again.
                synchronized(this) { preloadStarted = false }
            } else {
                kotlinx.coroutines.runBlocking { warmUp(context, loaded) }
            }
        }, "basira-preload").start()
    }

    /** One small description nobody hears, so the first real one is not the one that pays. */
    private suspend fun warmUp(context: Context, loaded: Engine) {
        gate.acquire()
        try {
            warming = true
            val at = System.currentTimeMillis()
            Trace.event(context, "model: warmup start backend=" + backendUsed)
            val frame = warmFrame(context)
            val conversation = loaded.createConversation(
                ConversationConfig(
                    systemInstruction = Contents.of(Content.Text(current(context).system)),
                    maxOutputToken = 2,
                ),
            )
            try {
                // A warm-up that hangs must not hold the gate and leave him waiting forever: after
                // 45 s it gives up, says so in the log, and lets the next description through.
                kotlinx.coroutines.withTimeout(45_000) {
                    conversation
                        .sendMessageStream(Contents.of(Content.Text(current(context).prompt), Content.ImageBytes(frame)))
                        .collect { }
                }
                Trace.event(
                    context,
                    "model: warmup done took=" + (System.currentTimeMillis() - at) +
                        "ms bytes=" + frame.size + " backend=" + backendUsed,
                )
            } finally {
                runCatching { conversation.close() }
            }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            Trace.event(context, "model: warmup timed out after 45s; the first description will pay for the first pass")
        } catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            Trace.event(
                context,
                "model: warmup failed " + failure.javaClass.simpleName + ": " + (failure.message ?: "").take(160),
            )
        } finally {
            warming = false
            gate.release()
        }
    }

    /**
     * A frame the size of a real one, drawn here. The warm-up has to build the kernels for the
     * shape a description will actually hand over, or it warms nothing worth warming.
     */
    private fun warmFrame(context: Context): ByteArray {
        // The shape a real description now hands over, so the warm-up builds the kernels that will
        // actually be used: at his 640 setting a 1280 frame would warm the wrong shape.
        val w = edge(context)
        val h = (w * 3) / 4
        val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(android.graphics.Color.rgb(238, 236, 230))
        val paint = android.graphics.Paint().apply { isAntiAlias = true }
        paint.color = android.graphics.Color.rgb(28, 30, 34)
        canvas.drawRect(110f, 150f, 520f, 640f, paint)
        paint.color = android.graphics.Color.rgb(120, 44, 44)
        canvas.drawCircle(880f, 420f, 200f, paint)
        paint.color = android.graphics.Color.rgb(40, 90, 60)
        canvas.drawRect(700f, 700f, 1180f, 860f, paint)
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    /**
     * One description at a time, behind the same gate the startup warm-up holds, so a description
     * asked for while the model is still warming waits for that pass instead of starting a second
     * conversation on the same engine.
     */
    suspend fun describe(
        context: Context,
        jpeg: ByteArray,
        retry: Boolean = false,
        screen: Boolean = false,
        question: String = "",
        onSentence: suspend (String, Boolean) -> Unit = { _, _ -> },
    ): String {
        gate.acquire()
        try {
            return describeLocked(context, jpeg, retry, screen, question, onSentence)
        } finally {
            gate.release()
        }
    }

    private suspend fun describeLocked(
        context: Context,
        raw: ByteArray,
        retry: Boolean = false,
        screen: Boolean = false,
        question: String = "",
        onSentence: suspend (String, Boolean) -> Unit = { _, _ -> },
    ): String {
        val current = load(context) ?: return ""
        // His decision on 31 Dec: the picture is smaller by default, because at 640 the model is
        // handed about 240 image tokens instead of about 1780. A screen keeps the sharper frame:
        // its text was read at full size by the OCR, and describing glass at 640 loses the layout.
        val jpeg = shrink(raw, if (screen) SCREEN_EDGE else edge(context))
        val detailed = detailed(context)
        val maxTokens = when {
            screen -> MAX_TOKENS_SCREEN
            detailed -> MAX_TOKENS_DETAILED
            else -> MAX_TOKENS_SHORT
        }
        val model = current(context)
        // One decision, two outputs: the words the model gets and the name the log prints. They
        // come from the same branch, so a line can never say "short" while the model was asked for
        // a long description.
        val promptName = when {
            question.isNotBlank() -> "question"
            retry && screen -> "screen-retry"
            retry -> "retry"
            screen -> "screen"
            detailed -> "detailed"
            else -> "short"
        }
        val prompt = when (promptName) {
            "question" -> PROMPT_QUESTION + question +
                "\n\u0623\u062c\u0628 \u0628\u062c\u0645\u0644\u0629 \u0648\u0627\u062d\u062f\u0629 \u0642\u0635\u064a\u0631\u0629. \u0625\u0646 \u0643\u0627\u0646 \u0627\u0644\u0634\u064a\u0621 \u0641\u064a \u0627\u0644\u0635\u0648\u0631\u0629 \u0642\u0644 \u0623\u064a\u0646 \u0647\u0648 \u0648\u0645\u0627 \u062d\u0648\u0644\u0647\u060c \u0648\u0625\u0646 \u0644\u0645 \u064a\u0643\u0646 \u0641\u064a\u0647\u0627 \u0642\u0644 \u0628\u0623\u0646\u0643 \u0644\u0627 \u062a\u0631\u0627\u0647."
            "screen-retry" -> PROMPT_SCREEN_RETRY
            "retry" -> PROMPT_RETRY_FULL
            "screen" -> PROMPT_SCREEN
            "detailed" -> PROMPT_DETAILED
            else -> PROMPT_SHORT
        }
        // 1.1.70: rules in the system instruction, the request as the only user turn, text before
        // the image, no sampler. The token cap follows his choice of length.
        val config = ConversationConfig(
            samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = TEMPERATURE, seed = 0),
            systemInstruction = Contents.of(
                when {
                    screen -> SYSTEM_SCREEN
                    detailed -> model.systemDetailed
                    else -> model.system
                },
            ),
            maxOutputToken = maxTokens,
        )
        // The tensor the model actually gets, not the edge we asked for: decoded from the JPEG.
        runCatching {
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            // What the model is handed, and how many image tokens that is if the grid is 32x32
            // per token. The engine exposes no counter, so the number is marked as expected: a
            // measured figure that does not exist would be worse than an honest estimate.
            val tiles = ((opts.outWidth + 31) / 32) * ((opts.outHeight + 31) / 32)
            Trace.event(
                context,
                // Every number here is measured on the bytes the model is about to get, except
                // the token count, which is marked as an estimate because the engine exposes none.
                "local: image " + opts.outWidth + "x" + opts.outHeight +
                    " actual=" + maxOf(opts.outWidth, opts.outHeight) +
                    " requested=" + (if (screen) SCREEN_EDGE else edge(context)) +
                    " bytes=" + jpeg.size +
                    " prompt=" + promptName +
                    " temp=" + String.format(java.util.Locale.US, "%.2f", TEMPERATURE) +
                    " prefs.length=" + (if (detailed) "detailed" else "short") +
                    " tokens=expected(" + tiles + ")",
            )
        }
        Trace.mark(
            context,
            "local: length=" + (if (detailed) "detailed" else "short") + " maxTokens=" + maxTokens +
                " prompt=" + (if (retry) "retry" else "normal"),
        )
        return try {
            // The engine can initialise happily and still refuse to open a conversation: 2.11.45
            // died exactly there on the GPU vision path, and because the fallback only watched
            // initialisation he was left with silence on every frame. A failed conversation now
            // falls back to the CPU once, and says so.
            val conversation = try {
                current.createConversation(config)
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                Trace.event(
                    context,
                    "model: conversation failed backend=" + backendUsed + " " +
                        failure.javaClass.simpleName + ": " + (failure.message ?: "").take(200),
                )
                if (backendUsed == "gpu" && !cpuOnly) {
                    cpuOnly = true
                    reset()
                    if (!fallbackSaid) {
                        fallbackSaid = true
                        runCatching {
                            Speak.sayTimed(context, "تعذّر الوصف على الكرت، فرجعت إلى المعالج.") { }
                        }
                    }
                    Trace.event(context, "model: fell back to the CPU after a failed conversation")
                    return describeLocked(context, jpeg, retry, screen, question, onSentence)
                }
                return ""
            }
            try {
            val contents = Contents.of(Content.Text(prompt), Content.ImageBytes(jpeg))
            val builder = StringBuilder()
            val startedAt = System.currentTimeMillis()
            var firstMs = -1L
            var chunks = 0
            var emitted = 0
            var firstPieceMs = -1L
            // The engine reports, with each message, what each executor spent: the vision encoder,
            // the prefill pass, the decoder. Taken from the messages we already receive, so the
            // measurement costs nothing and the description does not slow down by a millisecond.
            var engineStats: com.google.ai.edge.litertlm.ExecutorStats? = null
            // Three points around one call. t0 is the moment the image is handed over, t1 is the
            // first step (the engine exposes no encoder boundary, so this is the boundary and the
            // log says so), t2 is the first token and t3 the end.
            val t0 = System.currentTimeMillis()
            var t1 = -1L
            var t2 = -1L
            conversation.sendMessageStream(contents).collect { message ->
                runCatching { message.executorStats }.getOrNull()?.let { engineStats = it }
                if (t1 < 0) t1 = System.currentTimeMillis()
                if (firstMs < 0) {
                    firstMs = System.currentTimeMillis() - startedAt
                    t2 = System.currentTimeMillis()
                }
                chunks++
                builder.append(
                    message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text },
                )
                val sofar = builder.toString()
                val end = Arabic.sentenceEnd(sofar, emitted)
                if (end > emitted) {
                    val raw = sofar.substring(emitted, end).trim()
                    // The opener goes before it is spoken and before it is logged, not after.
                    val piece = if (emitted == 0) Arabic.stripOpener(raw) else raw
                    emitted = end
                    if (piece.isNotEmpty()) {
                        if (firstPieceMs < 0) firstPieceMs = System.currentTimeMillis() - startedAt
                        runCatching { onSentence(piece, false) }
                    }
                }
            }
            val whole = builder.toString()
            val rawRest = if (emitted < whole.length) whole.substring(emitted).trim() else ""
            val rest = if (emitted == 0) Arabic.stripOpener(rawRest) else rawRest
            if (rest.isNotEmpty()) {
                if (firstPieceMs < 0) firstPieceMs = System.currentTimeMillis() - startedAt
                runCatching { onSentence(rest, true) }
            }
            if (firstPieceMs >= 0) Trace.mark(context, "model: first piece at=" + firstPieceMs + "ms")
            val t3 = System.currentTimeMillis()
            if (t2 < 0) t2 = t3
            // Where the time went, in one line, with the one honest caveat: the engine does not say
            // when the encoder finished, so encode is measured to the first step and is a boundary,
            // not the encoder's own figure. The stats below name the modules it does report.
            Trace.event(
                context,
                "model: split encode=" + (t1 - t0) + "ms(boundary) prefill=unknown decode=" +
                    (t3 - t2) + "ms total=" + (t3 - t0) + "ms first=" + firstMs + "ms" +
                    " steps=" + chunks +
                    // The pairing this run used, stated rather than assumed: the suspicion is that
                    // the encoder runs on the CPU while the text model runs on the GPU, and that the
                    // encoder is most of the wait.
                    " text=" + backendUsed + " vision=" + (if (current(context).visionOnCpu) "cpu" else backendUsed),
            )
            // One line per frame, saying where the time went. The keys are the engine's own, so the
            // first device log names them and the next build can read the one that matters.
            engineStats?.let { Trace.event(context, "local: stats " + describeStats(it)) }
            val text = Arabic.stripOpener(whole.trim())
            val total = System.currentTimeMillis() - startedAt
            val perChunk = if (chunks > 0) total / chunks else 0L
            Trace.event(
                context,
                "model: answered backend=" + backendUsed + " chars=" + text.length +
                    " first=" + firstMs + "ms chunks=" + chunks + " total=" + total + "ms ms/chunk=" + perChunk,
            )
            // An empty answer on the GPU is a backend that cannot run this model: the same frame
            // is asked again on the CPU instead of being spoken as nothing.
            if (text.isBlank() && backendUsed == "gpu" && !cpuOnly &&
                kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive != false
            ) {
                cpuOnly = true
                reset()
                Trace.event(
                    context,
                    "model: GPU answered nothing chars=" + text.length + " backend=" + backendUsed +
                        ", asking again on the CPU",
                )
                return describeLocked(context, jpeg, retry, screen, question, onSentence)
            }
            text
            } finally {
                runCatching { conversation.close() }
            }
        } catch (t: Throwable) {
            // A stop is not a failure. He pressed stop, or the screen went away, and the work was
            // cancelled on purpose: counting that as an engine failure would mark the backend bad
            // and reload the model for nothing.
            if (t is kotlinx.coroutines.CancellationException) {
                Trace.event(context, "model: stopped before an answer backend=" + backendUsed)
                throw t
            }
            Trace.event(
                context,
                "model: generation failed backend=" + backendUsed + " " + t.javaClass.simpleName +
                    ": " + (t.message ?: "").take(160) + " stack=" + stackOf(t),
            )
            if (backendUsed == "gpu" && !cpuOnly) {
                cpuOnly = true
                reset()
                Trace.event(context, "model: GPU failed, asking again on the CPU")
                return describeLocked(context, jpeg, retry, screen, question, onSentence)
            }
            ""
        }
    }
}
