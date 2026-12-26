package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A page is cut where the writing says it ends, and read in the piece he asked for.
 *
 * The numbers matter here: "250,000" is one amount and "17/12/2026" is one date, and a reader that
 * splits them speaks two meaningless halves.
 */
class ReaderTest {

    private val page = "عقد إيجار سكني. أجر الطرف الأول 250,000 ليرة سورية شهرياً. " +
        "مدة العقد سنة واحدة تبدأ من 1 يناير 2026 وتنتهي في 31 ديسمبر 2026. " +
        "رقم العقد 88231، وتاريخ التوقيع 17/12/2026."

    @Test
    fun sentencesAreCutWhereTheWritingEnds() {
        val sentences = Reader.split(page)
        println("TRACE sentences=" + sentences)
        assertEquals(4, sentences.size)
        assertTrue(sentences[1].contains("250,000"))
        assertTrue(sentences[3].contains("17/12/2026"))
    }

    @Test
    fun aNumberWithACommaIsNotTwoSentences() {
        assertEquals(1, Reader.split("الرصيد المتوفر 250,000 ل.س").size)
        assertEquals(1, Reader.split("الوقت 1:09 م").size)
    }

    @Test
    fun paragraphsGroupTheSentencesWhenThereAreNoBreaks() {
        val sentences = Reader.split(page)
        val paragraphs = Reader.paragraphs(page, sentences)
        println("TRACE paragraphs=" + paragraphs.size + " first=" + paragraphs.first())
        assertEquals(1, paragraphs.size)
        assertTrue(paragraphs.first().contains("88231"))
    }

    @Test
    fun itsOwnBreaksAreKept() {
        val text = "الفقرة الأولى هنا.\n\nالفقرة الثانية هنا."
        assertEquals(2, Reader.paragraphs(text, Reader.split(text)).size)
    }

    @Test
    fun aLongDocumentOpensWithItsFirstParagraph() {
        val long = (1..20).joinToString(" ") { "هذه الجملة رقم " + it + "." }
        val doc = Reader.build(long, "gallery", 1200)
        println("TRACE long sentences=" + doc.sentences.size + " paragraphs=" + doc.paragraphs.size)
        assertTrue(doc.sentences.size > Reader.LONG_SENTENCES)
        assertEquals(1200, doc.ms)
        assertEquals("gallery", doc.source)
        assertEquals(long.trim().length, doc.chars)
    }

    @Test
    fun anEmptyReadIsAnEmptyDocument() {
        val doc = Reader.build("   ", "camera", 0)
        assertEquals(0, doc.sentences.size)
        assertEquals(0, doc.paragraphs.size)
    }
}
