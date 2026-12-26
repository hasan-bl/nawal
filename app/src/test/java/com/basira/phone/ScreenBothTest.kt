package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A screen answer is two halves in one utterance: what is on the screen, then the words on it.
 *
 * His fault report: "يظهر فقط النص ولا يصف الصورة" - the shortcut spoke the text and never the
 * description. Both are wanted together, description first, and either half alone still has to be
 * a whole answer when the other one is missing.
 */
class ScreenBothTest {

    private val description = "الشاشة تعرض تطبيق واتساب، وفيه قائمة محادثات على اليمين وزر إرسال في الأسفل."
    private val text = "أحمد\nالسلام عليكم\n10:42"

    @Test
    fun theDescriptionComesFirstAndTheTextAfterIt() {
        val said = Sight.both(description, text, sparse = false)
        println("TRACE both=" + said.replace("\n", " | "))
        assertTrue(said.startsWith(description))
        assertTrue(said.endsWith(text))
        assertTrue(said.indexOf(description) < said.indexOf(text))
        assertTrue(said.contains("النص على الشاشة"))
    }

    @Test
    fun aScreenWithNoReadableTextIsOnlyDescribed() {
        assertEquals(description, Sight.both(description, null, sparse = false))
        assertEquals(description, Sight.both(description, "   ", sparse = false))
    }

    @Test
    fun aScreenWhoseDescriptionFailedStillSpeaksItsText() {
        assertEquals(text, Sight.both(null, text, sparse = false))
        assertEquals(text, Sight.both("", text, sparse = false))
    }

    @Test
    fun theSparseNoteBelongsToTheTextItDescribes() {
        val said = Sight.both(description, text, sparse = true)
        assertTrue(said.endsWith("وفي الشاشة عناصر بلا نص."))
        assertTrue(said.indexOf("النص على الشاشة") < said.indexOf("عناصر بلا نص"))
        // Without a read there is no note: a description is not a sparse screen.
        assertFalse(Sight.both(description, null, sparse = true).contains("عناصر بلا نص"))
    }

    @Test
    fun nothingAtAllIsAnEmptyAnswerNotTheWordNull() {
        assertEquals("", Sight.both(null, null, sparse = false))
    }
}
