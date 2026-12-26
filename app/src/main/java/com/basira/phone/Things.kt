package com.basira.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.tensorflow.lite.Interpreter
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.sqrt

/**
 * His own things and places: the door of his house, his car, the pharmacy he stops at.
 *
 * A face has a detector to find it and a model trained on faces to recognise it. A thing has
 * neither, and it does not need them: he points the phone at the thing himself, so the whole frame
 * is the thing. What it does need is an image embedder, and this is the small MobileNet that was
 * shipped for the scene path and removed when the model took over describing: 1024 numbers per
 * image, compared by cosine.
 *
 * The name is his sentence, kept exactly as he said it: it is the label, not a category.
 */
object Things {

    /** A thing he taught the phone, with every photo of it that agreed. */
    data class Item(val id: String, val name: String, val embeddings: List<FloatArray>)

    /** What the matcher decided about one frame. */
    data class Match(val item: Item?, val score: Float, val runnerUp: Float, val side: String, val template: Int)

    const val ANNOUNCE = 0.72f
    const val MAYBE = 0.60f
    const val MIN_ANNOUNCE = 0.45f
    const val MIN_MAYBE = 0.35f
    const val STEP = 0.05f
    const val MARGIN = 0.05f
    const val KEY_ENABLED = "things_on"
    private const val KEY_ANNOUNCE = "things_announce"
    private const val KEY_MAYBE = "things_maybe"

    const val ASSET = "vision/mobilenet_v3_small.tflite"
    const val INPUT = 224
    const val DIMENSIONS = 1024

    private const val FILE = "things.bin"
    private const val KEY_ALIAS = "absar-things"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    /** Arabic for where the best-matching third of the frame sits. */
    const val RIGHT = "على يمينك"
    const val LEFT = "على يسارك"
    const val AHEAD = "قدّامك"

    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    /**
     * How a thing gets its name.
     *
     * Auto is the default and the honest one: the phone's recogniser is tried, and when it is
     * missing or answers in the wrong language the name is typed instead, in the field where his
     * screen reader's own dictation already works.
     */
    const val NAME_AUTO = "auto"
    const val NAME_VOICE = "voice"
    const val NAME_TYPE = "type"

    fun nameMode(context: Context): String {
        val saved = prefs(context).getString("thing_name_mode", NAME_AUTO)
        return if (saved == NAME_VOICE || saved == NAME_TYPE) saved else NAME_AUTO
    }

    fun setNameMode(context: Context, value: String) {
        prefs(context).edit().putString("thing_name_mode", value).apply()
        Trace.event(context, "things: name mode=" + value)
    }

    fun nextNameMode(current: String): String = when (current) {
        NAME_AUTO -> NAME_VOICE
        NAME_VOICE -> NAME_TYPE
        else -> NAME_AUTO
    }

    fun nameModeLabel(context: Context): String = when (nameMode(context)) {
        NAME_VOICE -> "صوت فقط"
        NAME_TYPE -> "كتابة فقط"
        else -> "تلقائي"
    }

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun announceThreshold(context: Context): Float =
        prefs(context).getFloat(KEY_ANNOUNCE, ANNOUNCE).coerceIn(MIN_ANNOUNCE, 0.98f)

    fun maybeThreshold(context: Context): Float =
        prefs(context).getFloat(KEY_MAYBE, MAYBE).coerceIn(MIN_MAYBE, announceThreshold(context))

    fun setAnnounceThreshold(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_ANNOUNCE, value.coerceIn(MIN_ANNOUNCE, 0.98f)).apply()
    }

    fun setMaybeThreshold(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_MAYBE, value.coerceIn(MIN_MAYBE, 0.98f)).apply()
    }

    // ---------------------------------------------------------------- the embedder

    private var interpreter: Interpreter? = null

    @Synchronized
    private fun model(context: Context): Interpreter? {
        interpreter?.let { return it }
        return runCatching {
            val bytes = context.assets.open(ASSET).use { it.readBytes() }
            val buffer = java.nio.ByteBuffer.allocateDirect(bytes.size).order(java.nio.ByteOrder.nativeOrder())
            buffer.put(bytes).rewind()
            Interpreter(buffer, Interpreter.Options().apply { setNumThreads(2) }).also {
                interpreter = it
                Trace.event(context, "things: embedder loaded " + ASSET)
            }
        }.getOrElse { failure ->
            Trace.event(context, "things: embedder failed " + failure.javaClass.simpleName)
            null
        }
    }

    /**
     * The numbers for one image.
     *
     * The input is scaled the way MediaPipe scaled it, (value - 127.5) / 127.5: measured on real
     * photos, this separation is what makes the same thing score 0.84 or more against itself.
     */
    @Synchronized
    fun embed(context: Context, bitmap: Bitmap): FloatArray? {
        val net = model(context) ?: return null
        val scaled = Bitmap.createScaledBitmap(bitmap, INPUT, INPUT, true)
        val pixels = IntArray(INPUT * INPUT)
        scaled.getPixels(pixels, 0, INPUT, 0, 0, INPUT, INPUT)
        if (scaled !== bitmap) scaled.recycle()
        val input = java.nio.ByteBuffer.allocateDirect(4 * INPUT * INPUT * 3)
            .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
        for (pixel in pixels) {
            input.put(((pixel shr 16 and 0xFF) - 127.5f) / 127.5f)
            input.put(((pixel shr 8 and 0xFF) - 127.5f) / 127.5f)
            input.put(((pixel and 0xFF) - 127.5f) / 127.5f)
        }
        input.rewind()
        val output = Array(1) { FloatArray(DIMENSIONS) }
        return runCatching {
            net.run(input, output)
            normalise(output[0])
        }.getOrNull()
    }

    fun embed(context: Context, jpeg: ByteArray): FloatArray? {
        val bitmap = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull() ?: return null
        val vector = embed(context, bitmap)
        bitmap.recycle()
        return vector
    }

    private fun normalise(vector: FloatArray): FloatArray {
        var sum = 0.0
        for (value in vector) sum += value.toDouble() * value
        val length = sqrt(sum).toFloat()
        if (length <= 0f) return vector
        for (index in vector.indices) vector[index] /= length
        return vector
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var sum = 0f
        for (index in a.indices) sum += a[index] * b[index]
        return sum
    }

    // ---------------------------------------------------------------- matching

    /**
     * The best thing in this frame, with where it sits.
     *
     * The frame is also looked at in three overlapping thirds: the same whole-frame embedding
     * cannot say where the thing is, and a thing on the right has to be announced on the right. The
     * third with the best score decides the side, and it is only used when it beats the whole frame.
     */
    fun match(context: Context, jpeg: ByteArray, items: List<Item> = things(context)): Match? {
        if (items.isEmpty()) return null
        val whole = embed(context, jpeg) ?: return null
        var best: Item? = null
        var bestScore = -1f
        var runnerUp = -1f
        var bestTemplate = -1
        for (item in items) {
            for ((index, template) in item.embeddings.withIndex()) {
                val score = cosine(whole, template)
                if (score > bestScore) {
                    runnerUp = bestScore
                    bestScore = score
                    best = item
                    bestTemplate = index
                } else if (score > runnerUp) {
                    runnerUp = score
                }
            }
        }
        if (best == null) return null
        val side = sideOf(context, jpeg, best) ?: AHEAD
        return Match(best, bestScore, runnerUp.coerceAtLeast(0f), side, bestTemplate)
    }

    /** Which third of the frame the thing is in, from the thirds themselves. */
    private fun sideOf(context: Context, jpeg: ByteArray, item: Item): String? {
        val bitmap = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull() ?: return null
        val width = bitmap.width
        val height = bitmap.height
        // Overlapping thirds, so a thing on a boundary is not lost between two of them.
        val cuts = listOf(
            LEFT to Triple(0, (width * 0.45f).toInt(), width / 2),
            AHEAD to Triple((width * 0.25f).toInt(), (width * 0.75f).toInt(), width / 2),
            RIGHT to Triple((width * 0.55f).toInt(), width, width / 2),
        )
        var bestSide: String? = null
        var bestScore = -1f
        for ((name, box) in cuts) {
            val left = box.first.coerceIn(0, width - 1)
            val right = box.second.coerceIn(left + 1, width)
            val crop = runCatching { Bitmap.createBitmap(bitmap, left, 0, right - left, height) }.getOrNull() ?: continue
            val vector = embed(context, crop)
            if (crop !== bitmap) crop.recycle()
            if (vector == null) continue
            for (template in item.embeddings) {
                val score = cosine(vector, template)
                if (score > bestScore) {
                    bestScore = score
                    bestSide = name
                }
            }
        }
        bitmap.recycle()
        return bestSide
    }

    // ---------------------------------------------------------------- storage

    private fun file(context: Context): File = File(context.filesDir, FILE)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    @Synchronized
    fun things(context: Context): List<Item> {
        val target = file(context)
        if (!target.isFile) return emptyList()
        return runCatching {
            val bytes = target.readBytes()
            if (bytes.size < 13) return emptyList()
            val nonce = bytes.copyOfRange(0, 12)
            val body = bytes.copyOfRange(12, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, nonce))
            decode(cipher.doFinal(body))
        }.getOrElse { failure ->
            Trace.event(context, "things: cannot read " + failure.javaClass.simpleName)
            emptyList()
        }
    }

    @Synchronized
    fun save(context: Context, items: List<Item>) {
        runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val body = cipher.doFinal(encode(items))
            val out = java.io.ByteArrayOutputStream()
            out.write(cipher.iv)
            out.write(body)
            file(context).writeBytes(out.toByteArray())
            Trace.event(context, "things: saved count=" + items.size)
        }.onFailure { Trace.event(context, "things: save failed " + it.javaClass.simpleName) }
    }

    fun add(context: Context, item: Item) {
        val list = things(context).toMutableList()
        list.add(item)
        save(context, list)
    }

    fun remove(context: Context, id: String) {
        save(context, things(context).filterNot { it.id == id })
    }

    private fun encode(items: List<Item>): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        val out = java.io.DataOutputStream(bytes)
        out.writeInt(1)
        out.writeInt(items.size)
        for (item in items) {
            out.writeUTF(item.id)
            out.writeUTF(item.name)
            out.writeInt(item.embeddings.size)
            for (vector in item.embeddings) {
                out.writeInt(vector.size)
                for (value in vector) out.writeFloat(value)
            }
        }
        out.flush()
        return bytes.toByteArray()
    }

    private fun decode(bytes: ByteArray): List<Item> {
        val input = java.io.DataInputStream(bytes.inputStream())
        input.readInt()
        val count = input.readInt()
        val items = ArrayList<Item>(count)
        repeat(count) {
            val id = input.readUTF()
            val name = input.readUTF()
            val templates = input.readInt()
            val embeddings = ArrayList<FloatArray>(templates)
            repeat(templates) {
                val size = input.readInt()
                val vector = FloatArray(size)
                for (index in 0 until size) vector[index] = input.readFloat()
                embeddings.add(vector)
            }
            items.add(Item(id, name, embeddings))
        }
        return items
    }

    /** The one sentence for a match, with the side, and nothing when the phone is not sure. */
    fun line(context: Context, match: Match): String? {
        val item = match.item ?: return null
        val announce = announceThreshold(context)
        val sure = match.score >= announce && match.score - match.runnerUp >= MARGIN
        if (!sure) return null
        return item.name + "، " + match.side + "."
    }
}

/**
 * Two sounds that mean something before any word is spoken.
 *
 * A tone is faster than a sentence: it tells him "it is there" while the sentence is still being
 * built. It plays on the media stream the phone already uses, and it is released at once.
 */
object Tones {

    /** A single short beep: the search has started. */
    fun started(context: Context) = play(context, android.media.ToneGenerator.TONE_PROP_BEEP, 160)

    /** A double acknowledgement: it has been found. */
    fun found(context: Context) = play(context, android.media.ToneGenerator.TONE_PROP_ACK, 250)

    private fun play(context: Context, tone: Int, ms: Int) {
        runCatching {
            val generator = android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 85)
            generator.startTone(tone, ms)
            // The tone is short; the generator is freed on its own a moment later so the sentence
            // that follows is not cut.
            Thread {
                runCatching { Thread.sleep((ms + 250).toLong()) }
                runCatching { generator.release() }
            }.start()
        }.onFailure { Trace.event(context, "tones: failed " + it.javaClass.simpleName) }
    }
}
