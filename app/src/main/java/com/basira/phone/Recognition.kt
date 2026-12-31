package com.basira.phone

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The people he knows, kept on the phone and nowhere else.
 *
 * One encrypted file, one key in the Android Keystore, no photos. Matching is a cosine comparison
 * of face embeddings with the thresholds the design fixed, so a name is only spoken when the phone
 * is actually sure, and a maybe is spoken as a maybe.
 */
object Recognition {
    // Thresholds from the 2.7.0 design. Constants on purpose: they are a decision, not a setting.
    // 0.68, not 0.72: this 192-dim file has never been measured on his phone, and a threshold set
    // for a model nobody measured can mean he is never recognised at all. The final number comes
    // from 5 people x 3 photos plus 100 frames of strangers at a 1% false-accept rate.
    // Defaults, and the numbers are a setting now, not a law: his face scored lower than these on
    // his own phone, and the only measurement that counts is the one taken there.
    // 2.11.46: lowered once more on his word, because his face rarely matched at 0.60/0.50.
    // Every match is logged with its score, so a name that starts landing on the wrong person is
    // visible in the log and the number can go back up with evidence instead of guesswork.
    const val ANNOUNCE = 0.52f
    const val MAYBE = 0.42f
    const val MIN_ANNOUNCE = 0.35f
    const val MIN_MAYBE = 0.25f
    const val STEP = 0.05f
    const val KEY_ANNOUNCE = "threshold_announce"
    const val KEY_MAYBE = "threshold_maybe"
    const val KEY_SIGNAL = "recognition_signal"
    const val MARGIN_ANNOUNCE = 0.08f
    const val MARGIN_MAYBE = 0.05f
    const val FRAMES_TO_CONFIRM = 2
    const val FRAMES_WINDOW = 3
    const val REPEAT_AFTER_MS = 30_000L

    const val KEY_ENABLED = "recognition_on"

    private const val FILE = "recognition.bin"
    private const val KEY_ALIAS = "absar-recognition"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    data class Person(val id: String, val name: String, val embeddings: List<FloatArray>)

    /** What the matcher decided about one face in one frame. */
    data class Match(val person: Person?, val score: Float, val runnerUp: Float, val sure: Boolean, val template: Int = -1)

    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)

    fun announceThreshold(context: Context): Float =
        prefs(context).getFloat(KEY_ANNOUNCE, ANNOUNCE).coerceIn(MIN_ANNOUNCE, 0.95f)

    fun maybeThreshold(context: Context): Float =
        prefs(context).getFloat(KEY_MAYBE, MAYBE).coerceIn(MIN_MAYBE, announceThreshold(context))

    fun setAnnounceThreshold(context: Context, value: Float) {
        val clamped = value.coerceIn(MIN_ANNOUNCE, 0.95f)
        prefs(context).edit().putFloat(KEY_ANNOUNCE, clamped).apply()
    }

    fun setMaybeThreshold(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_MAYBE, value.coerceIn(MIN_MAYBE, 0.95f)).apply()
    }

    /** tone, vibrate, both or off: how he is told a face was recognised without waiting for words. */
    fun signal(context: Context): String = prefs(context).getString(KEY_SIGNAL, "both") ?: "both"

    fun setSignal(context: Context, value: String) {
        prefs(context).edit().putString(KEY_SIGNAL, value).apply()
    }

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, on: Boolean) =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()

    private fun file(context: Context): File = File(context.filesDir, FILE)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    @Synchronized
    fun people(context: Context): List<Person> {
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
            Trace.event(context, "faces: cannot read " + failure.javaClass.simpleName)
            emptyList()
        }
    }

    @Synchronized
    fun save(context: Context, list: List<Person>) {
        runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val body = cipher.doFinal(encode(list))
            val target = file(context)
            target.writeBytes(cipher.iv + body)
            Trace.event(context, "faces: saved count=" + list.size)
        }.onFailure { failure ->
            Trace.event(context, "faces: cannot save " + failure.javaClass.simpleName)
        }
    }

    fun enroll(context: Context, name: String, embeddings: List<FloatArray>): Person {
        val person = Person(id = "p" + System.currentTimeMillis(), name = name, embeddings = embeddings)
        val list = people(context).toMutableList()
        list.add(person)
        save(context, list)
        return person
    }

    fun forget(context: Context, id: String) {
        save(context, people(context).filterNot { it.id == id })
    }

    /** The best match for one face, with the runner-up, because a close second means "not sure". */
    fun match(context: Context, embedding: FloatArray): Match =
        bestMatch(people(context), embedding, announceThreshold(context), maybeThreshold(context))

    /** The decision itself, separated from storage so it can be tested without a phone. */
    fun bestMatch(
        people: List<Person>,
        embedding: FloatArray,
        announce: Float = ANNOUNCE,
        maybe: Float = MAYBE,
    ): Match {
        var best: Person? = null
        var bestScore = -1f
        var second = -1f
        var bestTemplate = -1
        for (person in people) {
            // Max over his templates, never an average: three photos taken at different moments are
            // three different views of the same face, and the closest one is the honest comparison.
            var score = -1f
            var template = -1
            for ((index, stored) in person.embeddings.withIndex()) {
                val value = cosine(embedding, stored)
                if (value > score) {
                    score = value
                    template = index
                }
            }
            if (score > bestScore) {
                second = bestScore
                bestScore = score
                best = person
                bestTemplate = template
            } else if (score > second) {
                second = score
            }
        }
        val margin = bestScore - second
        val sure = best != null && bestScore >= announce && margin >= MARGIN_ANNOUNCE
        val unsure = best != null && bestScore >= maybe && margin >= MARGIN_MAYBE
        return Match(if (sure || unsure) best else null, bestScore, second, sure, bestTemplate)
    }

    /**
     * What to say, and when.
     *
     * One frame is a guess: a face turns, the light changes, and a single frame can land on the
     * wrong name. So a name is spoken only after two of the last three frames agree on it, and the
     * same name is not repeated inside the repeat window. A sure frame and a maybe frame are counted
     * separately: "هذا أحمد" needs two sure frames, "أظن هذا أحمد" is content with two maybes.
     */
    class Tracker {
        private data class Vote(val id: String?, val sure: Boolean)

        private val recent = ArrayDeque<Vote>()
        private var lastId: String? = null
        private var lastAt = 0L

        fun reset() {
            recent.clear()
        }

        /** The words to speak now, or null when the phone should stay quiet. */
        fun observe(match: Match, now: Long = System.currentTimeMillis()): String? {
            val person = match.person
            recent.addLast(Vote(person?.id, match.sure))
            while (recent.size > FRAMES_WINDOW) recent.removeFirst()
            if (person == null) return null
            val sureVotes = recent.count { it.id == person.id && it.sure }
            val anyVotes = recent.count { it.id == person.id }
            val sure = sureVotes >= FRAMES_TO_CONFIRM
            if (!sure && anyVotes < FRAMES_TO_CONFIRM) return null
            if (person.id == lastId && now - lastAt < REPEAT_AFTER_MS) return null
            lastId = person.id
            lastAt = now
            return if (sure) "هذا " + person.name else "أظن هذا " + person.name
        }
    }

    /**
     * The weakest of his three photos, by how well it agrees with the other two. Below 0.40 the set
     * is not three views of one face but three different pictures, and the name will never match.
     */
    fun weakest(vectors: List<FloatArray>): Int {
        if (vectors.size < 2) return -1
        var worst = 0
        var worstScore = 2f
        for (index in vectors.indices) {
            var sum = 0f
            for (other in vectors.indices) if (other != index) sum += cosine(vectors[index], vectors[other])
            val average = sum / (vectors.size - 1)
            if (average < worstScore) {
                worstScore = average
                worst = index
            }
        }
        return worst
    }

    /** The smallest agreement between any two of his photos. */
    fun weakestPair(vectors: List<FloatArray>): Float {
        var smallest = 2f
        for (first in vectors.indices) {
            for (second in first + 1 until vectors.size) {
                val value = cosine(vectors[first], vectors[second])
                if (value < smallest) smallest = value
            }
        }
        return if (smallest > 1.5f) -1f else smallest
    }

    /** The one-line answer to «من أمامي؟», from a single frame, because he asked on purpose. */
    fun announce(match: Match): String? {
        val person = match.person ?: return null
        return if (match.sure) "هذا " + person.name else "أظن هذا " + person.name
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return -1f
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (index in a.indices) {
            dot += a[index] * b[index]
            na += a[index] * a[index]
            nb += b[index] * b[index]
        }
        if (na == 0.0 || nb == 0.0) return -1f
        return (dot / (Math.sqrt(na) * Math.sqrt(nb))).toFloat()
    }

    // ---- the file format: count, then per person id, name, and their vectors ----

    private fun encode(list: List<Person>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val data = java.io.DataOutputStream(out)
        data.writeInt(list.size)
        for (person in list) {
            data.writeUTF(person.id)
            data.writeUTF(person.name)
            data.writeInt(person.embeddings.size)
            for (vector in person.embeddings) {
                data.writeInt(vector.size)
                for (value in vector) data.writeFloat(value)
            }
        }
        data.flush()
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray): List<Person> {
        val input = java.io.DataInputStream(bytes.inputStream())
        val count = input.readInt()
        val list = ArrayList<Person>(count)
        repeat(count) {
            val id = input.readUTF()
            val name = input.readUTF()
            val vectors = input.readInt()
            val embeddings = ArrayList<FloatArray>(vectors)
            repeat(vectors) {
                val size = input.readInt()
                val vector = FloatArray(size) { input.readFloat() }
                embeddings.add(vector)
            }
            list.add(Person(id, name, embeddings))
        }
        return list
    }
}

/**
 * The signal he feels or hears the moment a face is recognised, before the words arrive.
 *
 * The tone is played on the accessibility stream, the same one his screen reader uses, so it is not
 * swallowed by a media volume that happens to be down. Two short notes mean "I think", one means
 * "I know", and nothing at all means the phone is not sure.
 */
object Signal {
    private var tones: android.media.ToneGenerator? = null

    fun fire(context: Context, sure: Boolean) {
        val mode = Recognition.signal(context)
        if (mode == "off") return
        if (mode == "tone" || mode == "both") tone(sure)
        if (mode == "vibrate" || mode == "both") vibrate(context, sure)
        Trace.mark(context, "signal: " + mode + " sure=" + sure)
    }

    private fun tone(sure: Boolean) {
        runCatching {
            val generator = tones ?: android.media.ToneGenerator(
                android.media.AudioManager.STREAM_ACCESSIBILITY,
                80,
            ).also { tones = it }
            generator.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 120)
            if (!sure) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    { runCatching { generator.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 120) } },
                    220,
                )
            }
        }
    }

    private fun vibrate(context: Context, sure: Boolean) {
        runCatching {
            val manager = context.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator ?: return
            if (!manager.hasVibrator()) return
            val pattern = if (sure) longArrayOf(0, 120) else longArrayOf(0, 60, 120, 60)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                manager.vibrate(android.os.VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                manager.vibrate(pattern, -1)
            }
        }
    }
}
