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

    /** The picture is enlarged to this longest edge before the engine sees it: small text is its enemy. */
    const val MAX_EDGE = 2000

    /** Sauvola's window and k, as measured on a printed page. */
    const val SAUVOLA_WINDOW = 25
    const val SAUVOLA_K = 0.2

    /** A tilt below this is not worth a rotation. */
    const val MIN_ANGLE = 0.4
    const val MAX_ANGLE = 7.0
    const val ANGLE_STEP = 0.5

    /** The two Arabic models he can choose between: the accurate one, and the fast one. */
    const val BEST = "best"
    const val FAST = "fast"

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
    private var engine: TessBaseAPI? = null
    private var engineLang: String? = null
    private var engineFailed = false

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
    fun lang(context: Context): String = if (quality(context) == FAST) "ara_fast" else "ara"

    /** What the frame says, or null when the engine is not usable on this phone. */
    fun read(context: Context, jpeg: ByteArray): Read? {
        val started = System.currentTimeMillis()
        val api = engine(context) ?: return null
        val bitmap = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull() ?: return null
        val prepared = prepare(bitmap)
        if (prepared.bitmap !== bitmap) bitmap.recycle()
        val raw = runCatching {
            synchronized(lock) {
                // A wide, short picture is one line; a page is a block of text with its own layout.
                val psm = if (prepared.height * 2 < prepared.width) {
                    TessBaseAPI.PageSegMode.PSM_SINGLE_LINE
                } else {
                    TessBaseAPI.PageSegMode.PSM_AUTO
                }
                runCatching { api.setPageSegMode(psm) }
                api.setImage(prepared.bitmap)
                OcrBridge.text(api) ?: ""
            }
        }.getOrElse { failure ->
            Trace.event(context, "ocr: read failed " + failure.javaClass.simpleName)
            prepared.bitmap.recycle()
            return null
        }
        val coverage = runCatching { coverage(api, prepared.width, prepared.height) }.getOrDefault(0.0)
        val confidence = runCatching { api.meanConfidence() }.getOrDefault(0)
        val words = runCatching {
            val found = api.words
            val size = found?.size() ?: 0
            found?.recycle()
            size
        }.getOrDefault(0)
        prepared.bitmap.recycle()
        val text = assemble(raw)
        val read = Read(
            text = text,
            chars = text.length,
            ms = System.currentTimeMillis() - started,
            coverage = coverage,
            confidence = confidence,
            words = words,
            width = prepared.width,
            height = prepared.height,
            angle = prepared.angle,
            prepareMs = prepared.ms,
        )
        Trace.event(
            context,
            "ocr: read chars=" + read.chars + " words=" + read.words + " conf=" + read.confidence +
                " size=" + read.width + "x" + read.height + " angle=" +
                String.format(java.util.Locale.US, "%.2f", read.angle) +
                " prepMs=" + read.prepareMs + " totalMs=" + read.ms,
        )
        return read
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

    /** A picture ready for the engine: enlarged, flat and straight, with what was done to it. */
    private data class Prepared(
        val bitmap: Bitmap,
        val angle: Double,
        val width: Int,
        val height: Int,
        val ms: Long,
    )

    /**
     * The picture, before the engine sees it.
     *
     * Measured on a printed page in three conditions (good light, a shadow across the paper, and a
     * page tilted four degrees), character error against a known text:
     *
     *   good light   1.7% -> 1.7%      shadow   100% -> 1.7%      tilted   4.6% -> 1.9%
     *
     * The shadow case is the one that matters: with plain greyscale the engine returned nothing at
     * all, because a global threshold cuts a gradient page in half. Sauvola reads it locally, and
     * the deskew gives back the tilted page.
     */
    private fun prepare(source: Bitmap): Prepared {
        val started = System.currentTimeMillis()
        val scale = MAX_EDGE.toFloat() / maxOf(source.width, source.height)
        val scaled = if (scale > 1.02f) {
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
        if (w < 8 || h < 8) return Prepared(scaled, 0.0, w, h, System.currentTimeMillis() - started)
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
        val binary = sauvola(gray, w, h, SAUVOLA_WINDOW, SAUVOLA_K)
        val angle = deskewAngle(binary, w, h)
        val turned = if (kotlin.math.abs(angle) >= MIN_ANGLE) rotate(binary, w, h, angle) else null
        val outW = turned?.second ?: w
        val outH = turned?.third ?: h
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val argb = IntArray(outW * outH)
        for (index in argb.indices) {
            val ink = if (turned != null) (turned.first[index].toInt() and 0xFF) else (binary[index].toInt() and 0xFF)
            argb[index] = if (ink == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        out.setPixels(argb, 0, outW, 0, 0, outW, outH)
        return Prepared(out, angle, outW, outH, System.currentTimeMillis() - started)
    }

    /**
     * Sauvola: a threshold per pixel from the mean and spread of its own neighbourhood.
     *
     * Two running sums instead of an integral image, so a two-thousand-pixel page costs a few
     * megabytes and not ninety. Pure Kotlin on purpose: it is the part that must be right, and it
     * can be tested without a phone.
     */
    fun sauvola(gray: ByteArray, w: Int, h: Int, window: Int, k: Double): ByteArray {
        val out = ByteArray(w * h)
        val half = window / 2
        val count = (window * window).toFloat()
        val columnSum = FloatArray(w)
        val columnSquare = FloatArray(w)
        fun add(y: Int, sign: Float) {
            val row = y.coerceIn(0, h - 1) * w
            for (x in 0 until w) {
                val value = (gray[row + x].toInt() and 0xFF).toFloat()
                columnSum[x] += sign * value
                columnSquare[x] += sign * value * value
            }
        }
        for (dy in -half..half) add(dy, 1f)
        for (y in 0 until h) {
            if (y > 0) {
                add(y + half, 1f)
                add(y - half - 1, -1f)
            }
            var sum = 0f
            var square = 0f
            // The window is as wide as it is tall: half on each side, clamped at the edge. Starting
            // from only the right half made the mean half of what it should be, and the ink in a
            // shadow stayed white.
            for (offset in -half..half) {
                val column = offset.coerceIn(0, w - 1)
                sum += columnSum[column]
                square += columnSquare[column]
            }
            for (x in 0 until w) {
                if (x > 0) {
                    val addColumn = (x + half).coerceAtMost(w - 1)
                    val dropColumn = (x - half - 1).coerceAtLeast(0)
                    sum += columnSum[addColumn] - columnSum[dropColumn]
                    square += columnSquare[addColumn] - columnSquare[dropColumn]
                }
                val mean = sum / count
                val variance = (square / count - mean * mean).coerceAtLeast(0f)
                val std = kotlin.math.sqrt(variance)
                val threshold = mean * (1.0 + k * (std / 128.0 - 1.0))
                val value = (gray[y * w + x].toInt() and 0xFF)
                out[y * w + x] = if (value > threshold) 0xFF.toByte() else 0x00
            }
        }
        return out
    }

    /**
     * The tilt of the page, from the rows themselves.
     *
     * Every ink pixel is pushed into the row it would land on if the page were sheared by a given
     * angle. The angle whose rows are sharpest (largest variance) is the angle the text really has:
     * a line of writing makes one heavy row, and a tilted line smears across several.
     */
    fun deskewAngle(ink: ByteArray, w: Int, h: Int): Double {
        val step = if (w * h > 2_000_000) 2 else 1
        var best = 0.0
        var bestScore = -1.0
        var angle = -MAX_ANGLE
        val bins = IntArray(h * 3)
        while (angle <= MAX_ANGLE + 1e-9) {
            val tan = kotlin.math.tan(Math.toRadians(angle))
            java.util.Arrays.fill(bins, 0)
            var y = 0
            while (y < h) {
                val row = y * w
                var x = 0
                while (x < w) {
                    if ((ink[row + x].toInt() and 0xFF) == 0) {
                        val shifted = y - (x * tan).toInt() + h
                        if (shifted in bins.indices) bins[shifted]++
                    }
                    x += step
                }
                y += step
            }
            var sum = 0.0
            var squares = 0.0
            for (value in bins) {
                sum += value
                squares += value.toDouble() * value
            }
            val n = bins.size.toDouble()
            val mean = sum / n
            val variance = squares / n - mean * mean
            if (variance > bestScore) {
                bestScore = variance
                best = angle
            }
            angle += ANGLE_STEP
        }
        return best
    }

    /** The binary picture, turned by the angle that straightens it: bitmap, width, height. */
    private fun rotate(binary: ByteArray, w: Int, h: Int, angle: Double): Triple<ByteArray, Int, Int> {
        val radians = Math.toRadians(-angle)
        val cos = kotlin.math.cos(radians)
        val sin = kotlin.math.sin(radians)
        val out = ByteArray(w * h) { 0xFF.toByte() }
        val cx = w / 2.0
        val cy = h / 2.0
        for (y in 0 until h) {
            val dy = y - cy
            for (x in 0 until w) {
                val dx = x - cx
                val sx = (cos * dx + sin * dy + cx).toInt()
                val sy = (-sin * dx + cos * dy + cy).toInt()
                if (sx in 0 until w && sy in 0 until h) {
                    out[y * w + x] = binary[sy * w + sx]
                }
            }
        }
        return Triple(out, w, h)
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
