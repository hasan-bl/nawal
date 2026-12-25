package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The two guards between the model and his ear, tested on the exact failures he heard. */
class ArabicGuardTest {

    @Test
    fun dropsTheSentenceAboutTakingAPhoto() {
        val cleaned = Arabic.cleanEnglish("There is. A high resolution photo is being captured.")
        println("TRACE cleaned='" + cleaned + "'")
        assertFalse(cleaned.contains("photo", ignoreCase = true))
        assertFalse(cleaned.contains("resolution", ignoreCase = true))
    }

    @Test
    fun stripsThePreamble() {
        val cleaned = Arabic.cleanEnglish("In front of you there is a black cloth with golden patterns.")
        println("TRACE cleaned='" + cleaned + "'")
        assertEquals("A black cloth with golden patterns.", cleaned)
    }

    @Test
    fun keepsAGoodSentence() {
        val cleaned = Arabic.cleanEnglish("A wooden chair stands on your right, near a white wall.")
        println("TRACE cleaned='" + cleaned + "'")
        assertEquals("A wooden chair stands on your right, near a white wall.", cleaned)
    }

    @Test
    fun replacesKnownEnglishWords() {
        val out = Arabic.arabize("هذه صورة photo من camera")
        println("TRACE arabized='" + out + "'")
        assertFalse(Arabic.hasLatin(out))
        assertTrue(out.contains("صورة"))
        assertTrue(out.contains("كاميرا"))
    }

    @Test
    fun spellsUnknownEnglishInArabicLetters() {
        val out = Arabic.arabize("هذا led أبيض")
        println("TRACE arabized='" + out + "'")
        assertFalse(Arabic.hasLatin(out))
        assertTrue(out.contains("ليد"))
    }

    @Test
    fun whatASmallModelUsuallySays() {
        // The exact shape SmolVLM2 answers with: a mention of the image wrapped around a real
        // description. This must survive with the description intact.
        val samples = listOf(
            "The image shows a wooden chair in front of you.",
            "This photo shows a black cloth with golden patterns on a table.",
            "The image shows a person sitting on a chair, the room is dim.",
        )
        samples.forEach { sample ->
            val cleaned = Arabic.cleanEnglish(sample)
            println("TRACE '" + sample + "' -> '" + cleaned + "'")
            assertTrue("kept something for: " + sample, cleaned.isNotBlank())
        }
    }

    @Test
    fun theRealFailuresFromHisTraceAreKept() {
        // Every one of these was rejected by the gate in 2.5.0 and is a good description.
        val samples = listOf(
            "Here is a screen capture of a scene: The scene shows a wooden table.",
            "The image shows a man wearing a brown jacket, standing in a room.",
            "The image shows a view of a room, possibly a bedroom.",
            "In the image, there is a person wearing a white shirt.",
            "The scene shows a black cloth with golden patterns on a table.",
        )
        samples.forEach { sample ->
            val english = Arabic.trimIncomplete(Arabic.cleanEnglish(Arabic.stripNoise(sample)))
            println("TRACE '" + sample + "' -> '" + english + "' usable=" + Arabic.usable(english))
            assertTrue("kept a description from: " + sample, Arabic.usable(english))
            assertFalse("no preamble left in: " + english, english.lowercase().startsWith("the image shows"))
            assertFalse("no screen capture left in: " + english, english.lowercase().contains("screen capture"))
        }
    }

    @Test
    fun markupOnlyIsRejected() {
        val junk = listOf("![Room Screenshot](http://example.com/a.png)", "```<!DOCTYPE html>```", "&#x2026;")
        junk.forEach { sample ->
            val english = Arabic.trimIncomplete(Arabic.cleanEnglish(Arabic.stripNoise(sample)))
            println("TRACE junk '" + sample + "' -> '" + english + "' usable=" + Arabic.usable(english))
            assertFalse("should be rejected: " + sample, Arabic.usable(english))
        }
    }

    @Test
    fun aMostlyLatinSentenceIsRecognisedAsFailed() {
        val share = Arabic.latinShare("The image quality is good today")
        println("TRACE latinShare=" + share)
        assertTrue(share > 0.5)
    }
}
