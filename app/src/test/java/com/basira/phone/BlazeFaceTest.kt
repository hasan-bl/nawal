package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The detection maths that replaced MediaPipe: anchors, sigmoid, overlap, thinning. */
class BlazeFaceTest {

    @Test
    fun theFullRangeModelHasTwoThousandThreeHundredAndFourAnchors() {
        val anchors = Vision.anchors()
        println("TRACE anchors=" + anchors.size + " first=" + anchors.first()[0] + "," + anchors.first()[1])
        assertEquals(2304, anchors.size)
    }

    @Test
    fun theFirstAnchorIsTheTopLeftCornerOfTheFirstCell() {
        val anchors = Vision.anchors()
        assertEquals(0.5f / 48f, anchors[0][0], 0.0001f)
        assertEquals(0.5f / 48f, anchors[0][1], 0.0001f)
        // One anchor per cell, row by row: the 49th anchor starts the second row of cells.
        assertEquals(0.5f / 48f, anchors[48][0], 0.0001f)
        assertEquals(1.5f / 48f, anchors[48][1], 0.0001f)
    }

    @Test
    fun aConfidentLogitBecomesAProbabilityNearOne() {
        println("TRACE sigmoid 8=" + Vision.sigmoid(8f) + " sigmoid 0=" + Vision.sigmoid(0f))
        assertTrue(Vision.sigmoid(8f) > 0.99f)
        assertEquals(0.5f, Vision.sigmoid(0f), 0.0001f)
    }

    @Test
    fun twoBoxesOnTheSameFaceOverlapAlmostCompletely() {
        val first = Vision.Box(10f, 10f, 110f, 110f)
        val second = Vision.Box(12f, 12f, 112f, 112f)
        println("TRACE overlap=" + Vision.overlap(first, second))
        assertTrue(Vision.overlap(first, second) > 0.8f)
        assertEquals(0f, Vision.overlap(first, Vision.Box(200f, 200f, 300f, 300f)), 0.0001f)
    }

    @Test
    fun thinningKeepsOneBoxPerFaceAndPrefersTheConfidentOne() {
        val strong = Vision.Detected(Vision.Box(10f, 10f, 110f, 110f), 0.9f, emptyList())
        val weakCopy = Vision.Detected(Vision.Box(12f, 12f, 112f, 112f), 0.6f, emptyList())
        val other = Vision.Detected(Vision.Box(300f, 300f, 400f, 400f), 0.7f, emptyList())
        val kept = Vision.thin(listOf(weakCopy, strong, other), 0.3f)
        println("TRACE kept=" + kept.size + " best=" + kept.first().score)
        assertEquals(2, kept.size)
        assertEquals(0.9f, kept[0].score, 0.0001f)
    }

    @Test
    fun anEmptyFrameStaysEmpty() {
        println("TRACE empty=" + Vision.thin(emptyList(), 0.3f).size)
        assertTrue(Vision.thin(emptyList(), 0.3f).isEmpty())
    }
}
