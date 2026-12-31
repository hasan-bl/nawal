package com.basira.phone

/**
 * The arithmetic of shrinking a frame, kept on its own so it can be checked without a phone.
 *
 * Nothing here touches a Bitmap. It answers, for a source size and an edge, which decode sample
 * factor to use and exactly what size the scaled frame will come out at. Both places that shrink a
 * frame go through it, so the number the log prints is the number the model is handed.
 */
object Shrink {

    /** [sample] for the decoder, and the exact [width] x [height] the frame will end up at. */
    data class Plan(val sample: Int, val width: Int, val height: Int, val scaled: Boolean)

    fun plan(sourceWidth: Int, sourceHeight: Int, maxEdge: Int): Plan {
        val edge = if (maxEdge < 1) 1 else maxEdge
        val longest = maxOf(sourceWidth, sourceHeight)
        if (longest <= 0) {
            return Plan(1, sourceWidth.coerceAtLeast(1), sourceHeight.coerceAtLeast(1), false)
        }
        // Already small enough: handed on untouched, and the plan says so.
        if (longest <= edge) return Plan(1, sourceWidth, sourceHeight, false)
        // The largest decode that is still at or above the edge, then one exact scale down. The
        // old ladder halved until it fell *under* the edge, which is how 512 and 768 gave the same
        // picture: 1020 became 510 for both.
        var sample = 1
        while (longest / (sample * 2) >= edge) sample *= 2
        val decodedWidth = (sourceWidth / sample).coerceAtLeast(1)
        val decodedHeight = (sourceHeight / sample).coerceAtLeast(1)
        val decodedLong = maxOf(decodedWidth, decodedHeight)
        if (decodedLong <= edge) return Plan(sample, decodedWidth, decodedHeight, false)
        // The long edge is set exactly, and the short one follows the same ratio, so a log line
        // can never read 639 for a request of 640.
        val shortSide = (minOf(decodedWidth, decodedHeight).toDouble() / decodedLong * edge).toInt()
            .coerceAtLeast(1)
        val widthIsLong = decodedWidth >= decodedHeight
        return Plan(
            sample,
            if (widthIsLong) edge else shortSide,
            if (widthIsLong) shortSide else edge,
            true,
        )
    }
}
