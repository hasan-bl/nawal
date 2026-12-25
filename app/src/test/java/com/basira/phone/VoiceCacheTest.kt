package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the voice screen reads instead of binding an engine.
 *
 * Binding an engine on the main thread is what made the screen heavy, so the list it shows is
 * stored as text and read back without touching the engine at all.
 */
class VoiceCacheTest {

    @Test
    fun aVoiceListSurvivesTheRoundTrip() {
        val lines = listOf(
            Speak.VoiceLine("ar-sa-x-1-local", "ar-SA", "العربية (السعودية)"),
            Speak.VoiceLine("en-us-x-2-local", "en-US", "English (United States)"),
        )
        val back = Speak.decodeVoices(Speak.encodeVoices(lines))
        println("TRACE cache='" + Speak.encodeVoices(lines).replace("\t", "|") + "'")
        assertEquals(2, back.size)
        assertEquals("ar-sa-x-1-local", back[0].name)
        assertEquals("ar-SA", back[0].locale)
        assertEquals("العربية (السعودية)", back[0].label)
        assertTrue(back[0].arabic)
        assertTrue(!back[1].arabic)
    }

    @Test
    fun aBrokenLineIsDroppedNotGuessed() {
        val back = Speak.decodeVoices("ar-sa-x-1-local\tar-SA\tالعربية\nnonsense\n\n")
        println("TRACE kept=" + back.size)
        assertEquals(1, back.size)
        assertEquals("ar-sa-x-1-local", back[0].name)
    }

    @Test
    fun anEmptyCacheIsAnEmptyList() {
        assertEquals(0, Speak.decodeVoices(null).size)
        assertEquals(0, Speak.decodeVoices("").size)
    }

    @Test
    fun theEngineListRoundTrips() {
        val pairs = listOf("com.google.android.tts" to "Speech Recognition & Synthesis", "com.xiaomi.tts" to "Xiaomi")
        val back = Speak.decodePairs(Speak.encodePairs(pairs))
        assertEquals(pairs, back)
    }
}
