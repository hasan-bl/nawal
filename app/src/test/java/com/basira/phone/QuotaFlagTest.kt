package com.basira.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A quota flag that outlives its day is a lie.
 *
 * The app told him the day's quota was gone while the service had not received a single request
 * that day. The block now carries the instant it ends, and an expired block is ignored.
 */
class QuotaFlagTest {

    @Test
    fun aBlockFromYesterdayIsIgnored() {
        val yesterday = 1_000_000_000_000L
        val now = yesterday + 86_400_000L
        println("TRACE blocked=" + Describe.blockedNow(now, yesterday))
        assertFalse(Describe.blockedNow(now, yesterday))
    }

    @Test
    fun aBlockThatStillCoversNowIsRespected() {
        val now = 1_000_000_000_000L
        assertTrue(Describe.blockedNow(now, now + 1))
    }

    @Test
    fun noBlockAtAllIsNotABlock() {
        assertFalse(Describe.blockedNow(1_000_000_000_000L, 0L))
    }

    @Test
    fun theBlockEndsAtTheNextLocalMidnight() {
        val now = System.currentTimeMillis()
        val until = Describe.midnightAfter(now)
        println("TRACE now=" + now + " until=" + until + " delta_h=" + (until - now) / 3_600_000.0)
        assertTrue(until > now)
        assertTrue(until - now <= 24L * 3_600_000L + 3_600_000L)
        // Midnight is midnight: nothing of the next day has started yet.
        val calendar = java.util.Calendar.getInstance().apply { timeInMillis = until }
        assertTrue(calendar.get(java.util.Calendar.HOUR_OF_DAY) == 0)
        assertTrue(calendar.get(java.util.Calendar.MINUTE) == 0)
    }
}
