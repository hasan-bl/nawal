package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Matching compares the probe with every saved photo and keeps the closest one. */
class MaxTemplateTest {

    private fun person(id: String, name: String, vectors: List<FloatArray>) = Recognition.Person(id, name, vectors)

    @Test
    fun theClosestTemplateWinsNotTheAverage() {
        val a = floatArrayOf(1f, 0f, 0f, 0f)
        val b = floatArrayOf(0f, 1f, 0f, 0f)
        val probe = floatArrayOf(0.05f, 0.99f, 0.02f, 0f)
        val result = Recognition.bestMatch(listOf(person("p1", "أحمد", listOf(a, b))), probe, 0.6f, 0.5f)
        println("TRACE max-template score=" + result.score + " template=" + result.template)
        assertNotNull(result.person)
        assertEquals(1, result.template)
        assertEquals(0.99f, result.score, 0.02f)
    }

    @Test
    fun aWeakSetIsDetected() {
        val vectors = listOf(
            floatArrayOf(1f, 0f, 0f, 0f),
            floatArrayOf(0f, 1f, 0f, 0f),
            floatArrayOf(0f, 0f, 1f, 0f),
        )
        val pair = Recognition.weakestPair(vectors)
        println("TRACE weakest pair=" + pair + " worst=" + Recognition.weakest(vectors))
        assertEquals(0f, pair, 0.001f)
    }

    @Test
    fun aConsistentSetIsNotFlagged() {
        val vectors = listOf(
            floatArrayOf(1f, 0.05f, 0f, 0f),
            floatArrayOf(0.98f, 0.1f, 0.02f, 0f),
            floatArrayOf(0.99f, 0f, 0.05f, 0f),
        )
        val pair = Recognition.weakestPair(vectors)
        println("TRACE consistent pair=" + pair)
        assertEquals(true, pair > 0.9f)
    }
}
