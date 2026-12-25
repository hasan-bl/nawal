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

    @Test
    fun theNewOpenersAreStrippedToo() {
        val cases = mapOf(
            "Main description of the image: A wooden chair in front of you." to "A wooden chair in front of you.",
            "Description of the image: A black cloth with golden patterns on a table." to "A black cloth with golden patterns on a table.",
            "Image description: a person sitting on a chair." to "A person sitting on a chair.",
            "The main subject is a black cloth with golden patterns." to "A black cloth with golden patterns.",
            "This is a photo of a room with a bed and a window." to "A room with a bed and a window.",
            "Overall, the room is dim and the chair is empty." to "The room is dim and the chair is empty.",
        )
        cases.forEach { (input, expected) ->
            val english = Arabic.trimIncomplete(Arabic.cleanEnglish(Arabic.stripNoise(input)))
            println("TRACE EN '" + input + "' -> '" + english + "'")
            assertEquals(expected, english)
            assertTrue("usable: " + input, Arabic.usable(english))
        }
    }

    @Test
    fun theArabicMetaPrefixIsCutBeforeSpeaking() {
        val cases = mapOf(
            "الوصف الرئيسي للصورة: قماش أسود مع أنماط ذهبية على الطاولة." to "قماش أسود مع أنماط ذهبية على الطاولة",
            "وصف الصورة: كرسي خشبي أمامك على الجانب الأيمن." to "كرسي خشبي أمامك على الجانب الأيمن",
            "في الصورة رجل يجلس على كرسي قرب النافذة." to "رجل يجلس على كرسي قرب النافذة",
            "بشكل عام، الغرفة مظلمة والكرسي فارغ." to "الغرفة مظلمة والكرسي فارغ",
            "هذه صورة لـ غرفة فيها سرير ونافذة." to "غرفة فيها سرير ونافذة",
        )
        cases.forEach { (input, expected) ->
            val arabic = Arabic.cleanArabic(input)
            println("TRACE AR '" + input + "' -> '" + arabic + "' speaks=" + Arabic.speaksArabic(arabic))
            assertEquals(expected, arabic)
            assertTrue("should be spoken: " + arabic, Arabic.speaksArabic(arabic))
        }
    }

    @Test
    fun theGateOnlyRejectsTheAppsOwnWords() {
        // What the gate may still reject: nothing, or the app's own interface read back.
        val bad = listOf("الوصف الرئيسي للصورة:", "في الصورة", "...", "التقط الصورة", "السجل", "take photo")
        bad.forEach { sample ->
            val arabic = Arabic.cleanArabic(sample)
            println("TRACE GATE-BAD '" + sample + "' -> '" + arabic + "' speaks=" + Arabic.speaksArabic(arabic))
            assertFalse("should not be spoken: " + sample, Arabic.speaksArabic(arabic))
        }
        // What it must never reject again: a real description, however short or cut short.
        val good = listOf(
            "نافذة بيضاء على الجدار",
            "قماش أسود",
            "قماش أسود على",
            "جدار أبيض قرب النافذة",
        )
        good.forEach { sample ->
            val arabic = Arabic.cleanArabic(sample)
            println("TRACE GATE-GOOD '" + sample + "' -> '" + arabic + "' speaks=" + Arabic.speaksArabic(arabic))
            assertTrue("must be spoken: " + sample, Arabic.speaksArabic(arabic))
        }
        val english = listOf("A white window on the wall.", "A white windo", "A grey wall.")
        english.forEach { sample ->
            println("TRACE GATE-EN '" + sample + "' usable=" + Arabic.usable(sample))
            assertTrue("must pass the English gate: " + sample, Arabic.usable(sample))
        }
    }

    @Test
    fun theAppsButtonsAreRecognisedAsEcho() {
        listOf("التقط الصورة", "أصف الصورة", "صف باستمرار", "السجل", "التنزيلات", "التحديث", "رجوع")
            .forEach { sample ->
                println("TRACE UI '" + sample + "' echo=" + Arabic.isAppEcho(sample))
                assertTrue("should be an app echo: " + sample, Arabic.isAppEcho(sample))
            }
        listOf("نافذة بيضاء على الجدار", "A white window on the wall.").forEach { sample ->
            println("TRACE UI-OK '" + sample + "' echo=" + Arabic.isAppEcho(sample))
            assertFalse("not an app echo: " + sample, Arabic.isAppEcho(sample))
        }
    }

    @Test
    fun theStackedOpenersFromHisLastTraceAreStripped() {
        val cases = listOf(
            "Here is a text model response to the image: 'The image shows a wooden chair in front of you.'",
            "Here is a text model response to the image description: The image shows a black cloth on a table.",
            "Here is a full sentence describing a scene: The scene is a kitchen with a wooden table.",
            "Here are the words of the image:",
        )
        cases.forEach { sample ->
            val english = Arabic.trimIncomplete(Arabic.cleanEnglish(Arabic.stripNoise(sample)))
            println("TRACE STACK '" + sample + "' -> '" + english + "' usable=" + Arabic.usable(english))
            assertFalse("opener left: " + english, english.lowercase().contains("here is"))
            assertFalse("response left: " + english, english.lowercase().contains("response to"))
            assertFalse("quote left: " + english, english.startsWith("'") || english.startsWith("\""))
        }
        assertTrue("the description survives", Arabic.usable(Arabic.cleanEnglish("Here is a text model response to the image: 'The image shows a wooden chair in front of you.'")))
    }

    @Test
    fun aTruncatedOpenerStillStrips() {
        val cases = listOf(
            "Here is a text model response to the image descript",
            "Here is a text model response to the image",
            "Here is a full sentence describing a scen",
        )
        cases.forEach { sample ->
            val english = Arabic.cleanEnglish(sample)
            println("TRACE CUT '" + sample + "' -> '" + english + "' usable=" + Arabic.usable(english))
            assertFalse("opener survived: " + english, english.lowercase().contains("here is"))
            assertFalse("opener survived: " + english, english.lowercase().contains("response to"))
        }
        val kept = Arabic.cleanEnglish("Here is a text model response to the image: The image shows a wooden chair in front of you.")
        println("TRACE CUT-KEEP -> '" + kept + "' usable=" + Arabic.usable(kept))
        assertTrue(kept.contains("wooden chair"))
        assertFalse(kept.lowercase().contains("here is"))
    }

    @Test
    fun aTailLeftByACutIsRejected() {
        val bad = listOf(
            "Here is a text model response to the image descrip",
            "The image description here is a text model response to the image descrip",
        )
        bad.forEach { sample ->
            val english = Arabic.cleanEnglish(sample)
            println("TRACE TAIL '" + sample + "' -> '" + english + "' usable=" + Arabic.usable(english))
            assertFalse("must not be spoken: " + english, Arabic.usable(english))
        }
        // The same cut with a real description behind it keeps the description.
        val recovered = Arabic.cleanEnglish("Here is a text model response to the image descrip: a wooden table with papers")
        println("TRACE TAIL-RECOVERED -> '" + recovered + "'")
        assertTrue(Arabic.usable(recovered))
        val good = Arabic.cleanEnglish("The image shows a wooden table with papers on it.")
        println("TRACE TAIL-OK -> '" + good + "'")
        assertTrue(Arabic.usable(good))
    }
}
