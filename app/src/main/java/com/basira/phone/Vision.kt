package com.basira.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * The visual side of 2.7.0: a face is found, squared up, and turned into 192 numbers, on the phone.
 *
 * Two models, both from the 2.7.0 design: BlazeFace finds a face and its eyes; MobileFaceNet turns
 * an aligned 112x112 crop into a vector. Nothing is written anywhere and no photo is kept.
 *
 * Two things here are not style choices:
 *  - Every MPImage and every result is closed in the same call that opened it. A frame leaks tens of
 *    megabytes of native memory otherwise and the app dies after a few minutes.
 *  - The pixels are normalised as (value - 127.5) / 128 before they reach MobileFaceNet. Fed raw
 *    0..255, every face looks alike and every name is wrong with full confidence.
 */
object Vision {
    const val DETECTOR_ASSET = "vision/blaze_face_short_range.tflite"
    const val EMBEDDER_ASSET = "vision/mobilefacenet_112_192.tflite"

    const val FACE = 112
    const val MAX_EDGE = 640
    const val DETECT_CONFIDENCE = 0.5f
    const val DIMENSIONS = 192

    // The 112x112 template MobileFaceNet was trained on, using the eyes only: their midpoint and
    // the distance between them are symmetric, so a left/right mix-up cannot mirror the face.
    private const val EYE_MID_X = 55.91f
    private const val EYE_MID_Y = 51.60f
    private const val EYE_DISTANCE = 35.24f

    class Face(val box: RectF, val embedding: FloatArray)

    /** One frame's worth of faces, how long it took, and what went wrong if nothing was found. */
    class Frame(val faces: List<Face>, val ms: Long, val note: String = "")

    @Volatile private var detector: FaceDetector? = null
    @Volatile private var embedder: Interpreter? = null

    /** One detector and one interpreter for the whole process: they are expensive and thread-safe
     *  enough for the single visual thread that uses them. */
    private fun detector(context: Context): FaceDetector {
        detector?.let { return it }
        val options = FaceDetector.FaceDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(DETECTOR_ASSET).build())
            .setRunningMode(RunningMode.IMAGE)
            .setMinDetectionConfidence(DETECT_CONFIDENCE)
            .build()
        val created = FaceDetector.createFromOptions(context, options)
        detector = created
        Trace.event(context, "faces: detector ready")
        return created
    }

    private fun embedder(context: Context): Interpreter {
        embedder?.let { return it }
        val created = Interpreter(load(context, EMBEDDER_ASSET), Interpreter.Options().setNumThreads(1))
        embedder = created
        val shape = created.getInputTensor(0).shape().joinToString("x")
        Trace.event(context, "faces: embedder ready input=" + shape + " type=" + created.getInputTensor(0).dataType())
        return created
    }

    private fun load(context: Context, asset: String): ByteBuffer {
        context.assets.openFd(asset).use { fd ->
            FileInputStream(fd.fileDescriptor).use { input ->
                val mapped = input.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                return mapped.order(ByteOrder.nativeOrder())
            }
        }
    }

    /** A JPEG at no more than 640 on its long edge: enough for a face, cheap to decode. */
    fun decode(jpeg: ByteArray, maxEdge: Int = MAX_EDGE): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
    }

    /** The whole face path for one JPEG. Called on the single visual thread, never from the UI. */
    @Synchronized
    fun analyse(context: Context, jpeg: ByteArray): Frame {
        val started = System.currentTimeMillis()
        val bitmap = decode(jpeg)
            ?: return Frame(emptyList(), System.currentTimeMillis() - started, "decode")
        val found = try {
            detect(context, bitmap)
        } catch (failure: Throwable) {
            Trace.event(context, "faces: detect failed " + failure.javaClass.simpleName)
            return Frame(emptyList(), System.currentTimeMillis() - started, "detect")
        }
        if (found.isEmpty()) {
            bitmap.recycle()
            return Frame(emptyList(), System.currentTimeMillis() - started)
        }
        val faces = ArrayList<Face>(found.size)
        for (candidate in found) {
            val aligned = try {
                align(bitmap, candidate.second)
            } catch (failure: Throwable) {
                null
            }
            if (aligned == null) continue
            val vector = try {
                embed(context, aligned)
            } catch (failure: Throwable) {
                Trace.event(context, "faces: embed failed " + failure.javaClass.simpleName)
                null
            }
            aligned.recycle()
            if (vector != null) faces.add(Face(candidate.first, vector))
        }
        bitmap.recycle()
        return Frame(faces, System.currentTimeMillis() - started)
    }

    /** Detections with their six keypoints, in bitmap pixels. */
    private fun detect(context: Context, bitmap: Bitmap): List<Pair<RectF, List<PointF>>> {
        val image = BitmapImageBuilder(bitmap).build()
        try {
            val result = detector(context).detect(image)
            val boxes = ArrayList<Pair<RectF, List<PointF>>>(result.detections().size)
            for (detection in result.detections()) {
                // Six keypoints: two eyes, nose tip, mouth centre, two ears. Empty is possible.
                val points = detection.keypoints().orElse(emptyList()).map { keypoint ->
                    PointF(keypoint.x() * bitmap.width, keypoint.y() * bitmap.height)
                }
                boxes.add(detection.boundingBox() to points)
            }
            return boxes
        } finally {
            // The result holds no native handle; the image does, and one leaked image per frame is
            // how this app would die after a few minutes of continuous use.
            runCatching { image.close() }
        }
    }

    /**
     * A similarity transform: the eyes are moved to the template's eye midpoint, levelled, and
     * scaled so the distance between them matches the template. Roll, distance and position are the
     * three things that ruin a face vector; this removes all three without needing the mouth.
     */
    private fun align(bitmap: Bitmap, points: List<PointF>): Bitmap? {
        if (points.size < 2) return null
        val first = points[0]
        val second = points[1]
        val dx = (second.x - first.x).toDouble()
        val dy = (second.y - first.y).toDouble()
        val distance = sqrt(dx * dx + dy * dy)
        if (distance < 8.0) return null
        val scale = (EYE_DISTANCE / distance).toFloat()
        val angle = (-Math.toDegrees(atan2(dy, dx))).toFloat()
        val midX = (first.x + second.x) / 2f
        val midY = (first.y + second.y) / 2f
        val matrix = Matrix()
        matrix.postTranslate(-midX, -midY)
        matrix.postRotate(angle)
        matrix.postScale(scale, scale)
        matrix.postTranslate(EYE_MID_X, EYE_MID_Y)
        val out = Bitmap.createBitmap(FACE, FACE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }

    /** 112x112 in, 192 numbers out, normalised so a cosine is a plain dot product. */
    private fun embed(context: Context, face: Bitmap): FloatArray? {
        val interpreter = embedder(context)
        val input = interpreter.getInputTensor(0)
        val shape = input.shape()
        if (shape.size != 4 || shape[1] != FACE || shape[2] != FACE || shape[3] != 3) {
            Trace.event(context, "faces: unexpected input " + shape.joinToString("x"))
            return null
        }
        val pixels = IntArray(FACE * FACE)
        face.getPixels(pixels, 0, FACE, 0, 0, FACE, FACE)
        val floats = input.dataType() == DataType.FLOAT32
        val bytes = if (floats) FACE * FACE * 3 * 4 else FACE * FACE * 3
        val buffer = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        if (floats) {
            val sink = buffer.asFloatBuffer()
            for (pixel in pixels) {
                sink.put(((pixel shr 16 and 0xFF) - 127.5f) / 128f)
                sink.put(((pixel shr 8 and 0xFF) - 127.5f) / 128f)
                sink.put(((pixel and 0xFF) - 127.5f) / 128f)
            }
            sink.rewind()
        } else {
            for (pixel in pixels) {
                buffer.put((pixel shr 16 and 0xFF).toByte())
                buffer.put((pixel shr 8 and 0xFF).toByte())
                buffer.put((pixel and 0xFF).toByte())
            }
            buffer.rewind()
        }
        val size = interpreter.getOutputTensor(0).shape().last()
        if (size != DIMENSIONS) Trace.event(context, "faces: output " + size + " not " + DIMENSIONS)
        val output = Array(1) { FloatArray(size) }
        interpreter.run(buffer, output)
        return normalise(output[0])
    }

    fun normalise(vector: FloatArray): FloatArray {
        var sum = 0.0
        for (value in vector) sum += value.toDouble() * value
        if (sum <= 0.0) return vector
        val length = Math.sqrt(sum).toFloat()
        for (index in vector.indices) vector[index] = vector[index] / length
        return vector
    }

    /** Release the models. Not needed in normal use; the process owns them. */
    @Synchronized
    fun close() {
        runCatching { detector?.close() }
        runCatching { embedder?.close() }
        detector = null
        embedder = null
    }
}
