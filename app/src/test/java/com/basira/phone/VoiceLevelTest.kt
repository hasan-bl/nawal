package com.basira.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The gain rule and the WAV reader of the app's own voice path. */
class VoiceLevelTest {

    @Test
    fun fullLevelLeavesARecordedVoiceAlone() {
        val factor = Voice.scale(peak = 20000, percent = 100)
        println("TRACE gain 100 peak 20000 factor=" + factor)
        assertEquals(1f, factor, 0.0001f)
    }

    @Test
    fun raisingTheLevelStopsAtFullScale() {
        val factor = Voice.scale(peak = 20000, percent = 200)
        println("TRACE gain 200 peak 20000 factor=" + factor)
        assertEquals(32767f / 20000f, factor, 0.0001f)
    }

    @Test
    fun aQuietRecordingCanStillBeRaised() {
        val factor = Voice.scale(peak = 8000, percent = 200)
        println("TRACE gain 200 peak 8000 factor=" + factor)
        assertEquals(2f, factor, 0.0001f)
    }

    @Test
    fun silenceIsNeverAmplified() {
        val factor = Voice.scale(peak = 0, percent = 200)
        println("TRACE gain 200 peak 0 factor=" + factor)
        assertEquals(1f, factor, 0.0001f)
    }

    @Test
    fun aSmallWavIsReadAsSixteenBitPcm() {
        val samples = shortArrayOf(0, 1000, -1000, 32767)
        val wav = Voice.Wav.parse(wav(samples))
        println("TRACE wav rate=" + (wav?.sampleRate ?: -1) + " channels=" + (wav?.channels ?: -1) + " n=" + (wav?.samples?.size ?: -1))
        assertEquals(22050, wav?.sampleRate)
        assertEquals(1, wav?.channels)
        assertEquals(4, wav?.samples?.size)
        assertEquals(1000.toShort(), wav?.samples?.get(1))
    }

    @Test
    fun junkIsRefusedInsteadOfCrashing() {
        println("TRACE wav junk=" + Voice.Wav.parse(ByteArray(60)))
        assertNull(Voice.Wav.parse(ByteArray(60)))
    }

    /** A minimal 16-bit mono 22,050 Hz WAV, written the way the engine writes one: little-endian. */
    private fun wav(samples: ShortArray): ByteArray {
        val data = samples.size * 2
        val buffer = java.nio.ByteBuffer.allocate(44 + data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(36 + data)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16)
        buffer.putShort(1)
        buffer.putShort(1)
        buffer.putInt(22050)
        buffer.putInt(44100)
        buffer.putShort(2)
        buffer.putShort(16)
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(data)
        for (value in samples) buffer.putShort(value)
        return buffer.array()
    }
}
