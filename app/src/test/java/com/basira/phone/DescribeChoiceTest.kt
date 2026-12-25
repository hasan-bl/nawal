package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Which side describes the frame.
 *
 * The mixed mode he asked for: the cloud when a network answers, the phone when it does not, and
 * no dialogue either way. The one rule that must never break: a phone without the model is never
 * the answer, even if the network probe said there is no network.
 */
class DescribeChoiceTest {

    private fun pick(mode: String, online: Boolean, quota: Boolean = false, model: Boolean = true) =
        Describe.choose(mode, online, quota, model)

    @Test
    fun autoUsesTheCloudWhenThereIsANetwork() {
        assertEquals(Describe.CLOUD, pick(Describe.AUTO, online = true))
    }

    @Test
    fun autoFallsToThePhoneWithoutANetwork() {
        println("TRACE " + pick(Describe.AUTO, online = false))
        assertEquals(Describe.DEVICE, pick(Describe.AUTO, online = false))
    }

    @Test
    fun autoGoesToThePhoneWhenTheCloudQuotaIsSpent() {
        assertEquals(Describe.DEVICE, pick(Describe.AUTO, online = true, quota = true))
    }

    @Test
    fun theManualChoicesAreObeyed() {
        assertEquals(Describe.DEVICE, pick(Describe.DEVICE, online = true))
        assertEquals(Describe.CLOUD, pick(Describe.CLOUD, online = false))
    }

    @Test
    fun aPhoneWithoutTheModelIsNeverTheAnswer() {
        // Offline and no model: the probe may be wrong, and a wrong "offline" must not cost him
        // the description, so the cloud is still tried.
        assertEquals(Describe.CLOUD, pick(Describe.AUTO, online = false, model = false))
        assertEquals(Describe.CLOUD, pick(Describe.AUTO, online = true, quota = true, model = false))
    }

    @Test
    fun anUnknownModeIsAuto() {
        assertEquals(Describe.AUTO, Describe.normalize(null))
        assertEquals(Describe.AUTO, Describe.normalize("nonsense"))
        assertEquals(Describe.CLOUD, Describe.normalize("cloud"))
        assertEquals(Describe.DEVICE, Describe.normalize("device"))
    }
}
