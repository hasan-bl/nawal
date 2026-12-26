package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What the engine read, as one thing to say.
 *
 * Tesseract hands back lines with blank lines between them, RTL marks the phone put there, and
 * sometimes a line of dashes it mistook for writing. The text he hears is the lines that are really
 * text, top to bottom, and nothing else.
 */
class OcrTextTest {

    @Test
    fun theLinesComeOutInOrder() {
        val raw = "زهراء ستواق\n\n17 ديسمبر، 1:09 م\n\nسوريانا\n"
        assertEquals("زهراء ستواق، 17 ديسمبر، 1:09 م، سوريانا", Ocr.assemble(raw))
    }

    @Test
    fun theMarksAndTheDashesAreDropped() {
        val raw = "\u200fزهراء ستواق\u200e\n------\n...\nالرصيد المتوفر: 250,000 ل.س\n"
        assertEquals("زهراء ستواق، الرصيد المتوفر: 250,000 ل.س", Ocr.assemble(raw))
    }

    @Test
    fun anEmptyReadIsEmpty() {
        assertEquals("", Ocr.assemble(""))
        assertEquals("", Ocr.assemble("\n\n   \n"))
        assertEquals("", Ocr.assemble("----\n...\n"))
    }

    @Test
    fun theThresholdIsSmallAndTheSparseShareIsSane() {
        assertEquals(6, Ocr.MIN_CHARS)
        assertEquals(0.10, Ocr.SPARSE, 0.0001)
    }
}
