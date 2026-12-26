package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The guide is a set of thresholds and a mouth. Both are tested here, because both decide what a
 * blind man hears while he is holding a phone at a page he cannot see.
 */
class GuideTest {

    private fun reading(
        mean: Double = 170.0,
        spread: Double = 60.0,
        page: Double = 0.6,
        tilt: Double = 0.0,
        shake: Double = 0.0,
        sharp: Double = 500.0,
    ) = Guide.Reading(mean, spread, page, tilt, shake, sharp)

    @Test
    fun eachFaultHasItsOwnStateAndItsOwnLine() {
        assertEquals(Guide.State.DARK, Guide.state(reading(mean = 40.0)))
        assertEquals(Guide.State.BRIGHT, Guide.state(reading(mean = 230.0)))
        assertEquals(Guide.State.FLAT, Guide.state(reading(spread = 10.0)))
        assertEquals(Guide.State.FAR, Guide.state(reading(page = 0.10)))
        assertEquals(Guide.State.CLOSE, Guide.state(reading(page = 0.99)))
        assertEquals(Guide.State.TILTED, Guide.state(reading(tilt = -9.0)))
        assertEquals(Guide.State.SHAKY, Guide.state(reading(shake = 12.0)))
        assertEquals(Guide.State.GOOD, Guide.state(reading()))
        for (state in Guide.State.values()) {
            assertNotNull("no line for " + state, Guide.phrase(state))
        }
    }

    @Test
    fun aGoodFrameIsOnlyGoodWhenEverythingAgrees() {
        assertTrue(Guide.state(reading(mean = 40.0)) != Guide.State.GOOD)
        assertTrue(Guide.state(reading(tilt = 6.0)) != Guide.State.GOOD)
        assertTrue(Guide.state(reading(page = 0.2)) != Guide.State.GOOD)
    }

    @Test
    fun theMouthNeverTalksOverItself() {
        val talker = Guide.Talker()
        assertNotNull(talker.next(Guide.State.FAR, 1_000L))
        assertNull(talker.next(Guide.State.DARK, 1_500L))
        assertNull(talker.next(Guide.State.DARK, 3_000L))
        assertNotNull(talker.next(Guide.State.DARK, 3_600L))
    }

    @Test
    fun theSameLineWaitsFiveSeconds() {
        val talker = Guide.Talker()
        assertNotNull(talker.next(Guide.State.FAR, 1_000L))
        assertNotNull(talker.next(Guide.State.DARK, 3_600L))
        assertNotNull(talker.next(Guide.State.FAR, 6_200L))
    }

    @Test
    fun theSameLineAgainTooSoonIsSilence() {
        val talker = Guide.Talker()
        assertNotNull(talker.next(Guide.State.FAR, 1_000L))
        assertNull(talker.next(Guide.State.FAR, 3_600L))
        assertNotNull(talker.next(Guide.State.FAR, 6_100L))
    }

    @Test
    fun aGoodFrameIsNotSpokenByTheMouth() {
        assertNull(Guide.Talker().next(Guide.State.GOOD, 1_000L))
    }

    @Test
    fun theAttemptIsCappedAtSixLines() {
        val talker = Guide.Talker()
        var at = 0L
        var said = 0
        val faults = listOf(Guide.State.FAR, Guide.State.DARK, Guide.State.TILTED, Guide.State.SHAKY)
        for (i in 0 until 30) {
            at += 2_600L
            if (talker.next(faults[i % faults.size], at) != null) said++
        }
        assertEquals(Guide.Limits.MAX_LINES, said)
    }

    @Test
    fun theSharpWellLitStraightPictureWins() {
        val good = Guide.score(reading(mean = 170.0, tilt = 0.0, sharp = 900.0))
        val blurred = Guide.score(reading(mean = 170.0, tilt = 0.0, sharp = 60.0))
        val crooked = Guide.score(reading(mean = 170.0, tilt = 8.0, sharp = 900.0))
        val dim = Guide.score(reading(mean = 70.0, tilt = 0.0, sharp = 900.0))
        assertTrue("sharp beats blurred", good > blurred)
        assertTrue("straight beats crooked", good > crooked)
        assertTrue("well lit beats dim", good > dim)
    }

    @Test
    fun theGatesNameTheReason() {
        assertEquals("dark", Guide.gate(reading(mean = 30.0)))
        assertEquals("bright", Guide.gate(reading(mean = 240.0)))
        assertEquals("flat", Guide.gate(reading(spread = 4.0)))
        assertEquals("far", Guide.gate(reading(page = 0.05)))
        assertNull(Guide.gate(reading()))
        assertTrue(Guide.passes(reading()))
        assertTrue(!Guide.passes(reading(mean = 30.0)))
    }

    @Test
    fun aFrameIsMeasuredFromItsOwnPixels() {
        val width = 64
        val height = 48
        val y = ByteArray(width * height)
        for (row in 0 until height) {
            for (column in 0 until width) {
                y[row * width + column] = if (column < width / 2) 230.toByte() else 40.toByte()
            }
        }
        val (measured, thumb) = Guide.measure(y, width, height, width, 1, null)
        println("TRACE guide half-page page=" + measured.page + " mean=" + measured.mean + " spread=" + measured.spread)
        assertTrue("about half the frame is page", measured.page > 0.4 && measured.page < 0.6)
        assertTrue("bright and dark average in the middle", measured.mean in 120.0..150.0)
        assertTrue("a two-tone frame has spread", measured.spread > 50.0)
        assertEquals(40 * 30, thumb.size)
        val flat = ByteArray(width * height) { 240.toByte() }
        val flatReading = Guide.measure(flat, width, height, width, 1, null).first
        assertEquals(1.0, flatReading.page, 0.001)
        assertTrue(flatReading.spread < 1.0)
        val still = Guide.measure(y, width, height, width, 1, thumb).first
        assertEquals(0.0, still.shake, 0.001)
        val moved = ByteArray(width * height) { if (it % 2 == 0) 240.toByte() else 10.toByte() }
        assertTrue(Guide.measure(moved, width, height, width, 1, thumb).first.shake > 6.0)
    }
}
