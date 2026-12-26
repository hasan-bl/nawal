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

    data class Read(val text: String, val chars: Int, val ms: Long, val coverage: Double, val confidence: Int)

    private val lock = Any()
    private var engine: TessBaseAPI? = null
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

    private fun engine(context: Context): TessBaseAPI? = synchronized(lock) {
        engine?.let { return it }
        if (engineFailed) return null
        val data = traineddata(context)
        if (data == null) {
            engineFailed = true
            Trace.event(context, "ocr: arabic model missing from the app")
            return null
        }
        val started = System.currentTimeMillis()
        val api = TessBaseAPI()
        val ok = runCatching {
            api.init(
                data.parentFile!!.absolutePath,
                "ara",
                TessBaseAPI.OEM_LSTM_ONLY,
                mapOf("preserve_interword_spaces" to "1"),
            )
        }.getOrDefault(false)
        if (!ok) {
            engineFailed = true
            runCatching { api.recycle() }
            Trace.event(context, "ocr: engine init failed ms=" + (System.currentTimeMillis() - started))
            return null
        }
        runCatching { api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO) }
        engine = api
        Trace.event(context, "ocr: engine ready ms=" + (System.currentTimeMillis() - started))
        api
    }

    /**
     * The Arabic model, carried in the app and copied out once: Tesseract reads its data from a
     * directory, and an asset is not one.
     */
    private fun traineddata(context: Context): File? {
        val folder = File(context.filesDir, "ocr/tessdata")
        val file = File(folder, "ara.traineddata")
        if (file.exists() && file.length() > 100_000) return file
        val copied = runCatching {
            folder.mkdirs()
            context.assets.open("tessdata/ara.traineddata").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            Trace.event(context, "ocr: model copied bytes=" + file.length())
            file
        }.getOrNull()
        return copied?.takeIf { it.length() > 100_000 }
    }

    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)
}
