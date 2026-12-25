package com.basira.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rule that decides whether there is one person in front of the camera or two. */
class TwoFacesTest {

    private fun face(left: Float, top: Float, right: Float, bottom: Float) =
        Vision.Face(Vision.Box(left, top, right, bottom), FloatArray(2))

    private val width = 640
    private val height = 480

    @Test
    fun oneFaceWithEdgeEchoesIsStillOnePerson() {
        // Measured on a real portrait: the detector returns five boxes, two of them inside.
        val biggest = face(20f, 0f, 435f, 317f)
        val echo = face(180f, 120f, 595f, 427f)
        println("TRACE twoPeople echo=" + Vision.twoPeople(biggest, echo, width, height))
        assertFalse(Vision.twoPeople(biggest, echo, width, height))
    }

    @Test
    fun twoFacesSideBySideAreTwoPeople() {
        // Measured on a real two-face photograph: centres 0.50 of the frame apart, areas 1.19.
        val first = face(380f, 217f, 531f, 330f)
        val second = face(51f, 155f, 220f, 281f)
        println("TRACE twoPeople side=" + Vision.twoPeople(first, second, width, height))
        assertTrue(Vision.twoPeople(first, second, width, height))
    }

    @Test
    fun aTinyFaceFarAwayIsNotASecondPerson() {
        val big = face(100f, 100f, 500f, 400f)
        val small = face(10f, 10f, 60f, 60f)
        println("TRACE twoPeople small=" + Vision.twoPeople(big, small, width, height))
        assertFalse("a face a fifth of the size is background", Vision.twoPeople(big, small, width, height))
    }

    @Test
    fun aBoxCentredOutsideTheFrameIsNotAFace() {
        val edge = face(-200f, 100f, 60f, 300f)
        val middle = face(200f, 120f, 420f, 340f)
        println("TRACE insideFrame edge=" + Vision.insideFrame(edge, width, height) + " middle=" + Vision.insideFrame(middle, width, height))
        assertFalse(Vision.insideFrame(edge, width, height))
        assertTrue(Vision.insideFrame(middle, width, height))
        assertTrue(Vision.realFaces(listOf(edge, middle), width, height).size == 1)
    }
}
