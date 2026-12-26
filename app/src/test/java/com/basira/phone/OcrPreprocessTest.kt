package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two pieces of the pipeline that must be right, tested without a phone.
 *
 * A shadow across a page made the engine return nothing at all, and a page tilted four degrees cost
 * more than twice the characters. Sauvola answers the first, the deskew answers the second.
 */
class OcrPreprocessTest {

    /** A grey page with a black band, on a background that fades from white to dark grey. */
    private fun pageWithShadow(w: Int, h: Int): ByteArray {
        val gray = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val fade = (255 - (x * 200 / w)).coerceIn(40, 255)
                val ink = y in (h / 3)..(h / 3 + h / 8) && x in (w / 4)..(w * 3 / 4)
                gray[y * w + x] = (if (ink) 20 else fade).toByte()
            }
        }
        return gray
    }

    @Test
    fun sauvolaFindsTheInkUnderAShadow() {
        val w = 120
        val h = 90
        val binary = Ocr.sauvola(pageWithShadow(w, h), w, h, 25, 0.2)
        var ink = 0
        var paper = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dark = (binary[y * w + x].toInt() and 0xFF) == 0
                val inside = y in (h / 3)..(h / 3 + h / 8) && x in (w / 4)..(w * 3 / 4)
                if (inside && dark) ink++
                if (!inside && !dark) paper++
            }
        }
        println("TRACE sauvola ink=$ink paper=$paper")
        assertTrue("ink should be found", ink > 100)
        assertTrue("paper should stay white", paper > w * h / 2)
    }

    /** The same threshold, computed the slow obvious way, to check the fast one against it. */
    private fun sauvolaReference(gray: ByteArray, w: Int, h: Int, window: Int, k: Double): ByteArray {
        val out = ByteArray(w * h)
        val half = window / 2
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sum = 0.0
                var square = 0.0
                var n = 0
                for (dy in -half..half) {
                    for (dx in -half..half) {
                        val sy = (y + dy).coerceIn(0, h - 1)
                        val sx = (x + dx).coerceIn(0, w - 1)
                        val value = (gray[sy * w + sx].toInt() and 0xFF).toDouble()
                        sum += value
                        square += value * value
                        n++
                    }
                }
                val mean = sum / n
                val std = kotlin.math.sqrt((square / n - mean * mean).coerceAtLeast(0.0))
                val threshold = mean * (1.0 + k * (std / 128.0 - 1.0))
                val value = gray[y * w + x].toInt() and 0xFF
                out[y * w + x] = if (value > threshold) 0xFF.toByte() else 0x00
            }
        }
        return out
    }

    @Test
    fun theFastThresholdAgreesWithTheSlowOne() {
        val w = 60
        val h = 40
        val gray = pageWithShadow(w, h)
        val fast = Ocr.sauvola(gray, w, h, 15, 0.2)
        val slow = sauvolaReference(gray, w, h, 15, 0.2)
        var differ = 0
        for (index in fast.indices) if (fast[index] != slow[index]) differ++
        println("TRACE sauvola differ=$differ of " + fast.size)
        assertTrue("the two should agree, differed in $differ", differ <= fast.size / 200)
    }

    @Test
    fun theDeskewSeesTheTiltOfTheLines() {
        val w = 200
        val h = 120
        val ink = ByteArray(w * h) { 0xFF.toByte() }
        val tan = Math.tan(Math.toRadians(3.0))
        for (line in 0 until 6) {
            for (x in 0 until w) {
                val y = (20 + line * 15 + x * tan).toInt()
                if (y in 0 until h) ink[y * w + x] = 0
            }
        }
        val angle = Ocr.deskewAngle(ink, w, h)
        println("TRACE deskew angle=$angle")
        assertTrue("expected about +3, got $angle", angle in 2.4..3.6)
    }

    @Test
    fun straightLinesAreNotTurned() {
        val w = 200
        val h = 120
        val ink = ByteArray(w * h) { 0xFF.toByte() }
        for (line in 0 until 6) {
            for (x in 0 until w) {
                val y = 20 + line * 15
                if (y < h) ink[y * w + x] = 0
            }
        }
        assertEquals(0.0, Ocr.deskewAngle(ink, w, h), 0.51)
    }
}
