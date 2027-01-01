package com.basira.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * One question about a frame: is there a person in it.
 *
 * EfficientDet-Lite0, the object detector with the COCO person class, run offline through the same
 * TFLite runtime the face detector already uses. It answers a count, and the app uses it to decide
 * what may be said about people. Measured here before it was wired in: a room with nobody 0, a dark
 * street 0, a page of text 0, a food table 0, two animals 0, a night crowd 12, a man carrying a boy
 * 2, silhouettes at a mall entrance 4.
 */
object People {

    private const val ASSET = "vision/people_lite0.tflite"
    private const val EDGE = 320
    private const val PERSON_CLASS = 0
    private const val THRESHOLD = 0.35f

    private var interpreter: Interpreter? = null
    private var shapesLogged: String? = null
    private val lock = Any()

    private fun open(context: Context): Interpreter? = synchronized(lock) {
        interpreter?.let { return it }
        val loaded = runCatching {
            val buffer = context.assets.openFd(ASSET).use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { stream ->
                    stream.channel.map(
                        FileChannel.MapMode.READ_ONLY,
                        descriptor.startOffset,
                        descriptor.declaredLength,
                    )
                }
            }
            Interpreter(buffer).also {
                interpreter = it
                Trace.event(context, "people: loaded asset=" + ASSET + " edge=" + EDGE + " threshold=" + THRESHOLD)
            }
        }.getOrNull()
        loaded
    }

    /** How many people the frame holds, or -1 when the detector could not run. */
    fun count(context: Context, jpeg: ByteArray): Int {
        val engine = open(context) ?: run {
            Trace.event(context, "people: not loaded, the asset or the runtime is missing: " + ASSET)
            return -1
        }
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            if (bounds.outWidth <= 0) return -1
            val sample = maxOf(1, minOf(bounds.outWidth, bounds.outHeight) / EDGE)
            val decoded = BitmapFactory.decodeByteArray(
                jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return -1
            val scaled = Bitmap.createScaledBitmap(decoded, EDGE, EDGE, true)
            if (scaled !== decoded) decoded.recycle()
            val input = ByteBuffer.allocateDirect(EDGE * EDGE * 3).order(ByteOrder.nativeOrder())
            val pixels = IntArray(EDGE * EDGE)
            scaled.getPixels(pixels, 0, EDGE, 0, 0, EDGE, EDGE)
            scaled.recycle()
            for (pixel in pixels) {
                input.put(((pixel shr 16) and 0xFF).toByte())
                input.put(((pixel shr 8) and 0xFF).toByte())
                input.put((pixel and 0xFF).toByte())
            }
            input.rewind()
            // The four outputs in the order the model declares them: boxes [1,25,4],
            // classes [1,25], scores [1,25], count [1]. Their shapes are logged once, so a model
            // that ever swaps them shows up in his log instead of quietly answering zero.
            val boxes = Array(1) { Array(25) { FloatArray(4) } }
            val classes = Array(1) { FloatArray(25) }
            val scores = Array(1) { FloatArray(25) }
            val found = FloatArray(1)
            val count = engine.outputTensorCount
            if (count != 4) return -1
            val indices = (0 until count).map { engine.getOutputTensor(it).index() }
            val shapes = (0 until count).joinToString(",") { engine.getOutputTensor(it).shape().joinToString("x") }
            if (shapes != shapesLogged) {
                shapesLogged = shapes
                Trace.event(context, "people: outputs=" + shapes)
            }
            val outputs = HashMap<Int, Any>()
            outputs[indices[0]] = boxes
            outputs[indices[1]] = classes
            outputs[indices[2]] = scores
            outputs[indices[3]] = found
            if (outputs.size != 4) return -1
            engine.runForMultipleInputsOutputs(arrayOf(input), outputs)
            val total = found[0].toInt().coerceIn(0, 25)
            var people = 0
            for (i in 0 until total) {
                if (classes[0][i].toInt() == PERSON_CLASS && scores[0][i] >= THRESHOLD) people++
            }
            people
        }.getOrDefault(-1)
    }
}
