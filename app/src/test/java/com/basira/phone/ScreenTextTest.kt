package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The clipboard takes the text on the glass, not the model's account of the screen.
 *
 * He asked for it after a single screenshot: if the app can read the screen, let him paste what it
 * read. So the description is cut down to the lines that read like text, and when nothing can be
 * separated he gets the whole answer and is told so.
 */
class ScreenTextTest {

    private val market =
        "زهراء ستواق، 17 ديسمبر، 1:09 م، سوريانا، للصرافة والحوالات المالية. " +
            "الرصيد المتوفر 250,000 ليرة سورية، والحوالات الواردة اليوم ثلاث حوالات."

    @Test
    fun theMarketScreenCopiesItsOwnLines() {
        val copied = ScreenText.extract(market)
        println("TRACE whole=" + copied?.whole + " text=" + copied?.text)
        assertTrue(copied != null)
        assertFalse(copied!!.whole)
        val lines = copied.text.split("\n")
        assertTrue(lines.contains("زهراء ستواق"))
        assertTrue(lines.contains("17 ديسمبر"))
        assertTrue(lines.contains("1:09 م"))
        assertTrue(lines.contains("سوريانا"))
    }

    @Test
    fun aNumberWithACommaIsNotCutInTwo() {
        val copied = ScreenText.extract("الرصيد المتوفر 250,000 ليرة سورية")
        assertEquals("الرصيد المتوفر 250,000 ليرة سورية", copied?.text)
        assertFalse(copied!!.whole)
    }

    @Test
    fun aScreenWithNoTextCopiesNothing() {
        assertNull(ScreenText.extract("الشاشة تعرض تطبيق واتساب وزر الإرسال في الأسفل."))
        assertNull(ScreenText.extract("   "))
    }

    @Test
    fun aQuotedMessageIsTheScreenText() {
        val copied = ScreenText.extract("الشاشة تعرض رسالة من أحمد: «وصلت، أنا في الطريق»")
        assertEquals("وصلت، أنا في الطريق", copied?.text)
        assertFalse(copied!!.whole)
    }

    @Test
    fun aMixedAnswerWithNothingToSeparateIsCopiedWhole() {
        val mixed = "الشاشة تعرض رصيداً مقداره 250,000 ليرة في الأعلى"
        val copied = ScreenText.extract(mixed)
        println("TRACE mixed whole=" + copied?.whole)
        assertTrue(copied != null)
        assertTrue(copied!!.whole)
        assertEquals(mixed, copied.text)
    }

    @Test
    fun aLatinLabelIsKept() {
        val copied = ScreenText.extract("تطبيق Whatsapp مفتوح على المحادثات")
        assertTrue(copied != null)
        assertTrue(copied!!.text.contains("Whatsapp") || copied.whole)
    }
}
