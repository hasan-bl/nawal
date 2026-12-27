package com.basira.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaCodecList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * A measurement, and nothing else.
 *
 * Hassan asked for numbers instead of an opinion: how long JPEG takes to encode and decode at the
 * three sizes he uses, and how long HEIC takes to decode, on his own phone. One fixed image, five
 * runs each, the median reported with the fastest and the slowest, and the byte size of every format
 * at every size.
 *
 * What Android can and cannot do is part of the answer, and it is measured rather than assumed:
 * HEIC *decode* exists (ImageDecoder), HEIC *encode* has no public API - `Bitmap.CompressFormat` has
 * JPEG, PNG and WebP and nothing else - so whether this phone even has an HEVC encoder is asked of
 * MediaCodecList and reported. HEIC bytes can only come from the glasses, so the HEIC decode is
 * measured on a real glasses frame, against a JPEG of the same pixels for a fair comparison.
 *
 * Nothing here changes a setting, and no number leaves the phone: the table goes to the trace and a
 * short sentence goes to his ear.
 */
object Measure {

    private val SIZES = intArrayOf(196, 256, 512)
    private const val RUNS = 5
    private const val QUALITY = 90

    /** One measurement: median first, then the fastest and the slowest. */
    data class Timed(val median: Double, val min: Double, val max: Double, val bytes: Int) {
        fun ms(): String = fmt(median) + "/" + fmt(min) + "/" + fmt(max)
    }

    private fun fmt(value: Double): String {
        val rounded = kotlin.math.round(value * 10.0) / 10.0
        return rounded.toString()
    }

    /**
     * Runs the whole measurement and writes it to the trace.
     *
     * [phone] is a fixed JPEG from the phone camera; [heic] is one frame from the glasses when they
     * are connected, and null when they are not.
     */
    suspend fun run(context: Context, phone: ByteArray, heic: ByteArray?): List<String> =
        withContext(Dispatchers.Default) {
            val lines = mutableListOf<String>()
            val encoder = hevcEncoder()
            // Every line of one run carries the same id, so five identical sentences in a log are
            // five runs and not one run logged five times.
            val run = "measure[" + (System.currentTimeMillis() % 100000L) + "]: "
            lines += run + "source jpeg=" + phone.size + " bytes heic=" +
                (heic?.size?.toString() ?: "none") + " runs=" + RUNS +
                " (median/min/max ms, size is the long edge)"
            lines += run + "hevc_encoder=" + encoder
            lines += run + "size | jpeg_dec | jpeg_enc | jpeg_bytes | heic_dec | heic_bytes"
            var jpegDecodeTotal = 0.0
            for (size in SIZES) {
                val jpeg = Photo.shrink(phone, size, QUALITY)
                if (jpeg.isEmpty()) {
                    lines += run + "size=" + size + " skipped, the frame could not be scaled"
                    continue
                }
                val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                if (bitmap == null) {
                    lines += run + "size=" + size + " skipped, jpeg decode failed"
                    continue
                }
                val jpegDecode = time(RUNS) { decodeWidth(jpeg) }
                val jpegEncode = time(RUNS) { encodeSize(bitmap, Bitmap.CompressFormat.JPEG) }
                jpegDecodeTotal += jpegDecode.median
                lines += run + "size=" + size +
                    " jpeg_dec=" + jpegDecode.ms() +
                    " jpeg_enc=" + jpegEncode.ms() +
                    // The byte size is the encoded frame itself, measured once, never taken from
                    // a timing result: that is how it came out as the pixel width before.
                    " jpeg_bytes=" + jpeg.size +
                    " pixels=" + bitmap.width + "x" + bitmap.height
                bitmap.recycle()
            }
            // The fair decode comparison: the same pixels, once as JPEG and once as the glasses' HEIC.
            if (heic != null) {
                val bitmap = Images.bitmap(heic)
                if (bitmap == null) {
                    lines += run + "heic skipped, the frame could not be decoded"
                } else {
                    val samePixels = Images.jpeg(bitmap)
                    val heicDecode = time(RUNS) { decodeWidth(heic) }
                    val jpegDecode = if (samePixels != null) time(RUNS) { decodeWidth(samePixels) } else null
                    lines += run + "native pixels=" + bitmap.width + "x" + bitmap.height +
                        " heic_dec=" + heicDecode.ms() +
                        " heic_bytes=" + heic.size +
                        " jpeg_same_pixels_dec=" + (jpegDecode?.ms() ?: "n/a") +
                        " jpeg_same_pixels_bytes=" + (samePixels?.size ?: -1)
                    lines += run + "totals jpeg_dec_sizes=" + fmt(jpegDecodeTotal) +
                        " heic_dec_native=" + fmt(heicDecode.median) +
                        " jpeg_dec_native=" + fmt(jpegDecode?.median ?: 0.0)
                    bitmap.recycle()
                }
            } else {
                lines += run + "heic skipped, the glasses are not connected"
            }
            for (line in lines) Trace.event(context, line)
            lines
        }

    /** The one Arabic sentence he hears: which format is faster, and by how much. */
    fun summary(lines: List<String>): String {
        val totals = lines.lastOrNull { it.contains("totals jpeg_dec_sizes=") }
            ?: return "القياس تمّ، لكن المقارنة لم تكتمل لأن النظارة غير متصلة."
        // Each value ends at the space: trimming the rest of the line left "9.4 jpeg_dec_native=9.3"
        // and toDoubleOrNull returned null, which is why the sentence said "incomplete" every time.
        val heic = totals.substringAfter("heic_dec_native=").substringBefore(' ').trim().toDoubleOrNull()
        val jpeg = totals.substringAfter("jpeg_dec_native=").substringBefore(' ').trim().toDoubleOrNull()
        if (heic == null || jpeg == null || heic <= 0.0 || jpeg <= 0.0) {
            return "القياس تمّ، لكن المقارنة لم تكتمل."
        }
        val faster = if (jpeg <= heic) "JPEG" else "HEIC"
        val gap = kotlin.math.round(kotlin.math.abs(jpeg - heic) * 10.0) / 10.0
        val encoder = if (lines.any { it.contains("hevc_encoder=missing") }) {
            "وترميز HEIC غير متاح في أندرويد أصلاً، وليس في هذا الهاتف وحده."
        } else {
            "وترميز HEIC غير متاح في أندرويد، وإن كان للهاتف مُرمِّز HEVC."
        }
        return "فك " + faster + " أسرع بـ" + gap + " ملي ثانية لنفس البكسلات. " + encoder
    }

    /** Whether this phone has an HEVC encoder at all: asked, not assumed. */
    private fun hevcEncoder(): String = runCatching {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val present = codecs.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals("video/hevc", ignoreCase = true) }
        }
        if (present) "present" else "missing"
    }.getOrDefault("unknown")

    private fun decodeWidth(bytes: ByteArray): Int {
        val bitmap = runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }.getOrNull() ?: runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
        val width = bitmap?.width ?: 0
        bitmap?.recycle()
        return width
    }

    private fun encodeSize(bitmap: Bitmap, format: Bitmap.CompressFormat): Int = runCatching {
        val out = ByteArrayOutputStream()
        if (bitmap.compress(format, QUALITY, out)) out.size() else 0
    }.getOrDefault(0)

    /** Median, fastest and slowest of [runs] calls in milliseconds, with the last result's size. */
    private inline fun time(runs: Int, block: () -> Int): Timed {
        val samples = DoubleArray(runs)
        var last = 0
        for (i in 0 until runs) {
            val started = System.nanoTime()
            last = block()
            samples[i] = (System.nanoTime() - started) / 1_000_000.0
        }
        val sorted = samples.sortedArray()
        val median = if (runs % 2 == 1) sorted[runs / 2] else (sorted[runs / 2 - 1] + sorted[runs / 2]) / 2.0
        return Timed(median, sorted.first(), sorted.last(), last)
    }
}
