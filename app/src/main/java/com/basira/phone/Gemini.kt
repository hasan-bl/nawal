package com.basira.phone

import android.content.Context
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * The online description, straight from the app with his own key.
 *
 * One request per picture: the model is asked for the Arabic description itself, not for English
 * to translate afterwards. Two keys and two models are all optional, and every key×model pair has
 * its own free daily allowance, so the app walks the pairs in order and, when one says it is out
 * for today, moves to the next and finishes the picture there. A pair is never written off for
 * good: its window is remembered and it comes back when the window does.
 *
 * Keys are never written to the trace, the log or a report. Only the model name and the code are.
 */
object Gemini {

    private const val BASE = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val PREFS = "nawal_gemini"
    private const val COOLDOWN_MS = 60L * 60 * 1000

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
    private val JSON = "application/json; charset=utf-8".toMediaType()

    data class Pair(val keyIndex: Int, val modelIndex: Int, val key: String, val model: String)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun key(context: Context, index: Int): String = prefs(context).getString("key" + index, "").orEmpty()

    fun setKey(context: Context, index: Int, value: String) =
        prefs(context).edit().putString("key" + index, value.trim()).apply()

    fun model(context: Context, index: Int): String =
        prefs(context).getString("model" + index, DEFAULT_MODELS[index]).orEmpty()

    fun setModel(context: Context, index: Int, value: String) =
        prefs(context).edit().putString("model" + index, value.trim().ifBlank { DEFAULT_MODELS[index] }).apply()

    private val DEFAULT_MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash")

    /** Every usable key×model pair, in the order they will be tried. */
    fun pairs(context: Context): List<Pair> {
        val keys = listOf(key(context, 0), key(context, 1)).mapIndexedNotNull { index, value ->
            if (value.isNotBlank()) index to value else null
        }
        if (keys.isEmpty()) return emptyList()
        return keys.flatMap { (keyIndex, value) ->
            listOf(0, 1).map { modelIndex -> Pair(keyIndex, modelIndex, value, model(context, modelIndex)) }
        }
    }

    private fun cooldownKey(pair: Pair) = "cool:" + pair.keyIndex + ":" + pair.modelIndex

    fun available(context: Context, pair: Pair): Boolean =
        prefs(context).getLong(cooldownKey(pair), 0L) < System.currentTimeMillis()

    /** The Arabic line for the settings screen: which pair is serving, and what is used up. */
    fun states(context: Context): List<String> = pairs(context).map { pair ->
        val ready = available(context, pair)
        "المفتاح " + (pair.keyIndex + 1) + " مع " + pair.model + ": " + if (ready) "متاح" else "انتهى اليوم"
    }

    /** True when there is at least one pair that has not said it is out today. */
    fun anyAvailable(context: Context): Boolean = pairs(context).any { available(context, it) }

    /**
     * One description, one request, walking the pairs. Returns "" when every pair is out or the
     * request failed; [lastCode] and [lastModel] then say what happened, without the key.
     */
    @Volatile var lastCode: Int = 0
        private set
    @Volatile var lastModel: String = ""
        private set

    fun describe(context: Context, jpeg: ByteArray, prompt: String): String {
        val all = pairs(context)
        if (all.isEmpty()) return ""
        val ordered = all.filter { available(context, it) } + all.filterNot { available(context, it) }
        for (pair in ordered) {
            val startedAt = System.currentTimeMillis()
            val body = JSONObject().apply {
                put("contents", org.json.JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", org.json.JSONArray().apply {
                        put(JSONObject().put("text", prompt))
                        put(JSONObject().put("inline_data", JSONObject().apply {
                            put("mime_type", "image/jpeg")
                            put("data", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP))
                        }))
                    })
                }))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.2)
                    put("maxOutputTokens", 160)
                })
            }.toString()
            val request = Request.Builder()
                .url(BASE + pair.model + ":generateContent")
                .header("x-goog-api-key", pair.key)
                .post(body.toRequestBody(JSON))
                .build()
            val result = runCatching {
                client.newCall(request).execute().use { response ->
                    lastCode = response.code
                    lastModel = pair.model
                    Trace.mark(
                        context,
                        "gemini: model=" + pair.model + " key=" + (pair.keyIndex + 1) +
                            " code=" + response.code + " ms=" + (System.currentTimeMillis() - startedAt),
                    )
                    if (response.code == 429) {
                        // Out for now, not for ever: remember the window and try the next pair.
                        prefs(context).edit().putLong(cooldownKey(pair), System.currentTimeMillis() + COOLDOWN_MS).apply()
                        return@use ""
                    }
                    if (response.code !in 200..299) return@use ""
                    val text = response.body?.string().orEmpty()
                    runCatching {
                        JSONObject(text)
                            .getJSONArray("candidates").getJSONObject(0)
                            .getJSONObject("content")
                            .getJSONArray("parts").getJSONObject(0)
                            .getString("text")
                    }.getOrDefault("")
                }
            }.getOrElse { failure ->
                Trace.mark(context, "gemini: threw " + failure.javaClass.simpleName)
                ""
            }
            if (result.isNotBlank()) return result
        }
        return ""
    }

    /** The Arabic request sent to the model, the same shape the server uses. */
    const val PROMPT_AR =
        "صف ما أمام المستخدم بالعربية في جملة أو جملتين قصيرتين، واذكر الجهة. " +
            "بلا مقدمة، وبلا حديث عن الصورة أو الكاميرا أو جودة التصوير، وبلا أسئلة."
}
