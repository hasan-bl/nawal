package com.basira.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/**
 * The text on the glass, read by a real OCR engine on the phone.
 *
 * In airplane mode the screen used to be described by the small model, and its answer for a page of
 * text was a vague sentence about a phone screen. Tesseract reads the letters themselves, in order,
 * with no network at all: the Arabic model travels inside the app, so it works the first time the
 * phone is offline, not after a download that can fail in exactly the moment it is needed.
 */
object Ocr {

    /** Fewer characters than this is not a read: the description takes over. */
    const val MIN_CHARS = 6

    /** Text covering less of the frame than this means there is something else on it as well. */
    const val SPARSE = 0.10

    const val AUTO = "auto"
    const val OCR = "ocr"
    const val MODEL = "model"

    /** The two Arabic models he can choose between: the accurate one, and the fast one. */
    const val BEST = "best"
    const val FAST = "fast"

    data class Read(val text: String, val chars: Int, val ms: Long, val coverage: Double, val confidence: Int)

    private val lock = Any()
    private var engine: TessBaseAPI? = null
    private var engineLang: String? = null
    private var engineFailed = false

    fun mode(context: Context): String = prefs(context).getString("text_mode", AUTO) ?: AUTO

    fun set(context: Context, mode: String) {
        prefs(context).edit().putString("text_mode", mode).apply()
    }

    fun label(context: Context): String = when (mode(context)) {
        OCR -> "OCR"
        MODEL -> "النموذج"
        else -> "تلقائي"
    }

    fun next(context: Context): String = when (mode(context)) {
        AUTO -> OCR
        OCR -> MODEL
        else -> AUTO
    }

    /**
     * Which Arabic model to read with.
     *
     * The accurate model (tessdata_best, 12.6 MB) reads a photographed page far better than the
     * fast one (1.4 MB): on a skewed, blurred, noisy page the characters came out 54.7% right
     * against 38.5%, and the digits 88.6% against 84.9%, at about half a second more per page on a
     * desktop. He asked for the better engine, so that is the default and speed is the option.
     */
    fun quality(context: Context): String = prefs(context).getString("ocr_quality", BEST) ?: BEST

    fun setQuality(context: Context, value: String) {
        prefs(context).edit().putString("ocr_quality", value).apply()
    }

    fun qualityLabel(context: Context): String = if (quality(context) == FAST) "أسرع" else "أدق"

    fun nextQuality(context: Context): String = if (quality(context) == FAST) BEST else FAST

    /** The Tesseract language name: the file name without .traineddata. */
    fun lang(context: Context): String = if (quality(context) == FAST) "ara_fast" else "ara"

    /** What the frame says, or null when the engine is not usable on this phone. */
    fun read(context: Context, jpeg: ByteArray): Read? {
        val started = System.currentTimeMillis()
        val api = engine(context) ?: return null
        val bitmap = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull() ?: return null
        val prepared = prepare(bitmap)
        val raw = runCatching {
            synchronized(lock) {
                api.setImage(prepared)
                OcrBridge.text(api) ?: ""
            }
        }.getOrElse { failure ->
            Trace.event(context, "ocr: read failed " + failure.javaClass.simpleName)
            if (prepared !== bitmap) prepared.recycle()
            bitmap.recycle()
            return null
        }
        val coverage = runCatching { coverage(api, prepared.width, prepared.height) }.getOrDefault(0.0)
        val confidence = runCatching { api.meanConfidence() }.getOrDefault(0)
        if (prepared !== bitmap) prepared.recycle()
        bitmap.recycle()
        val text = assemble(raw)
        return Read(text, text.length, System.currentTimeMillis() - started, coverage, confidence)
    }

    /**
     * The read, as one thing to say: line after line, top to bottom, with the empty lines and the
     * stray marks the engine leaves behind taken out. Pure, so it can be tested off the phone.
     */
    fun assemble(raw: String): String {
        val lines = ArrayList<String>()
        for (line in raw.split("\n")) {
            val clean = line
                .replace("\u200e", "").replace("\u200f", "")
                .replace("\u202a", "").replace("\u202b", "").replace("\u202c", "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (clean.isEmpty()) continue
            // A line of dots or dashes is the engine seeing a line, not reading one.
            if (clean.none { it.isLetter() || it.isDigit() }) continue
            lines.add(clean)
        }
        return lines.joinToString("، ")
    }

    /** The share of the frame the words cover, so a screen with pictures can say so. */
    private fun coverage(api: TessBaseAPI, width: Int, height: Int): Double {
        val total = width.toDouble() * height.toDouble()
        if (total <= 0.0) return 0.0
        val words = api.words ?: return 0.0
        try {
            var area = 0.0
            for (index in 0 until words.size()) {
                val box = runCatching { words.getBox(index) }.getOrNull() ?: continue
                area += box.width.toDouble() * box.height.toDouble()
            }
            return (area / total).coerceIn(0.0, 1.0)
        } finally {
            runCatching { words.recycle() }
        }
    }

    /** Small text is the engine's enemy: a narrow frame is enlarged before it is read. */
    private fun prepare(source: Bitmap): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest >= 1400) return source
        val factor = 1400f / longest
        return runCatching {
            Bitmap.createScaledBitmap(
                source,
                (source.width * factor).toInt().coerceAtLeast(1),
                (source.height * factor).toInt().coerceAtLeast(1),
                true,
            )
        }.getOrDefault(source)
    }

    /**
     * The data directory Tesseract is given, and the file it reads from it.
     *
     * Tesseract appends "/tessdata/<lang>.traineddata" to the path it is handed, so the path must
     * be the parent of "tessdata" and not "tessdata" itself. It was the other way round for one
     * build, and init failed in 29 ms without saying why.
     */
    fun dataPath(filesDir: File): File = File(filesDir, "ocr")

    fun modelFile(path: File, lang: String = "ara"): File = File(File(path, "tessdata"), lang + ".traineddata")

    private fun engine(context: Context): TessBaseAPI? = synchronized(lock) {
        val wanted = lang(context)
        engine?.let { if (engineLang == wanted) return it }
        if (engineFailed && engineLang == wanted) return null
        // A different model means a different engine: the old one is closed, not reused.
        if (engine != null && engineLang != wanted) {
            runCatching { engine?.recycle() }
            engine = null
            engineFailed = false
        }
        val path = dataPath(context.filesDir)
        val model = modelFile(path, wanted)
        if (!copyModel(context, model, wanted)) {
            engineFailed = true
            Trace.detail(context, "ocr: arabic model could not be copied from the app to " + model.absolutePath)
            return null
        }
        diagnose(context, path, model)
        val started = System.currentTimeMillis()
        val api = try {
            TessBaseAPI()
        } catch (failure: Throwable) {
            engineFailed = true
            logFailure(context, "constructor", failure)
            return null
        }
        var ok = init(context, api, path, wanted, "files")
        if (!ok) {
            // One more home for the model, in case the first directory is the thing it dislikes.
            val second = dataPath(File(context.cacheDir, "ocr-second"))
            val secondModel = modelFile(second, wanted)
            if (copyModel(context, secondModel, wanted)) {
                diagnose(context, second, secondModel)
                ok = init(context, api, second, wanted, "cache")
            }
        }
        if (!ok) {
            engineFailed = true
            runCatching { api.recycle() }
            Trace.detail(
                context,
                "ocr: engine init failed twice ms=" + (System.currentTimeMillis() - started) +
                    " - the reader is off for this session",
            )
            return null
        }
        runCatching { api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO) }
        engine = api
        engineLang = wanted
        Trace.event(context, "ocr: engine ready ms=" + (System.currentTimeMillis() - started) + " model=" + wanted)
        api
    }

    /** One init attempt, with its exception written out in full when it fails. */
    private fun init(context: Context, api: TessBaseAPI, path: File, lang: String, home: String): Boolean {
        val started = System.currentTimeMillis()
        val outcome = runCatching {
            api.init(
                path.absolutePath,
                lang,
                TessBaseAPI.OEM_LSTM_ONLY,
                mapOf("preserve_interword_spaces" to "1"),
            )
        }
        val ms = System.currentTimeMillis() - started
        val ok = outcome.getOrDefault(false)
        if (!ok) {
            outcome.exceptionOrNull()?.let { logFailure(context, "init-" + home, it) }
            Trace.detail(
                context,
                "ocr: init returned false home=" + home + " ms=" + ms + " path=" + path.absolutePath +
                    " model=" + modelFile(path, lang).length() + "B",
            )
        }
        return ok
    }

    /** Everything a failure needs: the exception, its cause, six frames, and where the files are. */
    private fun logFailure(context: Context, where: String, failure: Throwable) {
        val stack = failure.stackTrace.take(6).joinToString(" <- ") { it.toString() }
        Trace.detail(
            context,
            "ocr: failed at=" + where + " type=" + failure.javaClass.name +
                " msg=" + (failure.message ?: "none") +
                " cause=" + (failure.cause?.let { it.javaClass.name + ":" + it.message } ?: "none"),
        )
        Trace.detail(context, "ocr: stack at=" + where + " " + stack.take(900))
    }

    /** The paths, the files and the native library, on three short lines the report can carry. */
    private fun diagnose(context: Context, path: File, model: File) {
        val natives = runCatching { context.applicationInfo.nativeLibraryDir }.getOrDefault("?")
        val lib = File(natives, "libtesseract.so")
        val load = runCatching { System.loadLibrary("tesseract") }
        val list = runCatching { model.parentFile?.list()?.joinToString(",") }.getOrNull() ?: "?"
        Trace.event(
            context,
            "ocr: path dp=" + path.absolutePath + " exists=" + path.exists() +
                " tessdata=" + (model.parentFile?.exists() ?: false) + " model=" + model.exists() +
                " bytes=" + model.length(),
        )
        Trace.event(context, "ocr: files in tessdata=" + list.take(80))
        Trace.event(
            context,
            "ocr: native dir=" + natives + " lib=" + lib.exists() +
                " load=" + load.isSuccess +
                (load.exceptionOrNull()?.let { " err=" + it.javaClass.simpleName } ?: ""),
        )
    }

    /**
     * The Arabic model, carried in the app and copied out once: Tesseract reads its data from a
     * directory, and an asset is not one.
     */
    private fun copyModel(context: Context, file: File, lang: String): Boolean {
        if (file.exists() && file.length() > 100_000) return true
        return runCatching {
            file.parentFile?.mkdirs()
            context.assets.open("tessdata/" + lang + ".traineddata").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            Trace.event(context, "ocr: model copied bytes=" + file.length() + " to=" + file.parentFile?.absolutePath)
            file.length() > 100_000
        }.getOrElse { failure ->
            Trace.detail(context, "ocr: copy failed type=" + failure.javaClass.name + " msg=" + (failure.message ?: "none"))
            false
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)
}
