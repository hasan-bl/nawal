package com.basira.phone

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Reading printed Arabic with arabic-ocr-nano, on the phone, with no network.
 *
 * Two small ONNX models: one finds the lines on a page, the other reads a single line. They replace
 * Tesseract, so there is no second engine behind them: every failure has to end in a sentence he can
 * act on, never in silence and never in a line of nonsense.
 *
 * The pipeline is the model author's own, ported as it is: the detector works at half resolution and
 * marks the core of each line, then every ink pixel joins its nearest core; the recogniser reads a
 * line as an image scanned left to right, which for Arabic means the text comes back reversed, so the
 * sequence is turned round and the digits and Latin words inside it are turned back again.
 */
object OnnxOcr {

    private const val DET_ASSET = "det.onnx"
    private const val REC_ASSET = "rec.onnx"
    // The smaller quantised pair: the «أسرع» choice, same pipeline, less memory and less time.
    private const val DET_FAST_ASSET = "det.int8.onnx"
    private const val REC_FAST_ASSET = "rec.int8.onnx"

    /** The detector's own working height. The reference pipeline uses this and nothing else. */
    private const val DET_H = 1024

    /** A photo's long side, capped before anything else runs: no upscaling, ever. */
    const val MAX_EDGE = 2048

    /** The recogniser's line height. */
    private const val REC_H = 32

    private const val CORE_THR = 0.5f
    private const val FULL_THR = 0.5f
    private const val CORE_CONF = 0.8f
    private const val MIN_H_RATIO = 0.5f
    private const val REACH = 0.75f
    private const val GROW_LIMIT = 64

    /** The core height the detector was trained on, and how far off is worth a second pass. */
    private const val NORM_H = 7.0
    private const val NORM_TOL = 2.0

    private val lock = Any()
    private var env: OrtEnvironment? = null
    private var det: OrtSession? = null
    private var rec: OrtSession? = null
    private var fast = false

    fun ready(): Boolean = synchronized(lock) { det != null && rec != null }

    /** Loads both models from the APK. Safe to call on every read: it loads once. */
    fun warm(context: Context): Boolean = synchronized(lock) {
        val wantFast = Ocr.quality(context) == Ocr.FAST
        if (det != null && rec != null && wantFast == fast) return true
        // A different pair of weights: the old sessions are closed, not kept beside them.
        runCatching { det?.close() }
        runCatching { rec?.close() }
        det = null
        rec = null
        runCatching {
            val environment = env ?: OrtEnvironment.getEnvironment().also { env = it }
            val detName = if (wantFast) DET_FAST_ASSET else DET_ASSET
            val recName = if (wantFast) REC_FAST_ASSET else REC_ASSET
            det = environment.createSession(assetBytes(context, detName), options())
            rec = environment.createSession(assetBytes(context, recName), options())
            fast = wantFast
            Trace.event(context, "ocr: nano ready fast=" + wantFast + " det=" + assetSize(context, detName) + " rec=" + assetSize(context, recName))
            true
        }.getOrElse { failure ->
            Trace.event(context, "ocr: nano load failed " + failure.javaClass.simpleName + ": " + (failure.message ?: "").take(80))
            false
        }
    }

    /**
     * Four threads, not every core.
     *
     * The reading runs beside the description on the single shot now: on his eight cores the model
     * keeps four and the reader keeps four, so neither waits for the other to finish.
     */
    private fun options(): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(4)
        setInterOpNumThreads(1)
    }

    private fun assetBytes(context: Context, name: String): ByteArray =
        context.assets.open(name).use { it.readBytes() }

    private fun assetSize(context: Context, name: String): Long = runCatching {
        context.assets.openFd(name).use { it.length }
    }.getOrDefault(0L)

    /**
     * The text on this image, line by line, top to bottom. Null only when the models are not there:
     * an empty string means the models ran and found nothing to read, which is a different thing and
     * is said differently.
     */
    /** The share of rows carrying ink, on the same grayscale the engine reads. */
    fun inkCoverage(gray: ByteArray, width: Int, height: Int): Double {
        if (width <= 0 || height <= 0 || gray.isEmpty()) return 0.0
        var inked = 0
        for (y in 0 until height) {
            var dark = 0
            val row = y * width
            for (x in 0 until width) {
                if ((gray[row + x].toInt() and 0xFF) < 110) dark++
            }
            if (dark * 50 >= width) inked++
        }
        return inked.toDouble() / height
    }

    fun read(context: Context, gray: ByteArray, width: Int, height: Int): String? {
        if (!warm(context)) return null
        val started = System.currentTimeMillis()
        val upright = runCatching { readOne(context, gray, width, height) }
            .getOrElse { failure ->
                Trace.event(context, "ocr: read threw " + failure.javaClass.simpleName)
                return null
            }
        val uprightScore = wordScore(context, upright)
        val uprightLetters = arabicShare(upright)
        if (upright.length >= 4 && uprightScore >= GOOD_WORDS) {
            Trace.event(
                context,
                "ocr: nano chars=" + upright.length + " rotation=0 words=" +
                    fmt(uprightScore) + " arabic=" + fmt(uprightLetters) +
                    " ms=" + (System.currentTimeMillis() - started),
            )
            return upright
        }
        // Nothing at all upright means there is nothing to turn: the three rotations cost him
        // seconds each on a frame with no text, and his log had a 7,866 ms read that produced
        // chars=0. A blank upright read is the honest signal to stop.
        if (upright.isBlank()) {
            Trace.event(
                context,
                "ocr: skipped the rotations, nothing read upright ms=" + (System.currentTimeMillis() - started),
            )
            return null
        }
        // Length is the wrong test: an upside-down page came back with 49 characters of noise and
        // never triggered a turn. What separates a real read from noise is how much of it is Arabic
        // letters, so that is what is scored. Upside down is tried first because a page handed over
        // that way is the common case; 90 and 270 follow.
        var best = upright
        var bestScore = uprightScore
        var bestDeg = 0
        for (degrees in intArrayOf(180, 90, 270)) {
            val turned = rotate(gray, width, height, degrees)
            val text = runCatching {
                readOne(context, turned.pixels, turned.width, turned.height)
            }.getOrNull() ?: continue
            val score = wordScore(context, text)
            // The best words win, but a turned page that returns two letters is not a better read
            // than a page of real text with a few unknown names in it. A candidate has to be a
            // substantial share of what was already read.
            val substantial = text.length >= max(10, upright.length / 3)
            if (score > bestScore && substantial) {
                best = text
                bestScore = score
                bestDeg = degrees
            }
            if (bestScore >= GOOD_WORDS) break
        }
        if (bestDeg != 0) {
            Trace.event(
                context,
                "ocr: rotation=" + bestDeg + " chars=" + best.length + " words=" + fmt(bestScore) +
                    " arabic=" + fmt(arabicShare(best)) + " upright_words=" + fmt(uprightScore) +
                    " upright_chars=" + upright.length,
            )
        }
        // Two letters are not a read. He was shown «صِ» and «تَصِ» as if they were text; a short
        // answer with no real words in it is a failed read, and saying so is kinder than printing
        // noise at him.
        if (best.trim().length < MIN_READ && bestScore < MIN_WORDS) {
            Trace.event(
                context,
                "ocr: read rejected too short chars=" + best.trim().length + " words=" + fmt(bestScore),
            )
            return ""
        }
        Trace.event(
            context,
            "ocr: nano chars=" + best.length + " rotation=" + bestDeg + " words=" + fmt(bestScore) +
                " ms=" + (System.currentTimeMillis() - started),
        )
        return best
    }

    private var commonWords: Set<String>? = null

    /** The words the language actually uses, read once from the APK. */
    private fun words(context: Context): Set<String> {
        commonWords?.let { return it }
        val loaded = runCatching {
            context.assets.open(WORDS_ASSET).bufferedReader().useLines { lines ->
                lines.map { normalizeWord(it) }.filter { it.isNotEmpty() }.toHashSet()
            }
        }.getOrDefault(emptySet())
        commonWords = loaded
        return loaded
    }

    /** Letters only, no marks, and the alef forms unified: «أ» and «ا» are the same word. */
    private fun normalizeWord(word: String): String {
        val out = StringBuilder()
        for (ch in word) {
            val code = ch.code
            if (code in 0x064B..0x0652 || code == 0x0670 || code == 0x0640) continue
            out.append(
                when (ch) {
                    '\u0623', '\u0625', '\u0622' -> '\u0627'
                    '\u0649' -> '\u064A'
                    else -> ch
                },
            )
        }
        return out.toString()
    }

    /**
     * What share of the words are words.
     *
     * The Arabic-letter ratio was the wrong measure: an upside-down page came back as Arabic letters
     * in no order and scored 0.81. Real text is made of words that exist, so the list decides.
     */
    fun wordScore(context: Context, text: String): Double {
        val known = words(context)
        if (known.isEmpty()) return 0.0
        val words = text.split(' ', '\n', '\t', '.', '،', '؛', ':', '؟', '!')
            .map { normalizeWord(it.trim()) }
            .filter { it.length >= 2 }
        if (words.isEmpty()) return 0.0
        return words.count { it in known }.toDouble() / words.size
    }

    /** How many bands of ink the frame has, by its horizontal profile: a page has many, a sign one. */
    private fun textBands(gray: ByteArray, width: Int, height: Int): Int {
        if (width <= 0 || height <= 0) return 0
        val inked = BooleanArray(height)
        for (y in 0 until height) {
            var count = 0
            val row = y * width
            var x = 0
            while (x < width) {
                if ((gray[row + x].toInt() and 0xFF) < 160) count++
                x += 2
            }
            inked[y] = count > width / 200
        }
        val bands = ArrayList<IntArray>()
        var y = 0
        while (y < height) {
            if (inked[y]) {
                var z = y
                while (z < height && inked[z]) z++
                bands.add(intArrayOf(y, z))
                y = z
            } else {
                y++
            }
        }
        if (bands.isEmpty()) return 0
        val tallest = bands.maxOf { it[1] - it[0] }
        val merged = ArrayList<IntArray>()
        for (band in bands) {
            val last = merged.lastOrNull()
            if (last != null && band[0] - last[1] < 0.25 * tallest) {
                last[1] = band[1]
            } else {
                merged.add(intArrayOf(band[0], band[1]))
            }
        }
        val tallestMerged = merged.maxOf { it[1] - it[0] }
        return merged.count { it[1] - it[0] >= 0.4 * tallestMerged }
    }

    /** What share of the frame is dark: paper is a few percent, a photograph of a shop is not. */
    private fun inkShare(gray: ByteArray, width: Int, height: Int): Double {
        if (gray.isEmpty()) return 0.0
        var dark = 0
        var count = 0
        var index = 0
        val step = max(1, gray.size / 400_000)
        while (index < gray.size) {
            if ((gray[index].toInt() and 0xFF) < 160) dark++
            count++
            index += step
        }
        return if (count == 0) 0.0 else dark.toDouble() / count
    }

    /** The ink bands of a sign, each one a line: the finder is for pages, this is for the rest. */
    private fun bandBoxes(gray: ByteArray, width: Int, height: Int): List<Box> {
        val inked = BooleanArray(height)
        for (y in 0 until height) {
            var count = 0
            val row = y * width
            var x = 0
            while (x < width) {
                if ((gray[row + x].toInt() and 0xFF) < 160) count++
                x += 2
            }
            inked[y] = count > width / 200
        }
        val bands = ArrayList<IntArray>()
        var y = 0
        while (y < height) {
            if (inked[y]) {
                var z = y
                while (z < height && inked[z]) z++
                bands.add(intArrayOf(y, z))
                y = z
            } else {
                y++
            }
        }
        val out = ArrayList<Box>()
        for (band in bands) {
            if (band[1] - band[0] < 8) continue
            var left = width
            var right = -1
            for (row in band[0] until band[1]) {
                for (x in 0 until width) {
                    if ((gray[row * width + x].toInt() and 0xFF) < 160) {
                        if (x < left) left = x
                        if (x > right) right = x
                    }
                }
            }
            if (right < 0) continue
            out.add(Box(max(0, left - 4), max(0, band[0] - 4), min(width, right + 5), min(height, band[1] + 4)))
        }
        return out
    }

    /** Rows from the first inked one to the last: a cropped line fills most of its height. */
    private fun inkSpan(gray: ByteArray, width: Int, height: Int): Int {
        var first = -1
        var last = -1
        for (y in 0 until height) {
            var count = 0
            val row = y * width
            var x = 0
            while (x < width) {
                if ((gray[row + x].toInt() and 0xFF) < 160) count++
                x += 2
            }
            if (count > width / 200) {
                if (first < 0) first = y
                last = y
            }
        }
        return if (first < 0) 0 else last - first + 1
    }

    /** A frame whose median is dark is light text on a dark ground. */
    private fun isDark(gray: ByteArray): Boolean {
        if (gray.isEmpty()) return false
        val histogram = IntArray(256)
        var step = 1
        if (gray.size > 200_000) step = gray.size / 200_000
        var count = 0
        var index = 0
        while (index < gray.size) {
            histogram[gray[index].toInt() and 0xFF]++
            count++
            index += step
        }
        var seen = 0
        val half = count / 2
        for (value in 0..255) {
            seen += histogram[value]
            if (seen >= half) return value < 128
        }
        return false
    }

    private fun invert(gray: ByteArray): ByteArray {
        val out = ByteArray(gray.size)
        for (i in gray.indices) out[i] = (255 - (gray[i].toInt() and 0xFF)).toByte()
        return out
    }

    /** What share of the letters are Arabic: a secondary signal only. */
    fun arabicShare(text: String): Double {
        var arabic = 0
        var letters = 0
        for (ch in text) {
            if (!ch.isLetter()) continue
            letters++
            val code = ch.code
            if (code in 0x0600..0x06FF || code in 0x0750..0x077F || code in 0xFB50..0xFDFF || code in 0xFE70..0xFEFF) {
                arabic++
            }
        }
        return if (letters == 0) 0.0 else arabic.toDouble() / letters
    }

    private fun fmt(value: Double): String = String.format(java.util.Locale.US, "%.2f", value)

    /** Below this many characters, and this word score, a read is a failure rather than an answer. */
    private const val MIN_READ = 8
    private const val MIN_WORDS = 0.30

    /** The share of real words above which a read is accepted without turning the page. */
    private const val GOOD_WORDS = 0.50

    /** The word list inside the APK. */
    private const val WORDS_ASSET = "ar_words.txt"

    private class Turned(val pixels: ByteArray, val width: Int, val height: Int)

    /** The frame turned by a quarter, a half or three quarters, clockwise. */
    private fun rotate(gray: ByteArray, width: Int, height: Int, degrees: Int): Turned {
        if (degrees == 180) {
            val out = ByteArray(gray.size)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    out[(height - 1 - y) * width + (width - 1 - x)] = gray[y * width + x]
                }
            }
            return Turned(out, width, height)
        }
        val out = ByteArray(gray.size)
        if (degrees == 90) {
            for (y in 0 until height) {
                for (x in 0 until width) {
                    out[x * height + (height - 1 - y)] = gray[y * width + x]
                }
            }
        } else {
            for (y in 0 until height) {
                for (x in 0 until width) {
                    out[(width - 1 - x) * height + y] = gray[y * width + x]
                }
            }
        }
        return Turned(out, height, width)
    }

    /** One orientation: the whole pipeline as it was before rotation existed. */
    private fun readOne(context: Context, gray: ByteArray, width: Int, height: Int): String {
        val started = System.currentTimeMillis()
        // Light text on a dark background is the same page upside down in brightness: the model was
        // trained on dark ink on paper, so a dark frame is inverted before anything else looks at it.
        // A screenshot was returning nothing at all for exactly this reason.
        val pixels = if (isDark(gray)) invert(gray) else gray
        // A sign, a label, a single line: the reference pipeline does not send these to the line
        // finder at all. It reads the picture whole, because the finder was trained on pages and
        // splits letters that are ten times a printed line into fragments.
        val aspect = width.toFloat() / height
        val bands = textBands(pixels, width, height)
        val span = inkSpan(pixels, width, height)
        val whole = bands <= 1 && (aspect >= 4f || (aspect >= 1f && span >= 0.5f * height))
        // A sign or a label has a handful of lines at most, and the line finder was trained on
        // pages: on letters ten times a printed line it returns fragments. When the frame is not a
        // page, the ink bands themselves are the lines.
        // The band reading assumes ink on paper. A photograph of a sign has a busy background that
        // fills most of the frame with "ink", and one band then covers everything: those go to the
        // detector, which knows about cores and text masks.
        val inkFraction = inkShare(pixels, width, height)
        // Landscape or square only: a page is taller than it is wide, and its bands merge into a
        // handful when the leading is tight, which is how two book pages came back as two letters.
        val byBands = bands in 1..4 && aspect >= 1f && !whole && inkFraction < 0.35
        val boxes = if (byBands) {
            val found = bandBoxes(pixels, width, height)
            Trace.event(context, "ocr: bands as lines n=" + found.size + " bands=" + bands)
            found
        } else if (whole) {
            Trace.event(
                context,
                "ocr: whole line aspect=" + fmt(aspect.toDouble()) + " bands=" + bands +
                    " span=" + span,
            )
            listOf(Box(0, 0, width, height))
        } else {
            runCatching { boxes(context, pixels, width, height) }
                .getOrElse { failure ->
                    Trace.event(context, "ocr: detect failed " + failure.javaClass.simpleName)
                    return ""
                }
        }
        if (boxes.isEmpty()) {
            Trace.event(context, "ocr: nothing found size=" + width + "x" + height + " ms=" + (System.currentTimeMillis() - started))
            return ""
        }
        val lines = runCatching { readLines(context, pixels, width, height, boxes) }
            .getOrElse { failure ->
                Trace.event(
                    context,
                    "ocr: read failed " + failure.javaClass.simpleName + ": " +
                        (failure.message ?: "").take(80) + " boxes=" + boxes.size,
                )
                return ""
            }
        val kept = lines.filter { it.isNotBlank() }
        // The words themselves, so a letter error can be told from a segmentation error without
        // guessing. Short lines are listed one by one; a page shows its first line and its head.
        Trace.event(
            context,
            "ocr: nano lines=" + kept.size + " chars=" + kept.sumOf { it.length } +
                " size=" + width + "x" + height + " ms=" + (System.currentTimeMillis() - started),
        )
        if (kept.isNotEmpty()) {
            Trace.event(context, "ocr: text=" + kept.joinToString(" | ").take(120))
            if (kept.size <= 8) {
                kept.forEachIndexed { index, line ->
                    Trace.event(context, "ocr: line" + index + "=" + line.take(60))
                }
            }
        }
        return kept.joinToString("\n")
    }

    // ---- detection -------------------------------------------------------------------------

    private data class Box(val l: Int, val t: Int, val r: Int, val b: Int)

    private fun boxes(context: Context, gray: ByteArray, width: Int, height: Int): List<Box> {
        val session = det ?: return emptyList()
        // A wide strip is padded below to a page-like shape, so the scale stays the one the detector
        // was trained on. Everything else goes in as it is.
        var h = height
        var w = width
        var pixels = gray
        if (w > 1.4 * h) {
            val padded = ((w / 1.4).toInt()) + 1
            val out = ByteArray(w * padded)
            java.util.Arrays.fill(out, 255.toByte())
            for (y in 0 until h) System.arraycopy(gray, y * w, out, y * w, w)
            pixels = out
            h = padded
        }
        var det = runDetector(pixels, w, h, DET_H) ?: return emptyList()
        // Scale normalisation, straight from the reference pipeline: the detector was trained on
        // lines of a certain size, and a sign whose letters are ten times that comes back as
        // fragments. When the median core is far from what training saw, the detector runs again at
        // a height that brings it back. A normal page is inside the tolerance and pays nothing.
        val median = medianCoreHeight(det.core, det.oh, det.ow)
        if (median > 0.5) {
            val factor = NORM_H / median
            if (abs(ln(factor)) > ln(NORM_TOL)) {
                // Capped at twice the base: the 2048 pass cost him 5,029 ms in one frame and
                // 17.7 s of dead time in another, for a second detector run that rarely changes
                // the read. Doubling is enough to bring small print back into range.
                val next = (DET_H * factor).roundToInt().coerceIn(384, 1024)
                if (next != DET_H) {
                    val again = runDetector(pixels, w, h, next)
                    if (again != null) {
                        Trace.event(
                            context,
                            "ocr: scale normalised median=" + fmt(median) + " from=" + DET_H +
                                " to=" + next,
                        )
                        det = again
                    }
                }
            }
        }
        return grownBoxes(context, det.core, det.full, det.oh, det.ow, det.r, width, height)
    }

    private class Det(val core: FloatArray, val full: FloatArray, val oh: Int, val ow: Int, val r: Float)

    /** One detector pass at a working height, its two masks and the scale back to the frame. */
    private fun runDetector(pixels: ByteArray, w: Int, h: Int, inH: Int): Det? {
        val session = det ?: return null
        val r = inH.toFloat() / h
        val dw = max(16, (w * r).roundToInt())
        val scaled = resizeGray(pixels, w, h, dw, inH)
        val padH = inH
        val padW = dw + ((-dw) % 16)
        val input = FloatArray(padW * padH)
        java.util.Arrays.fill(input, 1f)
        for (y in 0 until padH) {
            for (x in 0 until padW) {
                val value = if (x < dw) (255 - (scaled[y * dw + x].toInt() and 0xFF)) else 255
                input[y * padW + x] = value / 255f
            }
        }
        val shape = longArrayOf(1, 1, padH.toLong(), padW.toLong())
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape)
        val result = session.run(mapOf("image" to tensor))
        tensor.close()
        val out = result[0] as OnnxTensor
        val dims = out.info.shape
        val ch = dims[1].toInt()
        val oh = dims[2].toInt()
        val ow = dims[3].toInt()
        val logits = FloatArray(ch * oh * ow)
        out.floatBuffer.get(logits)
        result.close()
        if (ch < 2) return null
        val core = FloatArray(oh * ow)
        val full = FloatArray(oh * ow)
        for (i in 0 until oh * ow) {
            core[i] = sigmoid(logits[i])
            full[i] = sigmoid(logits[oh * ow + i])
        }
        return Det(core, full, oh, ow, r)
    }

    /** The median height of the wide cores: the number the normalisation is measured against. */
    private fun medianCoreHeight(core: FloatArray, oh: Int, ow: Int): Double {
        val seen = BooleanArray(oh * ow)
        val stack = IntArray(oh * ow)
        val heights = ArrayList<Int>()
        for (start in 0 until oh * ow) {
            if (seen[start] || core[start] <= CORE_THR) continue
            var sp = 0
            stack[sp++] = start
            seen[start] = true
            var top = oh
            var bottom = -1
            var left = ow
            var right = -1
            while (sp > 0) {
                val index = stack[--sp]
                val x = index % ow
                val y = index / ow
                if (y < top) top = y
                if (y > bottom) bottom = y
                if (x < left) left = x
                if (x > right) right = x
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = x + dx
                        val ny = y + dy
                        if (nx < 0 || ny < 0 || nx >= ow || ny >= oh) continue
                        val n = ny * ow + nx
                        if (!seen[n] && core[n] > CORE_THR) {
                            seen[n] = true
                            stack[sp++] = n
                        }
                    }
                }
            }
            val bw = right - left + 1
            val bh = bottom - top + 1
            if (bw > 4 * bh) heights.add(bh)
        }
        if (heights.isEmpty()) return 0.0
        return heights.sorted()[heights.size / 2].toDouble()
    }

    private fun sigmoid(x: Float): Float = (1.0 / (1.0 + Math.exp(-x.toDouble()))).toFloat()

    /**
     * Cores, their mean probability, then every ink pixel joining its nearest core. This is the
     * model's own post-processing: a core is the middle of a line, so the pixels above and below it
     * belong to that line and not to its neighbour.
     */
    private fun grownBoxes(
        context: Context,
        core: FloatArray,
        full: FloatArray,
        oh: Int,
        ow: Int,
        r: Float,
        width: Int,
        height: Int,
    ): List<Box> {
        val labels = IntArray(oh * ow)
        var next = 0
        val stack = IntArray(oh * ow)
        val areas = ArrayList<Int>()
        val sums = ArrayList<Double>()
        val stats = ArrayList<IntArray>() // l,t,r,b
        for (start in 0 until oh * ow) {
            if (labels[start] != 0 || core[start] <= CORE_THR) continue
            next++
            var top = oh
            var bottom = -1
            var left = ow
            var right = -1
            var area = 0
            var sum = 0.0
            var sp = 0
            stack[sp++] = start
            labels[start] = next
            while (sp > 0) {
                val index = stack[--sp]
                val x = index % ow
                val y = index / ow
                area++
                sum += core[index]
                if (y < top) top = y
                if (y > bottom) bottom = y
                if (x < left) left = x
                if (x > right) right = x
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = x + dx
                        val ny = y + dy
                        if (nx < 0 || ny < 0 || nx >= ow || ny >= oh) continue
                        val n = ny * ow + nx
                        if (labels[n] == 0 && core[n] > CORE_THR) {
                            labels[n] = next
                            stack[sp++] = n
                        }
                    }
                }
            }
            areas.add(area)
            sums.add(sum)
            stats.add(intArrayOf(left, top, right, bottom))
        }
        if (next == 0) return emptyList()
        // The median height of the wide cores, the same reference the model uses.
        val heights = ArrayList<Int>()
        for (i in 0 until next) {
            val s = stats[i]
            val bw = s[2] - s[0] + 1
            val bh = s[3] - s[1] + 1
            if (bw > 4 * bh) heights.add(bh)
        }
        val median = if (heights.isEmpty()) 0.0 else heights.sorted()[heights.size / 2].toDouble()
        for (i in 0 until next) {
            val mean = sums[i] / max(1, areas[i])
            val s = stats[i]
            val bh = s[3] - s[1] + 1
            if (mean < CORE_CONF || (median > 0 && bh < MIN_H_RATIO * median)) {
                val label = i + 1
                for (p in labels.indices) if (labels[p] == label) labels[p] = 0
            }
        }
        // Nearest core for every pixel: a breadth-first walk out from all cores at once, inside the
        // line mask and no further than the model allows.
        val owner = IntArray(oh * ow)
        System.arraycopy(labels, 0, owner, 0, labels.size)
        val dist = IntArray(oh * ow) { if (labels[it] != 0) 0 else Int.MAX_VALUE }
        val queue = IntArray(oh * ow)
        var head = 0
        var tail = 0
        for (i in 0 until oh * ow) if (labels[i] != 0) queue[tail++] = i
        while (head < tail) {
            val index = queue[head++]
            val x = index % ow
            val y = index / ow
            val d = dist[index]
            if (d >= GROW_LIMIT) continue
            for (dy in -1..1) {
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= ow || ny >= oh) continue
                    val n = ny * ow + nx
                    if (full[n] <= FULL_THR && owner[n] == 0) continue
                    if (dist[n] <= d + 1) continue
                    dist[n] = d + 1
                    owner[n] = owner[index]
                    queue[tail++] = n
                }
            }
        }
        // Bounding box of each grown region, with the model's own reach limit around its core.
        val bounds = HashMap<Int, IntArray>()
        for (index in 0 until oh * ow) {
            val label = owner[index]
            if (label == 0) continue
            val s = stats[label - 1]
            val x = index % ow
            val y = index / ow
            val coreH = s[3] - s[1] + 1
            val margin = (REACH * coreH).roundToInt()
            if (y < s[1] - margin || y >= s[3] + margin) continue
            if (x < s[0] - 2 * coreH || x >= s[2] + 2 * coreH) continue
            val box = bounds.getOrPut(label) { intArrayOf(ow, oh, -1, -1) }
            if (x < box[0]) box[0] = x
            if (y < box[1]) box[1] = y
            if (x > box[2]) box[2] = x
            if (y > box[3]) box[3] = y
        }
        val scale = 2f / r
        val boxes = ArrayList<Box>()
        for ((_, box) in bounds) {
            val l = (box[0] * scale).toInt().coerceIn(0, width)
            val t = (box[1] * scale).toInt().coerceIn(0, height)
            val rr = ((box[2] + 1) * scale).toInt().coerceIn(0, width)
            val bb = ((box[3] + 1) * scale).toInt().coerceIn(0, height)
            if (rr - l < 6 || bb - t < 6) continue
            boxes.add(Box(l, t, rr, bb))
        }
        Trace.event(context, "ocr: cores=" + next + " boxes=" + boxes.size)
        return orderTopDown(boxes)
    }

    /** Reading order for the app's use: top to bottom, right to left inside a line. */
    private fun orderTopDown(boxes: List<Box>): List<Box> {
        val sorted = boxes.sortedBy { (it.t + it.b) / 2 }
        val rows = ArrayList<MutableList<Box>>()
        for (box in sorted) {
            val row = rows.lastOrNull()
            if (row != null) {
                val top = row.minOf { it.t }
                val bottom = row.maxOf { it.b }
                val overlap = min(bottom, box.b) - max(top, box.t)
                if (overlap > 0.5 * min(bottom - top, box.b - box.t)) {
                    row.add(box)
                    continue
                }
            }
            rows.add(mutableListOf(box))
        }
        return rows.flatMap { row -> row.sortedByDescending { it.l } }
    }

    // ---- recognition -----------------------------------------------------------------------

    private fun readLines(
        context: Context,
        gray: ByteArray,
        width: Int,
        height: Int,
        boxes: List<Box>,
    ): List<String> {
        val session = rec ?: return emptyList()
        val crops = ArrayList<ByteArray>()
        val cropW = ArrayList<Int>()
        val cropH = ArrayList<Int>()
        for (box in boxes) {
            val l = box.l.coerceIn(0, width - 1)
            val r = box.r.coerceIn(l + 1, width)
            val t = box.t.coerceIn(0, height - 1)
            val b = box.b.coerceIn(t + 1, height)
            val cw = r - l
            val chh = b - t
            val crop = ByteArray(cw * chh)
            for (y in 0 until chh) {
                val from = (t + y) * width + l
                if (from < 0 || from + cw > gray.size) continue
                System.arraycopy(gray, from, crop, y * cw, cw)
            }
            // The recogniser was trained on lines of one height, so every crop is brought to it.
            val w32 = max(8, (cw * REC_H.toFloat() / chh).roundToInt())
            val scaled = resizeGray(crop, cw, chh, w32, REC_H)
            // Trimming returns a SHORTER image, and the batch below is built for a fixed height.
            // Feeding the short one in read past its end on any page with real margins, which is
            // why it crashed on text and not on empty frames. Trim, then bring it back to REC_H.
            val tight = trimRows(scaled, w32, REC_H)
            val tightH = if (w32 > 0) tight.size / w32 else REC_H
            val line = if (tightH == REC_H || tightH < 1) tight
            else resizeGray(tight, w32, tightH, w32, REC_H)
            crops.add(line)
            cropW.add(w32)
            cropH.add(REC_H)
        }
        if (crops.isEmpty()) return emptyList()
        val batchW = ((crops.maxOf { it.size / REC_H } + 3) / 4) * 4
        val n = crops.size
        val data = FloatArray(n * REC_H * batchW)
        for (k in 0 until n) {
            val cw = cropW[k]
            val base = k * REC_H * batchW
            for (y in 0 until REC_H) {
                for (x in 0 until batchW) {
                    val value = if (x < cw) 255 - (crops[k][y * cw + x].toInt() and 0xFF) else 0
                    data[base + y * batchW + x] = value / 255f
                }
            }
        }
        val tensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(data),
            longArrayOf(n.toLong(), 1, REC_H.toLong(), batchW.toLong()),
        )
        val result = session.run(mapOf("lines" to tensor))
        tensor.close()
        val out = result[0] as OnnxTensor
        val dims = out.info.shape
        val steps = dims[1].toInt()
        val vocab = dims[2].toInt()
        val logits = FloatArray(n * steps * vocab)
        out.floatBuffer.get(logits)
        result.close()
        val texts = ArrayList<String>(n)
        for (k in 0 until n) {
            val frames = cropW[k] / 2
            val ids = ArrayList<Int>()
            var last = -1
            val base = k * steps * vocab
            for (f in 0 until min(frames, steps)) {
                var best = 0
                var bestValue = Float.NEGATIVE_INFINITY
                for (v in 0 until vocab) {
                    val value = logits[base + f * vocab + v]
                    if (value > bestValue) {
                        bestValue = value
                        best = v
                    }
                }
                if (best != 0 && best != last) ids.add(best)
                last = best
            }
            texts.add(decode(ids))
        }
        return texts
    }

    /**
     * The line as it reads.
     *
     * The model is given the line flipped, so the ids arrive in the order of the flipped image: the
     * whole sequence is turned round, and then every run of digits or Latin is turned round once more,
     * because those read left to right in the original too.
     */
    fun decode(ids: List<Int>): String {
        if (ids.isEmpty()) return ""
        val reversed = ids.reversed()
        val out = StringBuilder()
        var i = 0
        while (i < reversed.size) {
            val id = reversed[i]
            val ltr = id in 0 until OcrCharset.LTR.size && OcrCharset.LTR[id]
            if (ltr) {
                var j = i
                while (j < reversed.size && reversed[j] in 0 until OcrCharset.LTR.size && OcrCharset.LTR[reversed[j]]) j++
                for (k in j - 1 downTo i) out.append(OcrCharset.TEXT[reversed[k]])
                i = j
            } else {
                out.append(OcrCharset.TEXT[id])
                i++
            }
        }
        return out.toString().trim()
    }

    // ---- pixels ----------------------------------------------------------------------------

    /** Area-averaged grayscale resize: the same shape the reference pipeline uses. */
    fun resizeGray(src: ByteArray, sw: Int, sh: Int, dw: Int, dh: Int): ByteArray {
        if (sw == dw && sh == dh) return src.copyOf()
        val out = ByteArray(dw * dh)
        for (y in 0 until dh) {
            val sy0 = y * sh / dh
            val sy1 = max(sy0 + 1, (y + 1) * sh / dh)
            for (x in 0 until dw) {
                val sx0 = x * sw / dw
                val sx1 = max(sx0 + 1, (x + 1) * sw / dw)
                var sum = 0
                var count = 0
                for (sy in sy0 until min(sy1, sh)) {
                    val row = sy * sw
                    for (sx in sx0 until min(sx1, sw)) {
                        sum += src[row + sx].toInt() and 0xFF
                        count++
                    }
                }
                out[y * dw + x] = (if (count == 0) 255 else sum / count).toByte()
            }
        }
        return out
    }

    /** Rows above and below the ink are cut off: a line fills its box, a page does not. */
    private fun trimRows(line: ByteArray, w: Int, h: Int): ByteArray {
        var top = -1
        var bottom = -1
        for (y in 0 until h) {
            var ink = 0
            for (x in 0 until w) if ((line[y * w + x].toInt() and 0xFF) < 160) ink++
            if (ink >= 1) {
                if (top < 0) top = y
                bottom = y
            }
        }
        if (top < 0 || bottom <= top) return line
        if (top == 0 && bottom == h - 1) return line
        val out = ByteArray(w * (bottom - top + 1))
        System.arraycopy(line, top * w, out, 0, out.size)
        return out
    }

    /** The line images the recogniser sees, for the trace: cheap to describe, never spoken. */
    fun summary(context: Context): String = "nano det=" + (det != null) + " rec=" + (rec != null)
}
