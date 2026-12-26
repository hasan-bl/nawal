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
    fun theDataPathIsTheParentOfTessdata() {
        // The exact bug of 2.10.7: the path handed to init was the tessdata folder itself, so
        // Tesseract looked for tessdata/tessdata/ara.traineddata and failed in 29 ms.
        val files = java.io.File("/data/user/0/com.basira.phone.offline/files")
        val path = Ocr.dataPath(files)
        val model = Ocr.modelFile(path)
        println("TRACE datapath=" + path + " model=" + model)
        assertEquals("ocr", path.name)
        assertEquals("tessdata", model.parentFile!!.name)
        assertEquals(path, model.parentFile!!.parentFile)
        assertEquals("ara.traineddata", model.name)
    }

    @Test
    fun eachQualityReadsItsOwnModel() {
        val path = Ocr.dataPath(java.io.File("/data/user/0/com.basira.phone.offline/files"))
        println("TRACE best=" + Ocr.modelFile(path, "ara") + " fast=" + Ocr.modelFile(path, "ara_fast"))
        assertEquals("ara.traineddata", Ocr.modelFile(path, "ara").name)
        assertEquals("ara_fast.traineddata", Ocr.modelFile(path, "ara_fast").name)
        assertEquals(Ocr.modelFile(path, "ara").parentFile, Ocr.modelFile(path, "ara_fast").parentFile)
    }

    @Test
    fun theThresholdIsSmallAndTheSparseShareIsSane() {
        assertEquals(6, Ocr.MIN_CHARS)
        assertEquals(0.10, Ocr.SPARSE, 0.0001)
    }
}
