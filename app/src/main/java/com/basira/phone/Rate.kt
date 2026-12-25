package com.basira.phone

/**
 * How fast the phone's own voice can really go.
 *
 * There is no public way to ask a text-to-speech engine for its maximum rate: setSpeechRate takes
 * any float and every engine clamps it somewhere private, so above that point the rate silently
 * stops changing and only the audio knows. The measurement is therefore the audio itself: say the
 * same sentence at rising rates and watch how long it takes. When it stops getting shorter, the
 * engine has stopped listening.
 *
 * The decision is a pure function of the measured durations, so it can be tested off a phone.
 */
object Rate {

    /** What the app assumed before it could measure anything: every engine honours this. */
    const val DEFAULT = 3.0f

    /** Past this, no engine is intelligible however happily it accepts the number. */
    const val HARD_MAX = 4.0f

    /** The rates tried, low to high. The last one is only there to show where the clamp is. */
    val LADDER = listOf(1.0f, 2.0f, 2.5f, 3.0f, 3.5f, 4.0f, 5.0f)

    /** Under this many milliseconds per character, speech is a buzz and not words. */
    const val MIN_MS_PER_CHAR = 10.0

    /** A rate only counts when its audio is at least this much shorter than the rate below it. */
    const val SHORTER_BY = 0.98

    /** The sentence every probe says, and the length the per-character floor is measured against. */
    const val PROBE_TEXT = "هذه جملة قصيرة لقياس سرعة المحرك في هذا الهاتف"

    /** One measurement: the rate asked for, and how long the engine took to say the probe. */
    class Step(val rate: Float, val ms: Long) {
        val perChar: Double get() = if (ms <= 0) 0.0 else ms.toDouble() / PROBE_TEXT.length
        override fun toString(): String = String.format("%.1f=%dms", rate, ms)
    }

    /**
     * The highest rate the engine really honours, from measured durations.
     *
     * A step counts only when it produced audio, was at least [SHORTER_BY] of the step below it
     * (a clamped engine hands back the same length again), and stays above the per-character floor.
     * The first step that fails ends the ladder: everything above it was never honoured either.
     */
    fun decide(steps: List<Step>): Float {
        val usable = steps.filter { it.ms > 0 }.sortedBy { it.rate }
        if (usable.size < 2) return DEFAULT
        var best = 0f
        var previous = 0L
        for (step in usable) {
            val shorter = previous == 0L || step.ms <= previous * SHORTER_BY
            if (!shorter) break
            if (step.perChar < MIN_MS_PER_CHAR) break
            best = step.rate
            previous = step.ms
        }
        if (best <= 0f) return DEFAULT
        return best.coerceIn(1.0f, HARD_MAX)
    }

    /** One line for the log: what was measured and what came out of it. */
    fun report(steps: List<Step>, ceiling: Float): String =
        "rate: probe " + steps.joinToString(" ") + " -> ceiling=" + ceiling
}
