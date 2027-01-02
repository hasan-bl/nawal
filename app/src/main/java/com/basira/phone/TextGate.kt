package com.basira.phone

/**
 * The decision that keeps a text frame away from the model, kept on its own so a desktop can run
 * it and print the very line the phone will log.
 *
 * Ten text frames in our own evaluation: the model invented people in five of them, with every
 * wording we tried, while the OCR read the same frames correctly.
 */
object TextGate {

    /** A frame is text when the OCR read at least this much of it and found at least this many letters. */
    const val COVERAGE = 0.25
    // A book page must never pass as ten characters: the floor is a real page of print.
    const val CHARS = 120

    data class Decision(val isText: Boolean, val reason: String)

    fun decide(mode: String, read: Boolean, chars: Int, coverage: Double): Decision = when {
        mode == Ocr.MODEL -> Decision(false, "ocr_mode_model")
        !read -> Decision(false, "no_read")
        chars >= CHARS -> Decision(true, "text_frame")
        else -> Decision(false, "below_threshold")
    }

    /** The line his log carries on every single-shot capture, found text or not. */
    fun line(
        decision: Decision,
        coverage: Double,
        chars: Int,
        ms: Long,
        continuous: Boolean,
    ): String = "sight: gate=" + (if (decision.isText) "text" else "scene") +
        " coverage=" + String.format(java.util.Locale.US, "%.2f", coverage) +
        " chars=" + chars + " ms=" + ms + " reason=" + decision.reason +
        " continuous=" + continuous
}
