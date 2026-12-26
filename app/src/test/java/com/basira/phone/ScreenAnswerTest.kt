package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A screen answer is text on glass, and it is judged as text.
 *
 * His trace showed the cloud handing back a full, correct answer about a money-transfer shop, and
 * the app throwing it away and speaking the phone's vague one-liner instead. The checks that keep
 * preambles and our own instruction out of a camera frame were still standing in front of the
 * screen, and a repeated shop name or a row of dots was enough to fail them.
 */
class ScreenAnswerTest {

    /** The head of the answer that was thrown away: a shop, a date, a town, a trade. */
    private val theAnswerThatWasThrownAway =
        "زهراء ستواق، 17 ديسمبر، 1:09 م، سوريانا، للصرافة والحوالات المالية. " +
            "الرصيد المتوفر 250,000 ليرة سورية، والحوالات الواردة اليوم ثلاث حوالات."

    @Test
    fun theAnswerThatWasThrownAwayIsAccepted() {
        val reason = Arabic.screenRejectReason(Arabic.cleanArabic(Arabic.arabize(theAnswerThatWasThrownAway)))
        println("TRACE screen reason=" + reason)
        assertNull(reason)
    }

    @Test
    fun aRepeatedNameOnASignIsAccepted() {
        // A sign repeats itself, and the camera gate reads that as the model looping.
        val repeated = "سوريانا سوريانا سوريانا للصرافة، الفرع الرئيسي في سوق الهال."
        assertEquals("repeatWords", Arabic.rejectReason(repeated))
        assertNull(Arabic.screenRejectReason(repeated))
    }

    @Test
    fun aRowOfDotsBetweenTwoLinesIsAccepted() {
        val dotted = "زهراء ستواق .... 17 ديسمبر .... للصرافة والحوالات"
        assertEquals("repeatChars", Arabic.rejectReason(dotted))
        assertNull(Arabic.screenRejectReason(dotted))
    }

    @Test
    fun aRefusalOnTheScreenIsStillRefused() {
        assertEquals("refusal", Arabic.screenRejectReason("لا أستطيع قراءة هذه الصورة"))
        assertEquals("refusal", Arabic.screenRejectReason("I cannot read the text in this image."))
    }

    @Test
    fun nothingAndNoLettersAreStillRefused() {
        assertEquals("empty", Arabic.screenRejectReason("   "))
        assertEquals("noLetters", Arabic.screenRejectReason("1:09 250,000 17/12"))
    }

    @Test
    fun aVisibleForeignWordInsideAnArabicAnswerIsKept() {
        val mixed = "الشاشة تعرض تطبيق واتساب Whatsapp وفيه رسالة من أحمد"
        assertNull(Arabic.screenRejectReason(mixed))
    }

    @Test
    fun theNoTextAnswerIsRejectedForACameraFrame() {
        // His loop spoke "لا يوجد نص مقروء." twenty-five times: the frame had been sent as a screen.
        assertEquals("noText", Arabic.cameraRejectReason("لا يوجد نص مقروء."))
        assertEquals("noText", Arabic.cameraRejectReason("لا توجد نصوص في هذه الصورة."))
        assertEquals("noText", Arabic.cameraRejectReason("There is no text in this image."))
        assertTrue(Arabic.noText("لا يحتوي هذا على نص"))
    }

    @Test
    fun aRealDescriptionIsNotANoTextAnswer() {
        assertFalse(Arabic.noText("أمامك رجل يجلس على كرسي خشبي قرب نافذة، والشمس على يمينه."))
        assertNull(Arabic.cameraRejectReason("أمامك رجل يجلس على كرسي خشبي قرب نافذة."))
    }

    @Test
    fun theCameraGateStillRejectsTheAppsOwnWordsAndInstruction() {
        assertEquals("echo", Arabic.rejectReason("التقط الصورة"))
        assertEquals("instruction", Arabic.rejectReason("صف ما تراه في جملة واحدة"))
        assertTrue(Arabic.speaksArabic("أمامك كرسي خشبي قرب نافذة، والشمس على يمينه."))
    }
}
