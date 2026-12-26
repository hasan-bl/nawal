package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * One shot goes to the cloud; the repeat follows the switch.
 *
 * He said it plainly: a single screenshot of a picture he cares about should be detailed and come
 * over the internet, and the repeat must obey the general switch and never touch the network when
 * the switch says the phone.
 */
class ScreenSideTest {

    private fun side(mode: String, online: Boolean = true, quota: Boolean = false, model: Boolean = true, single: Boolean) =
        Describe.screenSide(mode, online, quota, model, single)

    @Test
    fun oneShotGoesToTheCloudEvenWhenTheSwitchSaysThePhone() {
        println("TRACE " + side(Describe.DEVICE, single = true))
        assertEquals(Describe.CLOUD, side(Describe.DEVICE, single = true))
    }

    @Test
    fun oneShotWithNoNetworkFallsToThePhone() {
        assertEquals(Describe.DEVICE, side(Describe.DEVICE, online = false, single = true))
    }

    @Test
    fun theRepeatFollowsTheSwitchAndNeverTheNetwork() {
        assertEquals(Describe.DEVICE, side(Describe.DEVICE, online = true, single = false))
        assertEquals(Describe.DEVICE, side(Describe.DEVICE, online = false, single = false))
    }

    @Test
    fun theRepeatInAutoUsesTheNetworkWhenItAnswers() {
        assertEquals(Describe.CLOUD, side(Describe.AUTO, online = true, single = false))
        assertEquals(Describe.DEVICE, side(Describe.AUTO, online = false, single = false))
    }

    @Test
    fun aSpentQuotaNeverBlocksTheOneShotFromTryingAgainTomorrow() {
        // The flag itself is time-bound; here the rule is only that a spent quota sends the single
        // shot to the phone instead of the cloud.
        assertEquals(Describe.DEVICE, side(Describe.AUTO, online = true, quota = true, single = true))
    }
}
