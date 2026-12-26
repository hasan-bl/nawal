package com.basira.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A refusal is not a description.
 *
 * He heard the phone answer "I can't read this image" where a description belonged. The words are
 * the model's, so the only defence is to recognise them and ask again in plainer words.
 */
class RefusalTest {

    @Test
    fun anEnglishRefusalIsCaught() {
        assertTrue(Arabic.refusal("I cannot read the text in this image."))
        assertTrue(Arabic.refusal("Sorry, I can't describe this image."))
        assertTrue(Arabic.refusal("There is no text on the screen."))
    }

    @Test
    fun anArabicRefusalIsCaught() {
        assertTrue(Arabic.refusal("لا أستطيع قراءة الصورة"))
        assertTrue(Arabic.refusal("عذراً، لا يمكنني وصف هذه الشاشة."))
    }

    @Test
    fun aRealDescriptionIsNotARefusal() {
        val good = "أمامك صورة رجل يجلس على كرسي خشبي قرب نافذة، والشمس على يمينه."
        println("TRACE refusal=" + Arabic.refusal(good))
        assertFalse(Arabic.refusal(good))
        assertFalse(Arabic.refusal("A black cloth with golden patterns on a wooden table."))
    }

    @Test
    fun nothingAtAllCountsAsARefusal() {
        assertTrue(Arabic.refusal(""))
        assertTrue(Arabic.refusal("   "))
    }
}
