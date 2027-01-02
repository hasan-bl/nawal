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

    /**
     * What a read has to be made of to count as reading.
     *
     * On 2.11.66 his log had `ocr: read chars=21 words=4` of stray marks that the gate passed as
     * writing, because a character count says nothing about whether the characters are letters.
     */
    const val MIN_LETTERS = 4
    const val MIN_LETTER_SHARE = 0.55

    /**
     * How many words may mix Arabic and Latin letters before the read is noise.
     *
     * His 2.11.66 junk read was 21 characters of `٢etr`, `Tn٦٣٥ح`, `لmيحOه`: letter-heavy by any
     * character count, because a noise read is made of letters too. What gives it away is that the
     * engine swaps scripts inside a word, which real Arabic print never does.
     */
    const val MAX_MIXED = 0.25

    /** The middle of the frame, for the second attempt: where he aims the phone. */
    const val CROP = 0.72

    /** Above this many pixels a frame is decoded halved: below it, at the camera's own resolution. */
    private const val MAX_DECODE_PIXELS = 16_000_000L

    /** Characters that carry no meaning of their own, left out of the letter count. */
    private const val NEUTRAL = "\u060C,.!?:;\u061F\u2026-"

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
        /** What the read is made of: letters and digits against the engine's stray marks. */
        val letters: Int = 0,
        val latin: Int = 0,
        val marks: Int = 0,
        val share: Double = 0.0,
        /** The share of words that mix Arabic and Latin letters: the engine's signature on noise. */
        val mixed: Double = 0.0,
        /** True when the engine answered with marks instead of words: a guess at noise. */
        val junk: Boolean = false,
        val cropped: Boolean = false,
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
    fun read(context: Context, jpeg: ByteArray, crop: Double = 0.0): Read? {
        val started = System.currentTimeMillis()
        val full = decode(jpeg) ?: return null
        // The second attempt reads the middle of the frame: a page photographed from a little
        // further back fills too little of the picture for the engine to hold onto the lines.
        val bitmap = if (crop > 0.0 && crop < 1.0) {
            val kept = cropCentre(full, crop)
            if (kept !== full) full.recycle()
            kept
        } else {
            full
        }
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
        val counted = letters(assembled)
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
            letters = counted.letters,
            latin = counted.latin,
            marks = counted.marks,
            share = counted.share,
            mixed = counted.mixedShare,
            junk = counted.junk,
            cropped = crop > 0.0,
        )
        Trace.event(
            context,
            "ocr: read chars=" + read.chars + " words=" + read.words +
                " letters=" + read.letters + " share=" + fmt(read.share) +
                " latin=" + fmt(if (counted.letters == 0) 0.0 else counted.latinShare) +
                " mixed=" + fmt(counted.mixedShare) +
                " junk=" + read.junk + " crop=" + read.cropped +
                " size=" + read.width + "x" + read.height +
                " prepMs=" + read.prepareMs + " totalMs=" + read.ms,
        )
        return read
    }

    /**
     * The document reader's read: the full frame, then the middle of it.
     *
     * Both attempts are logged, found or not: the last two builds were diagnosed from lines that
     * did not exist, and a reader that quietly gives up is the failure he cannot see.
     */
    fun readPage(context: Context, jpeg: ByteArray): Read? {
        val first = read(context, jpeg)
        val firstGood = first != null && !first.junk && first.chars >= MIN_CHARS
        Trace.event(context, "reader: page attempt=1 " + summary(first) + " keep=" + firstGood)
        if (firstGood) return first
        val second = read(context, jpeg, crop = CROP)
        val secondGood = second != null && !second.junk && second.chars >= MIN_CHARS
        Trace.event(context, "reader: page attempt=2 crop=" + CROP + " " + summary(second) + " keep=" + secondGood)
        return when {
            secondGood && (first == null || second!!.chars > first.chars) -> second
            firstGood -> first
            secondGood -> second
            // Neither attempt produced words: a page of marks is not a page, and saying it read
            // nothing is better than reading noise to him.
            else -> null
        }
    }

    /** One attempt, as one line. */
    private fun summary(read: Read?): String = if (read == null) {
        "chars=0 letters=0 share=0.00 junk=none"
    } else {
        "chars=" + read.chars + " letters=" + read.letters + " share=" + fmt(read.share) +
            " junk=" + read.junk + " size=" + read.width + "x" + read.height + " ms=" + read.ms
    }

    private fun fmt(value: Double): String = String.format(java.util.Locale.US, "%.2f", value)

    /**
     * The frame at the camera's own resolution.
     *
     * Print needs the pixels: at 1530x2040 a photographed page lost half its letters, and the copy
     * handed to the model at 960x1280 lost all of them. Only a frame too large to hold in memory is
     * halved, and a refused allocation falls back to the same halving instead of failing the read.
     */
    private fun decode(jpeg: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds) }
        val pixels = bounds.outWidth.toLong() * bounds.outHeight
        val sample = if (pixels > MAX_DECODE_PIXELS) 2 else 1
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val full = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) }.getOrNull()
        if (full != null) return full
        val halved = BitmapFactory.Options().apply {
            inSampleSize = 2
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, halved) }.getOrNull()
    }

    private fun cropCentre(source: Bitmap, keep: Double): Bitmap {
        val width = (source.width * keep).toInt().coerceAtLeast(1)
        val height = (source.height * keep).toInt().coerceAtLeast(1)
        return runCatching {
            Bitmap.createBitmap(source, (source.width - width) / 2, (source.height - height) / 2, width, height)
        }.getOrDefault(source)
    }

    /** Letters, digits and marks, counted on the read itself. */
    data class Letters(
        val letters: Int,
        val latin: Int,
        val digits: Int,
        val marks: Int,
        val tokens: Int = 0,
        val mixed: Int = 0,
    ) {
        val total: Int get() = letters + digits + marks
        /** The share of what was read that is letters or digits. */
        val share: Double get() = if (total == 0) 0.0 else (letters + digits).toDouble() / total
        val latinShare: Double get() = if (letters == 0) 0.0 else latin.toDouble() / letters
        /** The share of words holding both an Arabic and a Latin letter. */
        val mixedShare: Double get() = if (tokens == 0) 0.0 else mixed.toDouble() / tokens
        /** The engine produced marks instead of words: a guess at noise, not a read. */
        val junk: Boolean
            get() = letters + digits < MIN_LETTERS ||
                share < MIN_LETTER_SHARE ||
                (tokens >= 4 && mixedShare >= MAX_MIXED)
    }

    fun letters(text: String): Letters {
        var letters = 0
        var latin = 0
        var digits = 0
        var marks = 0
        var tokens = 0
        var mixed = 0
        for (token in text.split(" ", "\n", "\t", "\u060C", ",")) {
            val word = token.trim()
            if (word.isEmpty()) continue
            tokens++
            var arabicIn = false
            var latinIn = false
            for (ch in word) {
                if (!ch.isLetter()) continue
                if (ch.code < 0x0590) latinIn = true else arabicIn = true
            }
            if (arabicIn && latinIn) mixed++
        }
        for (ch in text) {
            when {
                ch.isWhitespace() -> {}
                ch in NEUTRAL -> {}
                ch.isDigit() -> digits++
                ch.isLetter() -> {
                    letters++
                    // The page is Arabic: Latin letters are either a word he may want kept, or the
                    // engine's noise. Counted apart so the log can say which.
                    if (ch.code < 0x0590) latin++
                }
                else -> marks++
            }
        }
        return Letters(letters, latin, digits, marks, tokens, mixed)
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
