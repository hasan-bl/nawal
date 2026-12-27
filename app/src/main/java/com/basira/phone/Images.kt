package com.basira.phone

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Whatever a camera handed us, as a Bitmap.
 *
 * The glasses return HEIC and the phone returns JPEG, and neither is a format this app chooses.
 * Nothing here decides by file name, extension or caller: the bytes are read for what they are, and
 * every format goes to a decoder that can open it.
 *
 * [bitmap] asks `ImageDecoder` first. It is API 28 and up - this app's minSdk is 29, so there is no
 * version branch to get wrong - and it reads HEIF/HEIC through the platform's own decoder, which
 * exists on any device that can decode HEVC. `BitmapFactory` is the second try, because it is the
 * one that always reads JPEG and PNG even if the platform's HEIF decoder is missing.
 */
object Images {

    /** What the first bytes say this is, in a word, for the trace. */
    fun sniff(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) return "jpeg"
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) {
            return "png"
        }
        if (bytes.size >= 12 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp") {
            // The brand after "ftyp" is what names the flavour: heic, heix, mif1, msf1, avif...
            return "isobmff:" + String(bytes, 8, 4, Charsets.US_ASCII).trim()
        }
        return "unknown"
    }

    /** The first bytes as hex: the honest description of a format we did not expect. */
    fun headerHex(bytes: ByteArray, count: Int = 12): String {
        val end = minOf(count, bytes.size)
        val builder = StringBuilder(end * 2)
        for (i in 0 until end) {
            val value = bytes[i].toInt() and 0xFF
            if (value < 0x10) builder.append('0')
            builder.append(Integer.toHexString(value))
        }
        return builder.toString()
    }

    /** Any supported image bytes as a software Bitmap, or null when the platform cannot read them. */
    fun bitmap(bytes: ByteArray): Bitmap? {
        val decoded = runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, _, _ ->
                // Software: a hardware bitmap cannot be compressed back into JPEG.
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
            }
        }.getOrNull()
        if (decoded != null) return decoded
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
    }

    /** A Bitmap as JPEG bytes the rest of the app already knows how to shrink and send. */
    fun jpeg(bitmap: Bitmap, quality: Int = 95): ByteArray? = runCatching {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        out.toByteArray()
    }.getOrNull()
}
