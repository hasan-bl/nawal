package com.basira.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * The text on the glass, read by a real OCR engine on the phone.
 *
 * In airplane mode the screen used to be described by the small model, and its answer for a page of
 * text was a vague sentence about a phone screen. This reads the letters themselves, in order, with
 * no network at all: arabic-ocr-nano travels inside the app, so it works the first time the phone is
 * offline, not after a download that can fail in exactly the moment it is needed.
 */
object Ocr {

    /** Fewer characters than this is not a read: the description takes over. */
    const val MIN_CHARS = 6

    /** Text covering less of the frame than this means there is something else on it as well. */
    const val SPARSE = 0.10

    /** The two weights he can choose between: the full models, and their smaller int8 versions. */
    const val BEST = "best"
    const val FAST = "fast"

    const val AUTO = "auto"
    const val OCR = "ocr"
    const val MODEL = "model"

    /** The longest edge the engine ever sees. Nothing is enlarged past it, and nothing above it stays. */
    const val MAX_EDGE = OnnxOcr.MAX_EDGE

    /** Sauvola's window and k, as measured on a printed page. */
    const val SAUVOLA_WINDOW = 25
    const val SAUVOLA_K = 0.2

    /** A tilt below this is not worth a rotation. */
    const val MIN_ANGLE = 0.4
    const val MAX_ANGLE = 7.0
    const val ANGLE_STEP = 0.5


    data class Read(
        val text: String,
        val chars: Int,
        val ms: Long,
        val coverage: Double,
        val confidence: Int,
        val words: Int = 0,
        val width: Int = 0,
        val height: Int = 0,
        val angle: Double = 0.0,
        val prepareMs: Long = 0,
    )

    private val lock = Any()

    fun mode(context: Context): String = prefs(context).getString("text_mode", AUTO) ?: AUTO

    /**
     * The mode was decided for him once, and the switch moved to settings.
     *
     * He said "set it to the best and take it off the main screen". This runs once: after that the
     * setting belongs to the settings screen and he can change it there.
     */
    fun pinAutoOnce(context: Context) {
        val store = prefs(context)
        if (store.getBoolean("text_mode_pinned", false)) return
        store.edit().putString("text_mode", AUTO).putBoolean("text_mode_pinned", true).apply()
        Trace.event(context, "ocr: text mode pinned to auto, switch moved to settings")
    }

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

    /** What the frame says, or null when the engine is not usable on this phone. */
    fun read(context: Context, jpeg: ByteArray): Read? {
        val started = System.currentTimeMillis()
        val bitmap = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()
            ?: return null
        val gray = grayOf(bitmap)
        bitmap.recycle()
        val text = OnnxOcr.read(context, gray.pixels, gray.width, gray.height)
        if (text == null) {
            // Two different things used to share one message: an engine that cannot load, and a
            // frame that simply holds no text. His log had 14 "engine not available" beside reads
            // that had run for a second.
            val usable = runCatching { OnnxOcr.warm(context) }.getOrDefault(false)
            Trace.event(
                context,
                "ocr: nothing read size=" + gray.width + "x" + gray.height +
                    " engine=" + (if (usable) "loaded" else "unavailable") +
                    " ms=" + (System.currentTimeMillis() - started),
            )
            return null
        }
        val assembled = assemble(text)
        // The share of the frame's rows that carry ink, measured on the grayscale the engine was
        // given. It was a hard-coded 0.0, which made the gate's "coverage >= 0.25" impossible and
        // threw away every read that had actually worked.
        val coverage = OnnxOcr.inkCoverage(gray.pixels, gray.width, gray.height)
        val read = Read(
            text = assembled,
            chars = assembled.length,
            ms = System.currentTimeMillis() - started,
            coverage = coverage,
            confidence = 0,
            words = assembled.split(" ").count { it.isNotBlank() },
            width = gray.width,
            height = gray.height,
            angle = 0.0,
            prepareMs = gray.ms,
        )
        Trace.event(
            context,
            "ocr: read chars=" + read.chars + " words=" + read.words +
                " size=" + read.width + "x" + read.height +
                " prepMs=" + read.prepareMs + " totalMs=" + read.ms,
        )
        return read
    }

    /**
     * The frame as grayscale, its long side capped and never enlarged.
     *
     * The cap is what keeps the detector's memory bounded: a twelve-megapixel photograph becomes a
     * two-thousand-pixel one, and nothing in the pipeline ever scales it up.
     */
    private fun grayOf(source: Bitmap): Gray {
        val started = System.currentTimeMillis()
        val scale = OnnxOcr.MAX_EDGE.toFloat() / maxOf(source.width, source.height)
        val scaled = if (scale < 0.99f) {
            runCatching {
                Bitmap.createScaledBitmap(
                    source,
                    (source.width * scale).toInt().coerceAtLeast(1),
                    (source.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            }.getOrDefault(source)
        } else {
            source
        }
        val w = scaled.width
        val h = scaled.height
        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        if (scaled !== source) scaled.recycle()
        val gray = ByteArray(w * h)
        for (index in pixels.indices) {
            val pixel = pixels[index]
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            gray[index] = ((r * 299 + g * 587 + b * 114) / 1000).toByte()
        }
        return Gray(gray, w, h, System.currentTimeMillis() - started)
    }

    private class Gray(val pixels: ByteArray, val width: Int, val height: Int, val ms: Long)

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

    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)
}
