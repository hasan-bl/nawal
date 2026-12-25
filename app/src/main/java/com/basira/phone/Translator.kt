package com.basira.phone

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.net.URL
import java.nio.LongBuffer
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * English to Arabic, inside the app: Marian opus-mt-en-ar as int8 ONNX plus its tokenizer.
 *
 * No Google, no Play Services, no network once the three files are on the phone. The pipeline is
 * the one verified on a desktop CPU with these exact files: whitespace split, a ▁ before each word,
 * a Unigram Viterbi pass over the 62,802-token vocabulary, the encoder, then a greedy decoder that
 * starts at 62801 and stops at </s> (0). A scene sentence took about half a second there.
 */
object Translator {

    const val ENCODER_SIZE = 51_773_854L
    const val DECODER_SIZE = 58_707_418L
    const val TOKENIZER_SIZE = 6_748_848L

    const val ENCODER_SHA = "53c354d87ced44b39085fe8a46a25f09ea4578d442dbce9663f3977228f8a04e"
    const val DECODER_SHA = "94e6bdf90866151787d014b7b77be0adb0f036418ee04d235ec01238aa8426b9"
    const val TOKENIZER_SHA = "109bb62e1c598287f5960616c869e15be54785a3c2906903dafe044241d50b61"

    private const val ENCODER_URL =
        "https://huggingface.co/Xenova/opus-mt-en-ar/resolve/main/onnx/encoder_model_quantized.onnx"
    private const val DECODER_URL =
        "https://huggingface.co/Xenova/opus-mt-en-ar/resolve/main/onnx/decoder_model_quantized.onnx"
    private const val TOKENIZER_URL =
        "https://huggingface.co/Xenova/opus-mt-en-ar/resolve/main/tokenizer.json"

    private const val EOS_ID = 0
    private const val UNK_ID = 2
    private const val PAD_ID = 62801L
    private const val MAX_TOKENS = 64

    @Volatile var lastError: String? = null
        private set

    private fun dir(context: Context): File = File(context.filesDir, "marian-en-ar").apply { mkdirs() }

    fun encoder(context: Context) = File(dir(context), "encoder.onnx")
    fun decoder(context: Context) = File(dir(context), "decoder.onnx")
    fun tokenizer(context: Context) = File(dir(context), "tokenizer.json")

    fun isReady(context: Context): Boolean =
        encoder(context).length() == ENCODER_SIZE &&
            decoder(context).length() == DECODER_SIZE &&
            tokenizer(context).length() == TOKENIZER_SIZE

    /** What the log screen shows: which of the three files are whole. */
    fun state(context: Context): String = if (isReady(context)) {
        "المترجم جاهز: " + (ENCODER_SIZE + DECODER_SIZE + TOKENIZER_SIZE) / (1024 * 1024) + " ميغابايت"
    } else {
        "المترجم غير مكتمل: " +
            "encoder=" + encoder(context).length() + "/" + ENCODER_SIZE +
            " decoder=" + decoder(context).length() + "/" + DECODER_SIZE +
            " tokenizer=" + tokenizer(context).length() + "/" + TOKENIZER_SIZE
    }

    /** Downloads whatever is missing or wrong. Returns true when all three files are whole. */
    fun ensure(context: Context, force: Boolean = false): Boolean {
        val items = listOf(
            Triple("encoder", ENCODER_URL, ENCODER_SIZE to ENCODER_SHA),
            Triple("decoder", DECODER_URL, DECODER_SIZE to DECODER_SHA),
            Triple("tokenizer", TOKENIZER_URL, TOKENIZER_SIZE to TOKENIZER_SHA),
        )
        for ((name, url, spec) in items) {
            val target = File(dir(context), if (name == "encoder") "encoder.onnx" else if (name == "decoder") "decoder.onnx" else "tokenizer.json")
            val (size, sha) = spec
            if (!force && target.isFile && target.length() == size) continue
            if (force) target.delete()
            val temp = File(target.parentFile, target.name + ".part")
            val ok = runCatching {
                Trace.mark(context, "translator: downloading " + name)
                URL(url).openStream().use { input -> temp.outputStream().use { it.write(input.readBytes()) } }
                if (temp.length() != size) {
                    Trace.mark(context, "translator: " + name + " wrong size " + temp.length())
                    temp.delete()
                    false
                } else if (sha256(temp) != sha) {
                    Trace.mark(context, "translator: " + name + " wrong hash")
                    temp.delete()
                    false
                } else {
                    temp.renameTo(target)
                    Trace.mark(context, "translator: " + name + " ready")
                    true
                }
            }.getOrElse { failure ->
                Trace.mark(context, "translator: " + name + " failed " + failure.javaClass.simpleName)
                temp.delete()
                false
            }
            if (!ok) return false
        }
        return isReady(context)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private var env: OrtEnvironment? = null
    private var encoderSession: OrtSession? = null
    private var decoderSession: OrtSession? = null
    private var vocab: List<String> = emptyList()
    private var scores: FloatArray = FloatArray(0)
    private var pieces: Map<String, Int> = emptyMap()

    private fun prepare(context: Context): Boolean {
        if (encoderSession != null && decoderSession != null && vocab.isNotEmpty()) return true
        if (!isReady(context)) {
            lastError = "files missing"
            return false
        }
        return try {
            loadTokenizer(tokenizer(context))
            val environment = OrtEnvironment.getEnvironment()
            env = environment
            val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
            encoderSession = environment.createSession(encoder(context).absolutePath, options)
            decoderSession = environment.createSession(decoder(context).absolutePath, options)
            lastError = null
            true
        } catch (t: Throwable) {
            lastError = t.javaClass.simpleName + ": " + (t.message ?: "").take(140)
            encoderSession = null
            decoderSession = null
            false
        }
    }

    /** Drops the loaded sessions so a re-download is actually used. */
    fun reset() {
        runCatching { encoderSession?.close() }
        runCatching { decoderSession?.close() }
        encoderSession = null
        decoderSession = null
        vocab = emptyList()
    }

    /** One English sentence in, one Arabic sentence out, or null with [lastError] set. */
    fun translate(context: Context, english: String): String? {
        if (!prepare(context)) return null
        return try {
            val ids = encode(english)
            if (ids.isEmpty()) return null
            val source = LongArray(ids.size) { ids[it].toLong() }
            val mask = LongArray(source.size) { 1L }
            val environment = env ?: return null
            val hiddenInput = OnnxTensor.createTensor(environment, LongBuffer.wrap(source), longArrayOf(1, source.size.toLong()))
            val attention = OnnxTensor.createTensor(environment, LongBuffer.wrap(mask), longArrayOf(1, mask.size.toLong()))
            val encoded = encoderSession!!.run(mapOf("input_ids" to hiddenInput, "attention_mask" to attention))
            val hidden = encoded[0] as OnnxTensor

            val out = ArrayList<Int>()
            val seq = ArrayList<Long>().apply { add(PAD_ID) }
            var stop = false
            repeat(MAX_TOKENS) {
                if (stop) return@repeat
                val inputIds = OnnxTensor.createTensor(environment, LongBuffer.wrap(seq.toLongArray()), longArrayOf(1, seq.size.toLong()))
                val result = decoderSession!!.run(
                    mapOf(
                        "encoder_hidden_states" to hidden,
                        "encoder_attention_mask" to attention,
                        "input_ids" to inputIds,
                    ),
                )
                // The decoder's outputs are looked up by name: the logits are the only tensor
                // this code wants, and an index would silently pick a cache tensor instead.
                val byName = result.get("logits").orElse(null)
                val raw = if (byName != null) byName.value else result.get(0).value
                val logits = raw as Array<Array<FloatArray>>
                val next = argmax(logits[0].last())
                inputIds.close()
                result.close()
                if (next == EOS_ID) stop = true else {
                    out.add(next)
                    seq.add(next.toLong())
                }
            }
            hidden.close()
            hiddenInput.close()
            attention.close()
            encoded.close()
            decode(out)
        } catch (t: Throwable) {
            lastError = t.javaClass.simpleName + ": " + (t.message ?: "").take(140)
            null
        }
    }

    private fun loadTokenizer(file: File) {
        val root = JSONObject(file.readText())
        val model = root.getJSONObject("model")
        val vocabJson: JSONArray = model.getJSONArray("vocab")
        val words = ArrayList<String>(vocabJson.length())
        val sc = FloatArray(vocabJson.length())
        val index = HashMap<String, Int>(vocabJson.length() * 2)
        for (i in 0 until vocabJson.length()) {
            val pair = vocabJson.getJSONArray(i)
            val token = pair.getString(0)
            words.add(token)
            sc[i] = pair.optDouble(1, 0.0).toFloat()
            index[token] = i
        }
        vocab = words
        scores = sc
        pieces = index
    }

    /** Whitespace split, ▁ before each word, then Viterbi over the vocabulary. */
    private fun encode(text: String): List<Int> {
        val out = ArrayList<Int>()
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        for (word in words) out.addAll(viterbi("▁" + word))
        out.add(EOS_ID)
        return out
    }

    private fun viterbi(word: String): List<Int> {
        val n = word.length
        val best = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val bestId = IntArray(n + 1) { UNK_ID }
        val from = IntArray(n + 1) { -1 }
        best[0] = 0f
        for (i in 1..n) {
            var len = 1
            while (len <= i && len <= 16) {
                val piece = word.substring(i - len, i)
                val id = pieces[piece]
                if (id != null && best[i - len] > Float.NEGATIVE_INFINITY) {
                    val score = best[i - len] + scores[id]
                    if (score > best[i]) {
                        best[i] = score
                        bestId[i] = id
                        from[i] = i - len
                    }
                }
                len++
            }
            if (from[i] == -1) {
                best[i] = best[i - 1] + scores[UNK_ID]
                bestId[i] = UNK_ID
                from[i] = i - 1
            }
        }
        val ids = ArrayList<Int>()
        var i = n
        while (i > 0) {
            ids.add(bestId[i])
            i = from[i]
        }
        ids.reverse()
        return ids
    }

    private fun decode(ids: List<Int>): String {
        val builder = StringBuilder()
        for (id in ids) builder.append(vocab.getOrNull(id) ?: continue)
        return builder.toString().replace('▁', ' ').trim()
    }

    private fun argmax(values: FloatArray): Int {
        var best = 0
        var bestValue = Float.NEGATIVE_INFINITY
        for (i in values.indices) if (values[i] > bestValue) { bestValue = values[i]; best = i }
        return best
    }
}
