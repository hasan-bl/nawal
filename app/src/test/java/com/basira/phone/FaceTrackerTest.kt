package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When a name is spoken: two of three frames, never twice in the repeat window. */
class FaceTrackerTest {

    private fun person(id: String, name: String) =
        Recognition.Person(id, name, listOf(floatArrayOf(1f, 0f)))

    private fun sure(id: String, name: String) =
        Recognition.Match(person(id, name), 0.9f, 0.1f, true)

    private fun maybe(id: String, name: String) =
        Recognition.Match(person(id, name), 0.6f, 0.1f, false)

    private fun nothing() = Recognition.Match(null, 0.2f, 0.1f, false)

    @Test
    fun oneFrameIsNeverEnough() {
        val tracker = Recognition.Tracker()
        val first = tracker.observe(sure("p1", "أحمد"), 1000L)
        println("TRACE tracker first=" + first)
        assertNull("a single frame must not name anyone", first)
    }

    @Test
    fun twoSureFramesNameHim() {
        val tracker = Recognition.Tracker()
        tracker.observe(sure("p1", "أحمد"), 1000L)
        val said = tracker.observe(sure("p1", "أحمد"), 2000L)
        println("TRACE tracker sure said=" + said)
        assertEquals("هذا أحمد", said)
    }

    @Test
    fun twoMaybeFramesAreSpokenAsAMaybe() {
        val tracker = Recognition.Tracker()
        tracker.observe(maybe("p1", "أحمد"), 1000L)
        val said = tracker.observe(maybe("p1", "أحمد"), 2000L)
        println("TRACE tracker maybe said=" + said)
        assertEquals("أظن هذا أحمد", said)
    }

    @Test
    fun theSameNameIsNotRepeatedInsideTheWindow() {
        val tracker = Recognition.Tracker()
        tracker.observe(sure("p1", "أحمد"), 1000L)
        assertEquals("هذا أحمد", tracker.observe(sure("p1", "أحمد"), 2000L))
        assertNull(tracker.observe(sure("p1", "أحمد"), 5000L))
        val later = tracker.observe(sure("p1", "أحمد"), 40000L)
        println("TRACE tracker repeat later=" + later)
        assertEquals("هذا أحمد", later)
    }

    @Test
    fun aStrangerBetweenTwoFramesBreaksTheAgreement() {
        val tracker = Recognition.Tracker()
        tracker.observe(sure("p1", "أحمد"), 1000L)
        tracker.observe(nothing(), 2000L)
        tracker.observe(nothing(), 3000L)
        assertNull("votes must not survive two empty frames", tracker.observe(sure("p1", "أحمد"), 4000L))
    }

    @Test
    fun aDifferentPersonDoesNotInheritTheVotes() {
        val tracker = Recognition.Tracker()
        tracker.observe(sure("p1", "أحمد"), 1000L)
        val other = tracker.observe(sure("p2", "محمد"), 2000L)
        println("TRACE tracker other=" + other)
        assertNull(other)
    }
}
