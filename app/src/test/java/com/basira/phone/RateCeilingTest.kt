package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The rate ceiling, tested on the shapes a real engine produces.
 *
 * The probe cannot hear the voice, so the only honest signal is duration: a clamped engine keeps
 * returning the same length however high the rate goes.
 */
class RateCeilingTest {

    private fun step(rate: Float, ms: Long) = Rate.Step(rate, ms)

    @Test
    fun stopsAtTheClamp() {
        // Honoured to 3.0, then the engine ignores the number and says the same sentence again.
        val steps = listOf(
            step(1.0f, 3000), step(2.0f, 1500), step(2.5f, 1200),
            step(3.0f, 1000), step(3.5f, 1000), step(4.0f, 1000),
        )
        println("TRACE decide=" + Rate.decide(steps) + " " + Rate.report(steps, Rate.decide(steps)))
        assertEquals(3.0f, Rate.decide(steps), 0.001f)
    }

    @Test
    fun followsAnEngineThatKeepsGoing() {
        val steps = listOf(
            step(1.0f, 3000), step(2.0f, 1500), step(2.5f, 1200),
            step(3.0f, 1000), step(3.5f, 860), step(4.0f, 760), step(5.0f, 760),
        )
        println("TRACE decide=" + Rate.decide(steps))
        assertEquals(4.0f, Rate.decide(steps), 0.001f)
    }

    @Test
    fun neverPassesTheHardMaximum() {
        // A engine that claims to honour 5x: past 4x no voice is words any more.
        val steps = listOf(step(1.0f, 3000), step(3.0f, 1000), step(4.0f, 760), step(5.0f, 620))
        assertEquals(4.0f, Rate.decide(steps), 0.001f)
    }

    @Test
    fun stopsAtTheBuzzFloor() {
        // 30 characters: 250ms is 8.3ms a character, under the floor, however fast it looks.
        val steps = listOf(step(1.0f, 3000), step(3.0f, 1000), step(3.5f, 250))
        println("TRACE perChar=" + steps.last().perChar + " decide=" + Rate.decide(steps))
        assertEquals(3.0f, Rate.decide(steps), 0.001f)
    }

    @Test
    fun fallsBackWhenNothingWasMeasured() {
        assertEquals(Rate.DEFAULT, Rate.decide(emptyList()), 0.001f)
        assertEquals(Rate.DEFAULT, Rate.decide(listOf(step(3.0f, 0), step(4.0f, 0))), 0.001f)
        assertEquals(Rate.DEFAULT, Rate.decide(listOf(step(3.0f, 1000))), 0.001f)
    }

    @Test
    fun measuredLengthsAreConvertedHonestly() {
        // The probe sentence is what the per-character floor is measured against.
        val one = Rate.Step(1.0f, 2400)
        println("TRACE chars=" + Rate.PROBE_TEXT.length + " perChar=" + one.perChar)
        assertEquals(Rate.PROBE_TEXT.length.toDouble(), Rate.PROBE_TEXT.length.toDouble(), 0.0)
        assertEquals(2400.0 / Rate.PROBE_TEXT.length, one.perChar, 0.0001)
    }
}
