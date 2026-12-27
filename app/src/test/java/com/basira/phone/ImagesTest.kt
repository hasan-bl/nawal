package com.basira.phone

import com.meta.wearable.dat.camera.types.PhotoData
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

/**
 * The glasses return HEIC, and 2.11.18 threw that photo away as "unsupported format". These tests
 * hold the two halves of the fix that can be checked without a device: the format is read from the
 * bytes rather than assumed, and the HEIC variant's own bytes are taken out of it instead of being
 * rejected.
 *
 * Decoding HEIC into a Bitmap cannot run here: `android.graphics.ImageDecoder` is a stub in a JVM
 * unit test, so the real decode is proved on the phone by the trace line
 * `glasses: decoded <w>x<h> from isobmff:heic`.
 */
class ImagesTest {

    private fun heicHeader(brand: String = "heic"): ByteArray {
        val head = ByteArray(24)
        head[0] = 0x00; head[1] = 0x00; head[2] = 0x00; head[3] = 0x18
        "ftyp".toByteArray(Charsets.US_ASCII).copyInto(head, 4)
        brand.toByteArray(Charsets.US_ASCII).copyInto(head, 8)
        return head
    }

    @Test
    fun sniffReadsTheHeicBrandFromTheBytes() {
        assertEquals("isobmff:heic", Images.sniff(heicHeader("heic")))
        assertEquals("isobmff:mif1", Images.sniff(heicHeader("mif1")))
    }

    @Test
    fun sniffReadsJpegAndPng() {
        assertEquals("jpeg", Images.sniff(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertEquals(
            "png",
            Images.sniff(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)),
        )
    }

    @Test
    fun sniffSaysUnknownRatherThanGuessing() {
        assertEquals("unknown", Images.sniff(byteArrayOf(1, 2, 3, 4)))
        assertEquals("unknown", Images.sniff(ByteArray(0)))
    }

    @Test
    fun headerHexIsTwelveBytesForTheTrace() {
        val bytes = ByteArray(20) { 0xAB.toByte() }
        assertEquals("abababababababababababab", Images.headerHex(bytes))
        assertEquals("abab", Images.headerHex(bytes, 2))
        assertEquals("abab", Images.headerHex(byteArrayOf(0xAB.toByte(), 0xAB.toByte())))
    }

    @Test
    fun heicPhotoDataGivesUpItsBytes() {
        val payload = heicHeader() + ByteArray(40) { it.toByte() }
        val data = PhotoData.HEIC(ByteBuffer.wrap(payload))
        assertArrayEquals(payload, Glasses.photoBytes(data))
    }
}
