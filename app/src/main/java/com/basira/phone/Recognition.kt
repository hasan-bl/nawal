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
    const val ANNOUNCE = 0.68f
    const val MAYBE = 0.55f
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
    data class Match(val person: Person?, val score: Float, val runnerUp: Float, val sure: Boolean)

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
    fun match(context: Context, embedding: FloatArray): Match = bestMatch(people(context), embedding)

    /** The decision itself, separated from storage so it can be tested without a phone. */
    fun bestMatch(people: List<Person>, embedding: FloatArray): Match {
        var best: Person? = null
        var bestScore = -1f
        var second = -1f
        for (person in people) {
            var score = -1f
            for (stored in person.embeddings) {
                val value = cosine(embedding, stored)
                if (value > score) score = value
            }
            if (score > bestScore) {
                second = bestScore
                bestScore = score
                best = person
            } else if (score > second) {
                second = score
            }
        }
        val margin = bestScore - second
        val sure = best != null && bestScore >= ANNOUNCE && margin >= MARGIN_ANNOUNCE
        val maybe = best != null && bestScore >= MAYBE && margin >= MARGIN_MAYBE
        return Match(if (sure || maybe) best else null, bestScore, second, sure)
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
