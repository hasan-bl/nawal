package com.basira.phone

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.sqrt

/**
 * What the camera can say about a page before it is photographed.
 *
 * He cannot see the frame, so the phone has to look at it for him and say one short thing: closer,
 * hold still, too dark, straighten it. Everything here runs on the brightness plane the camera
 * already gives us, with no decoding and no library, so it can run several times a second beside the
 * camera without heating the phone.
 *
 * Every number in [Limits] is a starting point to be calibrated on his pages, not a law. They live
 * in one place so one edit moves all of them.
 */
object Guide {

    object Limits {
        /** Below this the page is a grey smudge in a dark room. */
        const val DARK_MEAN = 60.0

        /** Above this the page is washed out, and a photo of a screen reflects the ceiling. */
        const val BRIGHT_MEAN = 215.0

        /** Spread of brightness: a flat frame is a blank wall or a page out of focus. */
        const val MIN_SPREAD = 25.0

        /** How much of the frame the page should fill. */
        const val MIN_PAGE = 0.35
        const val MAX_PAGE = 0.97

        /** A page more crooked than this reads badly. */
        const val MAX_TILT = 5.0

        /** Mean change between two frames, 0..255: above this the hand is moving. */
        const val MAX_SHAKE = 6.0

        /** A pixel this bright is page rather than table. */
        const val PAGE_LEVEL = 150

        /** The state must hold this many frames before it is spoken. */
        const val STABLE_FRAMES = 3

        /** At least this long between two spoken lines. */
        const val LINE_GAP_MS = 2_500L

        /** The same line is not repeated before this. */
        const val REPEAT_GAP_MS = 5_000L

        /** A capture attempt says at most this much. */
        const val MAX_LINES = 6

        /** After "تمام" the voice stops, so the shutter is not spoken over. */
        const val GOOD_SILENCE_MS = 1_200L

        /** "Good" must hold this long before the shutter goes by itself. */
        const val SETTLE_MS = 500L

        /** How much of one border must be paper for the page to be cut off by it. */
        const val CUT_EDGE = 0.75

        /** Paper, for the border test: brighter than a table, so a bright desk is not a page. */
        const val CUT_LEVEL = 180

        /** A cut is believed only after this many frames agree. */
        const val CUT_FRAMES = 2

        /** Frames and time after which the shutter goes even if no state was ever good. */
        const val SOFT_FRAMES = 3
        const val SOFT_SHOOT_MS = 6_000L

        /** How far off centre the page may sit before the guide says to move the phone. */
        const val MAX_OFFSET = 0.22

        /** No good page in this long: say so once and stop looking. */
        const val GIVE_UP_MS = 20_000L

        const val SHOTS = 3
        const val SHOT_GAP_MS = 700L
    }

    enum class State { DARK, BRIGHT, FLAT, FAR, CLOSE, TILTED, SHAKY, GOOD, CUT, LEFT, RIGHT }

    /** What one frame says about itself. Brightness is 0..255, tilt in degrees, shake in levels. */
    data class Reading(
        val mean: Double,
        val spread: Double,
        val page: Double,
        val tilt: Double,
        val shake: Double,
        val sharp: Double,
        /** Where the page sits across the frame: -1 hard left, 0 centre, +1 hard right. */
        val offset: Double = 0.0,
        /** True when the page runs into the edge of the frame, so part of it is cut off. */
        val cut: Boolean = false,
    )

    fun state(reading: Reading): State = when {
        reading.mean < Limits.DARK_MEAN -> State.DARK
        reading.mean > Limits.BRIGHT_MEAN -> State.BRIGHT
        reading.spread < Limits.MIN_SPREAD -> State.FLAT
        reading.cut -> State.CUT
        reading.offset < -Limits.MAX_OFFSET -> State.LEFT
        reading.offset > Limits.MAX_OFFSET -> State.RIGHT
        reading.page < Limits.MIN_PAGE -> State.FAR
        reading.page > Limits.MAX_PAGE -> State.CLOSE
        abs(reading.tilt) > Limits.MAX_TILT -> State.TILTED
        reading.shake > Limits.MAX_SHAKE -> State.SHAKY
        else -> State.GOOD
    }

    /** One short line in his own dialect, or nothing at all. */
    fun phrase(state: State): String? = when (state) {
        State.CUT -> "الصفحة مو كاملة، بعّد شوي"
        State.LEFT -> "حرّك الهاتف لليمين شوي"
        State.RIGHT -> "حرّك الهاتف لليسار شوي"
        State.DARK -> "الضو قليل، قرّب من الضو"
        State.BRIGHT -> "في ضو قوي، ميل الهاتف شوي"
        State.FLAT -> "الصفحة مو واضحة، قرّب شوي"
        State.FAR -> "قرّب شوي"
        State.CLOSE -> "بعّد شوي"
        State.TILTED -> "ميّل الهاتف شوي لترجع مستقيمة"
        State.SHAKY -> "ثبّت إيدك"
        State.GOOD -> "تمام، عم آخذ الصورة"
    }

    /**
     * The measures of one frame.
     *
     * [y] is the brightness plane as the camera gives it, already grey: no decode, no copy of the
     * colour planes. [previous] is the last thumbnail, for the shake measure, and is returned with
     * this frame's so the caller can pass it back next time.
     */
    fun measure(
        y: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        previous: ByteArray?,
    ): Pair<Reading, ByteArray> {
        var sum = 0.0
        var square = 0.0
        var count = 0
        var page = 0
        var left = width
        var right = -1
        var top = height
        var bottom = -1
        // The edge strips, counted as they are scanned: how much of each border is page-bright.
        val stripRows = maxOf(2, height / 24)
        val stripColumns = maxOf(2, width / 24)
        var topEdgeBright = 0
        var topEdgeSamples = 0
        var bottomEdgeBright = 0
        var bottomEdgeSamples = 0
        var leftEdgeBright = 0
        var leftEdgeSamples = 0
        var rightEdgeBright = 0
        var rightEdgeSamples = 0
        // Every other pixel: a quarter of the work, the same answer for a page-sized question.
        var row = 0
        while (row < height) {
            val base = row * rowStride
            var column = 0
            while (column < width) {
                val value = (y[base + column * pixelStride].toInt() and 0xFF).toDouble()
                sum += value
                square += value * value
                count++
                val bright = value >= Limits.PAGE_LEVEL
                val paper = value >= Limits.CUT_LEVEL
                if (bright) {
                    page++
                    if (column < left) left = column
                    if (column > right) right = column
                    if (row < top) top = row
                    if (row > bottom) bottom = row
                }
                if (row < stripRows) {
                    topEdgeSamples++
                    if (paper) topEdgeBright++
                }
                if (row >= height - stripRows) {
                    bottomEdgeSamples++
                    if (paper) bottomEdgeBright++
                }
                if (column < stripColumns) {
                    leftEdgeSamples++
                    if (paper) leftEdgeBright++
                }
                if (column >= width - stripColumns) {
                    rightEdgeSamples++
                    if (paper) rightEdgeBright++
                }
                column += 2
            }
            row += 2
        }
        val mean = if (count == 0) 0.0 else sum / count
        val spread = if (count == 0) 0.0 else sqrt((square / count - mean * mean).coerceAtLeast(0.0))
        val pageFraction = if (count == 0) 0.0 else page.toDouble() / count

        // Tilt from the page's own left edge: how far it shifts between the top and the bottom.
        var tilt = 0.0
        if (right > left && bottom - top > 8) {
            val topEdge = top + (bottom - top) / 10
            val bottomEdge = bottom - (bottom - top) / 10
            val topX = edgeAt(y, width, rowStride, pixelStride, topEdge)
            val bottomX = edgeAt(y, width, rowStride, pixelStride, bottomEdge)
            if (topX != null && bottomX != null) {
                tilt = atan((bottomX - topX).toDouble() / (bottomEdge - topEdge).toDouble()) * 180.0 / Math.PI
            }
        }

        // Shake: the same small grid as last time, and how much it moved.
        val thumb = thumbnail(y, width, height, rowStride, pixelStride)
        var shake = 0.0
        if (previous != null && previous.size == thumb.size) {
            var moved = 0
            for (i in thumb.indices) {
                moved += abs((thumb[i].toInt() and 0xFF) - (previous[i].toInt() and 0xFF))
            }
            shake = moved.toDouble() / thumb.size
        }

        // Where the page sits, and whether it is cut off by the frame. Both come from the same
        // box the page measure already found: no extra pass, no new model.
        val offset = if (right > left && width > 1) {
            (((left + right) / 2.0) - (width / 2.0)) / (width / 2.0)
        } else 0.0
        // A page is cut off when the paper itself runs off the edge: a real run of page-bright
        // pixels along that whole border, on a frame that is mostly page. The first version tested
        // the box around every bright pixel, so a bright desk, a window or a shadow at the border
        // made the box the whole frame and the state was `cut` on every single frame.
        fun share(bright: Int, samples: Int): Double = if (samples == 0) 0.0 else bright.toDouble() / samples
        val cut = pageFraction >= Limits.MIN_PAGE &&
            (
                share(topEdgeBright, topEdgeSamples) >= Limits.CUT_EDGE ||
                    share(bottomEdgeBright, bottomEdgeSamples) >= Limits.CUT_EDGE ||
                    share(leftEdgeBright, leftEdgeSamples) >= Limits.CUT_EDGE ||
                    share(rightEdgeBright, rightEdgeSamples) >= Limits.CUT_EDGE
                )
        return Reading(
            mean, spread, pageFraction, tilt, shake,
            sharpness(y, width, height, rowStride, pixelStride), offset, cut,
        ) to thumb
    }

    /** The same measures from a photograph: decoded small, then read like a frame. */
    fun measureJpeg(jpeg: ByteArray): Reading? = runCatching {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 640) sample *= 2
        val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return null
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        bitmap.recycle()
        val grey = ByteArray(width * height)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            grey[i] = ((r * 299 + g * 587 + b * 114) / 1000).toByte()
        }
        measure(grey, width, height, width, 1, null).first
    }.getOrNull()

    /** The left edge of the page on one row, or null when the row carries no page at all. */
    private fun edgeAt(y: ByteArray, width: Int, rowStride: Int, pixelStride: Int, row: Int): Int? {
        if (row < 0) return null
        val base = row * rowStride
        var column = 0
        while (column < width) {
            if ((y[base + column * pixelStride].toInt() and 0xFF) >= Limits.PAGE_LEVEL) return column
            column++
        }
        return null
    }

    private fun thumbnail(y: ByteArray, width: Int, height: Int, rowStride: Int, pixelStride: Int): ByteArray {
        val columns = 40
        val rows = 30
        val out = ByteArray(columns * rows)
        for (r in 0 until rows) {
            val sourceRow = (r * height / rows).coerceIn(0, height - 1)
            val base = sourceRow * rowStride
            for (c in 0 until columns) {
                val sourceColumn = (c * width / columns).coerceIn(0, width - 1)
                out[r * columns + c] = y[base + sourceColumn * pixelStride]
            }
        }
        return out
    }

    /** Variance of the laplacian over the middle of the frame: the usual cheap focus measure. */
    private fun sharpness(y: ByteArray, width: Int, height: Int, rowStride: Int, pixelStride: Int): Double {
        val left = width / 4
        val right = width - width / 4
        val top = height / 4
        val bottom = height - height / 4
        var sum = 0.0
        var square = 0.0
        var count = 0
        var row = top + 1
        while (row < bottom - 1) {
            val base = row * rowStride
            var column = left + 1
            while (column < right - 1) {
                val centre = (y[base + column * pixelStride].toInt() and 0xFF).toDouble()
                val above = (y[base - rowStride + column * pixelStride].toInt() and 0xFF).toDouble()
                val below = (y[base + rowStride + column * pixelStride].toInt() and 0xFF).toDouble()
                val before = (y[base + (column - 1) * pixelStride].toInt() and 0xFF).toDouble()
                val after = (y[base + (column + 1) * pixelStride].toInt() and 0xFF).toDouble()
                val lap = above + below + before + after - 4 * centre
                sum += lap
                square += lap * lap
                count++
                column += 2
            }
            row += 2
        }
        if (count == 0) return 0.0
        val mean = sum / count
        return (square / count - mean * mean).coerceAtLeast(0.0)
    }


    /**
     * The voice beside the camera: one short line at a time, and quiet when it matters.
     *
     * He is listening to the phone, not watching it, so the phone must not become a voice that
     * talks over itself. Three frames must agree before a state is worth saying, two lines never
     * come closer than two and a half seconds, the same line waits five, six lines end the attempt,
     * and after "تمام" there is silence so the shutter is not spoken over.
     */
    class Talker {
        private var lastAt = 0L
        private var lastPhrase = ""
        private var lastPhraseAt = 0L
        private var lines = 0

        fun reset() {
            lastAt = 0L
            lastPhrase = ""
            lastPhraseAt = 0L
            lines = 0
        }

        /** The line to say now, or null to stay quiet. "تمام" is the caller's to say, once. */
        fun next(state: State, now: Long): String? {
            if (state == State.GOOD) return null
            val phrase = phrase(state) ?: return null
            if (lines >= Limits.MAX_LINES) return null
            if (lastAt != 0L && now - lastAt < Limits.LINE_GAP_MS) return null
            // The same sentence never comes twice in a row: his 2.11.68 log had one 25-character
            // line four times in twenty seconds, which he heard as the phone repeating itself.
            if (phrase == lastPhrase) return null
            lastAt = now
            lastPhrase = phrase
            lastPhraseAt = now
            lines++
            return phrase
        }
    }

    /** The measures of one frame as one line: the numbers the last log could not show. */
    fun line(state: State, frames: Int, reading: Reading): String = "guide: state=" +
        state.name.lowercase() + " frames=" + frames +
        " mean=" + whole(reading.mean) + " spread=" + whole(reading.spread) +
        " page=" + two(reading.page) + " tilt=" + one(reading.tilt) +
        " sharp=" + whole(reading.sharp) + " shake=" + one(reading.shake) +
        " offset=" + two(reading.offset) + " cut=" + reading.cut

    private fun whole(value: Double): String = String.format(java.util.Locale.US, "%.0f", value)
    private fun one(value: Double): String = String.format(java.util.Locale.US, "%.1f", value)
    private fun two(value: Double): String = String.format(java.util.Locale.US, "%.2f", value)

    /** Whether a photograph is worth reading at all: the gates, before any ranking. */
    fun passes(reading: Reading): Boolean =
        reading.mean >= Limits.DARK_MEAN &&
            reading.mean <= Limits.BRIGHT_MEAN &&
            reading.spread >= Limits.MIN_SPREAD &&
            reading.page >= Limits.MIN_PAGE

    /** Why a photograph was turned away, for the log; null when it passes. */
    fun gate(reading: Reading): String? = when {
        reading.mean < Limits.DARK_MEAN -> "dark"
        reading.mean > Limits.BRIGHT_MEAN -> "bright"
        reading.spread < Limits.MIN_SPREAD -> "flat"
        reading.page < Limits.MIN_PAGE -> "far"
        else -> null
    }

    /** Sharpness 60%, closeness to a well-lit page 25%, straightness 15%. */
    fun score(reading: Reading): Double {
        val sharp = (reading.sharp / 800.0).coerceIn(0.0, 1.0)
        val light = 1.0 - (abs(reading.mean - 170.0) / 120.0).coerceIn(0.0, 1.0)
        val straight = 1.0 - (abs(reading.tilt) / 10.0).coerceIn(0.0, 1.0)
        return sharp * 0.6 + light * 0.25 + straight * 0.15
    }
}

/**
 * The switch for the automatic shutter: he may want the photo on his own press, not the phone's.
 */
object GuideAuto {

    private fun prefs(context: android.content.Context) =
        context.getSharedPreferences("nawal", android.content.Context.MODE_PRIVATE)

    fun on(context: android.content.Context): Boolean = prefs(context).getString("guide_auto", "on") != "off"

    fun set(context: android.content.Context, value: Boolean) {
        prefs(context).edit().putString("guide_auto", if (value) "on" else "off").apply()
        Trace.event(context, "guide: auto=" + (if (value) "on" else "off"))
    }

    fun label(context: android.content.Context): String = if (on(context)) "مفعّل" else "موقوف"
}
