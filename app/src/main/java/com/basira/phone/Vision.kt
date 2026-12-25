package com.basira.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The visual side of 2.7.0: a face is found, squared up, and turned into 192 numbers, on the phone.
 *
 * Two models and one runtime. BlazeFace finds faces and their eyes, MobileFaceNet turns an aligned
 * 112x112 crop into a vector. Both run on the LiteRT interpreter that already ships with the scene
 * model, so the app has exactly one native runtime instead of two. Nothing is written anywhere and
 * no photo is kept.
 *
 * Not style choices:
 *  - Pixels are normalised as (value - 127.5) / 128. Fed raw 0..255, every face looks alike and
 *    every name is wrong with full confidence.
 *  - The detection maths here is MediaPipe's SSD anchor decoding, reimplemented so the app does not
 *    need MediaPipe's native library at all. Its output is checked by unit tests.
 */
object Vision {
    const val DETECTOR_ASSET = "vision/blaze_face_short_range.tflite"
    const val EMBEDDER_ASSET = "vision/mobilefacenet_112_192.tflite"

    const val FACE = 112
    const val MAX_EDGE = 640
    const val INPUT = 128
    const val ANCHORS = 896
    const val VALUES_PER_ANCHOR = 16
    const val DETECT_SCORE = 0.5f
    const val NMS_IOU = 0.3f
    const val DIMENSIONS = 192

    // The 112x112 template MobileFaceNet was trained on, using the eyes only: their midpoint and
    // the distance between them are symmetric, so a left/right mix-up cannot mirror the face.
    private const val EYE_MID_X = 55.91f
    private const val EYE_MID_Y = 51.60f
    private const val EYE_DISTANCE = 35.24f

    class Face(val box: Box, val embedding: FloatArray, val score: Float = 0f)

    /** A box in pixels. Plain numbers, not RectF, so the maths can be unit-tested off a phone. */
    class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    /** One frame's worth of faces, how long it took, and what went wrong if nothing was found. */
    class Frame(val faces: List<Face>, val ms: Long, val note: String = "", val width: Int = 0, val height: Int = 0)

    /** One raw detection, in bitmap pixels. */
    class Detected(val box: Box, val score: Float, val points: List<PointF>)

    @Volatile private var blaze: Interpreter? = null
    @Volatile private var embedder: Interpreter? = null

    private fun blaze(context: Context): Interpreter {
        blaze?.let { return it }
        val created = Interpreter(load(context, DETECTOR_ASSET), Interpreter.Options().setNumThreads(1))
        blaze = created
        val inputs = created.getInputTensor(0).shape().joinToString("x")
        val outputs = (0 until created.outputTensorCount)
            .joinToString(" ") { index -> created.getOutputTensor(index).shape().joinToString("x") }
        Trace.event(
            context,
            "faces: detector ready asset=" + DETECTOR_ASSET + " size=" + assetSize(context, DETECTOR_ASSET) +
                " input=" + inputs + " outputs=" + outputs,
        )
        return created
    }

    private fun embedder(context: Context): Interpreter {
        embedder?.let { return it }
        val created = Interpreter(load(context, EMBEDDER_ASSET), Interpreter.Options().setNumThreads(1))
        embedder = created
        val shape = created.getInputTensor(0).shape().joinToString("x")
        Trace.event(
            context,
            "faces: embedder ready input=" + shape + " type=" + created.getInputTensor(0).dataType() +
                " asset=" + EMBEDDER_ASSET + " size=" + assetSize(context, EMBEDDER_ASSET),
        )
        return created
    }

    /** The size of the file actually inside the APK: proof that the asset shipped uncompressed. */
    fun assetSize(context: Context, asset: String): Long = runCatching {
        context.assets.openFd(asset).use { it.declaredLength }
    }.getOrElse { failure ->
        Trace.event(context, "faces: asset unreadable " + asset + " " + failure.javaClass.simpleName)
        -1L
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
            Trace.event(context, "faces: detect failed " + failure.javaClass.name + ": " + (failure.message ?: "").take(80))
            bitmap.recycle()
            return Frame(emptyList(), System.currentTimeMillis() - started, "detect")
        }
        if (found.isEmpty()) {
            bitmap.recycle()
            return Frame(emptyList(), System.currentTimeMillis() - started)
        }
        val faces = ArrayList<Face>(found.size)
        for (candidate in found) {
            val aligned = try {
                align(bitmap, candidate.points)
            } catch (failure: Throwable) {
                null
            }
            if (aligned == null) continue
            val vector = try {
                embed(context, aligned)
            } catch (failure: Throwable) {
                Trace.event(context, "faces: embed failed " + failure.javaClass.name + ": " + (failure.message ?: "").take(80))
                null
            }
            aligned.recycle()
            if (vector != null) faces.add(Face(candidate.box, vector, candidate.score))
        }
        bitmap.recycle()
        return Frame(faces, System.currentTimeMillis() - started, "", bitmap.width, bitmap.height)
    }

    /** BlazeFace: 128x128 in, 896 anchor predictions out, decoded and thinned. */
    private fun detect(context: Context, bitmap: Bitmap): List<Detected> {
        val interpreter = blaze(context)
        val square = Bitmap.createScaledBitmap(bitmap, INPUT, INPUT, true)
        val pixels = IntArray(INPUT * INPUT)
        square.getPixels(pixels, 0, INPUT, 0, 0, INPUT, INPUT)
        if (square !== bitmap) square.recycle()
        val floats = interpreter.getInputTensor(0).dataType() == DataType.FLOAT32
        val bytes = if (floats) INPUT * INPUT * 3 * 4 else INPUT * INPUT * 3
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
        // Every output gets a buffer of its own real shape, read from the interpreter: the boxes
        // are [1,896,16] and the scores are [1,896,1], and a buffer of the wrong shape makes TFLite
        // throw "Cannot copy from a TensorFlowLite tensor". The shape decides which is which, never
        // the order the model happens to list them in.
        var boxes: Array<Array<FloatArray>>? = null
        var scores: Array<Array<FloatArray>>? = null
        val outputs = HashMap<Int, Any>()
        for (index in 0 until interpreter.outputTensorCount) {
            val tensor = interpreter.getOutputTensor(index)
            val shape = tensor.shape()
            val last = if (shape.isEmpty()) 0 else shape[shape.size - 1]
            Trace.event(
                context,
                "faces: output " + index + " shape=" + shape.joinToString("x") + " type=" + tensor.dataType(),
            )
            if (tensor.dataType() != DataType.FLOAT32) {
                Trace.event(context, "faces: output " + index + " is not float32, cannot read it")
                return emptyList()
            }
            if (shape.size != 3) {
                Trace.event(context, "faces: output " + index + " has rank " + shape.size)
                return emptyList()
            }
            val buffer = Array(shape[0]) { Array(shape[1]) { FloatArray(shape[2]) } }
            outputs[index] = buffer
            if (last >= VALUES_PER_ANCHOR) boxes = buffer else if (last == 1) scores = buffer
        }
        val boxTensor = boxes
        val scoreTensor = scores
        if (boxTensor == null || scoreTensor == null) {
            Trace.event(context, "faces: outputs are not the two this model should have")
            return emptyList()
        }
        interpreter.runForMultipleInputsOutputs(arrayOf<Any>(buffer), outputs)
        val box = boxTensor[0]
        val score = scoreTensor[0]
        var rawMax = -1e9f
        for (row in score) if (row.isNotEmpty() && row[0] > rawMax) rawMax = row[0]
        // Measured on the file itself: these are logits (from -181 to 3.0), so sigmoid is always
        // the right activation. Guessing by magnitude got it wrong on a two-face frame once.
        val logits = true
        val anchors = anchors()
        val candidates = ArrayList<Detected>()
        for (index in 0 until min(box.size, min(score.size, anchors.size))) {
            val raw = if (score[index].isEmpty()) 0f else score[index][0]
            val probability = if (logits) sigmoid(raw) else raw
            if (probability < DETECT_SCORE) continue
            val values = box[index]
            if (values.size < VALUES_PER_ANCHOR) continue
            val anchor = anchors[index]
            val cx = values[0] / INPUT + anchor[0]
            val cy = values[1] / INPUT + anchor[1]
            val w = values[2] / INPUT
            val h = values[3] / INPUT
            if (w <= 0f || h <= 0f) continue
            val boxRect = Box(
                (cx - w / 2f) * bitmap.width,
                (cy - h / 2f) * bitmap.height,
                (cx + w / 2f) * bitmap.width,
                (cy + h / 2f) * bitmap.height,
            )
            val points = ArrayList<PointF>(6)
            for (keypoint in 0 until 6) {
                val offset = 4 + keypoint * 2
                if (offset + 1 >= values.size) break
                val px = (values[offset] / INPUT + anchor[0]) * bitmap.width
                val py = (values[offset + 1] / INPUT + anchor[1]) * bitmap.height
                points.add(PointF(px, py))
            }
            candidates.add(Detected(boxRect, probability, points))
        }
        var maxScore = 0f
        for (candidate in candidates) if (candidate.score > maxScore) maxScore = candidate.score
        // Echoes of the same face are usually much weaker than the face itself.
        val above = candidates.filter { it.score >= 0.6f * maxScore }
        // A box smaller than a fortieth of the frame is not a person in front of him.
        val floor = 0.04f * INPUT * INPUT
        val sized = above.filter { it.box.width * it.box.height >= floor }
        val kept = thin(sized, NMS_IOU)
        Trace.event(
            context,
            "faces: raw=" + candidates.size + " max=" + rawMax + " max_p=" + maxScore +
                " above06=" + above.size + " after_area=" + sized.size + " kept=" + kept.size,
        )
        return kept
    }

    /** Keeps the best box of each group that overlaps: one face, one detection. */
    fun thin(candidates: List<Detected>, iou: Float): List<Detected> {
        val sorted = candidates.sortedByDescending { it.score }
        val kept = ArrayList<Detected>()
        for (candidate in sorted) {
            var overlaps = false
            for (other in kept) {
                if (overlap(candidate.box, other.box) > iou) {
                    overlaps = true
                    break
                }
            }
            if (!overlaps) kept.add(candidate)
        }
        return kept
    }

    fun overlap(first: Box, second: Box): Float {
        val left = max(first.left, second.left)
        val top = max(first.top, second.top)
        val right = min(first.right, second.right)
        val bottom = min(first.bottom, second.bottom)
        if (right <= left || bottom <= top) return 0f
        val intersection = (right - left) * (bottom - top)
        val union = first.width * first.height + second.width * second.height - intersection
        if (union <= 0f) return 0f
        return intersection / union
    }

    fun sigmoid(value: Float): Float = (1.0 / (1.0 + exp(-value.toDouble()))).toFloat()

    /**
     * BlazeFace's 896 anchors: four feature maps of 16, 8, 8 and 8 cells, two anchors per cell, all
     * square and fixed in size, which is what the model was trained with.
     */
    fun anchors(input: Int = INPUT): Array<FloatArray> {
        val strides = intArrayOf(8, 16, 16, 16)
        val minScale = 0.1484375f
        val maxScale = 0.75f
        val layers = strides.size
        val list = ArrayList<FloatArray>(ANCHORS)
        for (layer in 0 until layers) {
            val stride = strides[layer]
            val cells = (input + stride - 1) / stride
            for (y in 0 until cells) {
                for (x in 0 until cells) {
                    for (anchor in 0 until 2) {
                        list.add(
                            floatArrayOf(
                                (x + 0.5f) / cells,
                                (y + 0.5f) / cells,
                            ),
                        )
                    }
                }
            }
        }
        return list.toTypedArray()
    }

    /**
     * A similarity transform: the eyes are moved to the template's eye midpoint, levelled, and
     * scaled so the distance between them matches the template.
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

    /** Biggest face first: the one nearest the phone is the one he means. */
    fun bySize(faces: List<Face>): List<Face> = faces.sortedByDescending { it.box.width * it.box.height }

    /** The face the detector believes in most: the one that gets the name. */
    fun byScore(faces: List<Face>): List<Face> = faces.sortedByDescending { it.score }

    /**
     * A detection whose centre is outside the frame is not a person standing in front of him: on a
     * tight portrait the detector fires a few boxes on the edges, and counting those as faces is
     * what made enrolment say «أرى أكثر من وجه» in front of one person.
     */
    fun insideFrame(face: Face, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return true
        val cx = (face.box.left + face.box.right) / 2f / width
        val cy = (face.box.top + face.box.bottom) / 2f / height
        return cx in 0.05f..0.95f && cy in 0.05f..0.95f
    }

    /**
     * Two faces are two people only when they are close in size and their centres are far apart.
     * Measured on real photographs: one face gives centres 0.005 to 0.25 of the frame apart, two
     * faces side by side give 0.50, so the line sits at 0.4.
     */
    fun twoPeople(first: Face, second: Face, imageWidth: Int, imageHeight: Int): Boolean {
        val a = first.box.width * first.box.height
        val b = second.box.width * second.box.height
        if (a <= 0f || b <= 0f || imageWidth <= 0) return false
        val ratio = max(a, b) / min(a, b)
        if (ratio < 0.6f || ratio > 1.6f) return false
        val dx = (first.box.left + first.box.right) / 2f - (second.box.left + second.box.right) / 2f
        val dy = (first.box.top + first.box.bottom) / 2f - (second.box.top + second.box.bottom) / 2f
        val distance = sqrt(dx * dx + dy * dy)
        return distance > imageWidth * 0.4f
    }

    /** The faces worth counting: inside the frame, biggest first. */
    fun realFaces(faces: List<Face>, width: Int, height: Int): List<Face> {
        val inside = faces.filter { insideFrame(it, width, height) }
        return bySize(if (inside.isEmpty()) faces else inside)
    }

    fun area(face: Face): Float = face.box.width * face.box.height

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
        runCatching { blaze?.close() }
        runCatching { embedder?.close() }
        blaze = null
        embedder = null
    }
}
