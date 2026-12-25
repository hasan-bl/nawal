package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The decision rules of 2.7.0, tested without a phone or a model. */
class FaceMatchTest {

    private fun person(id: String, name: String, vector: FloatArray) =
        Recognition.Person(id, name, listOf(vector))

    private fun vector(seed: Float, other: Float = 0.1f) = floatArrayOf(seed, other, 0.2f, 0.3f)

    @Test
    fun aCloseSingleMatchIsAnnounced() {
        val people = listOf(person("p1", "أحمد", vector(1f)))
        val result = Recognition.bestMatch(people, vector(0.99f))
        println("TRACE announce score=" + result.score + " sure=" + result.sure)
        assertEquals("أحمد", result.person?.name)
        assertTrue(result.sure)
    }

    @Test
    fun aWeakScoreIsNotAName() {
        val people = listOf(person("p1", "أحمد", floatArrayOf(1f, 0f, 0f, 0f)))
        val result = Recognition.bestMatch(people, floatArrayOf(0.4f, 1f, 0f, 0f))
        println("TRACE weak score=" + result.score + " person=" + result.person)
        assertNull(result.person)
    }

    @Test
    fun twoSimilarPeopleAreNotAnnounced() {
        val people = listOf(
            person("p1", "أحمد", floatArrayOf(1f, 0.02f, 0f, 0f)),
            person("p2", "محمد", floatArrayOf(1f, 0f, 0.02f, 0f)),
        )
        val result = Recognition.bestMatch(people, floatArrayOf(1f, 0.01f, 0.01f, 0f))
        println("TRACE margin best=" + result.score + " second=" + result.runnerUp + " sure=" + result.sure)
        assertFalse("a close second must not be announced", result.sure)
    }

    @Test
    fun cosineIsOneForTheSameVector() {
        val value = Recognition.cosine(floatArrayOf(1f, 2f, 3f), floatArrayOf(1f, 2f, 3f))
        println("TRACE cosine=" + value)
        assertEquals(1f, value, 0.0001f)
    }

    @Test
    fun anEmptyStoreSaysNothing() {
        val result = Recognition.bestMatch(emptyList(), floatArrayOf(1f, 0f))
        println("TRACE empty person=" + result.person + " sure=" + result.sure)
        assertNull(result.person)
        assertFalse(result.sure)
    }
}
