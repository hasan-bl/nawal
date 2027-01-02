package com.basira.phone

/**
 * The frame the camera actually gave, kept beside the small copy the model gets.
 *
 * The model runs on a 512 long edge because that is what his phone measured best, and the OCR
 * cannot read a real photograph of print at that size: a shop sign that reads at 900x600 reads
 * nothing at 421x512 in our own harness. So the reading gets the full frame and the describing
 * gets the small one. The frame is only used while it is fresh, so a stale one can never be read.
 */
object Frame {

    // Long enough for a press that spends seconds in the model before the reader runs.
    private const val FRESH_MS = 120_000L

    @Volatile private var raw: ByteArray? = null
    @Volatile private var at = 0L

    /** Called by the capture paths with what the camera gave, before anything is shrunk. */
    fun keep(bytes: ByteArray) {
        raw = bytes
        at = System.currentTimeMillis()
    }

    /** The full frame when it belongs to this capture, otherwise the copy handed in. */
    fun forReading(fallback: ByteArray): ByteArray {
        val kept = raw ?: return fallback
        if (System.currentTimeMillis() - at > FRESH_MS) return fallback
        return if (kept.size > fallback.size) kept else fallback
    }
}
