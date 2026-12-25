package com.basira.phone

import android.content.Context
import android.speech.tts.TextToSpeech
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * The trace. Every step of the app writes one line here, locally and to the proxy, before anything
 * else happens. It is deliberately the dumbest code in the app: no coroutines, no model, no camera,
 * one background thread, and it swallows every error. If the app can start, a line gets out.
 */
object Trace {
    private const val BASE = "https://nawal-proxy.hasanbelal2000.workers.dev"
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val executor = Executors.newSingleThreadExecutor()
    private val client = OkHttpClient.Builder().build()
    @Volatile private var cachedToken: String? = null
    @Volatile private var startedAt = System.currentTimeMillis()

    fun mark(context: Context, step: String) {
        val line = ((System.currentTimeMillis() - startedAt) / 1000) .toString() + "s " + step
        runCatching { appendLocal(context, line) }
        runCatching { executor.execute { post(context, line) } }
    }

    private fun appendLocal(context: Context, line: String) {
        val file = File(context.filesDir, "trace.log")
        if (file.exists() && file.length() > 64_000) file.delete()
        file.appendText(line + "\n")
    }

    fun tail(context: Context, lines: Int = 12): String = runCatching {
        val file = File(context.filesDir, "trace.log")
        if (!file.exists()) return@runCatching "لا سجل"
        file.readLines().takeLast(lines).joinToString("\n")
    }.getOrDefault("لا سجل")

    private fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences("nawal_device", Context.MODE_PRIVATE)
        prefs.getString("id", null)?.let { return it }
        val made = UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString("id", made).apply()
        return made
    }

    fun token(context: Context): String? {
        cachedToken?.let { return it }
        val prefs = context.getSharedPreferences("nawal_worker", Context.MODE_PRIVATE)
        prefs.getString("token", null)?.let { cachedToken = it; return it }
        return runCatching {
            val body = "{}".toRequestBody(JSON)
            val request = Request.Builder()
                .url(BASE + "/nawal/register")
                .header("x-device-id", deviceId(context))
                .post(body)
                .build()
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val fresh = runCatching { JSONObject(text).optString("token") }.getOrNull()
                if (!fresh.isNullOrBlank()) {
                    prefs.edit().putString("token", fresh).apply()
                    cachedToken = fresh
                    fresh
                } else null
            }
        }.getOrNull()
    }

    private fun post(context: Context, line: String) {
        val bearer = token(context) ?: return
        runCatching {
            val body = JSONObject().apply {
                put("appVersion", "2.0.0-clean")
                put("model", "SMOL")
                put("path", "trace")
                put("kind", "step")
                put("message", line.take(400))
                put("rawExcerpt", "")
            }.toString().toRequestBody(JSON)
            val request = Request.Builder()
                .url(BASE + "/nawal/report")
                .header("Authorization", "Bearer " + bearer)
                .header("x-device-id", deviceId(context))
                .post(body)
                .build()
            client.newCall(request).execute().use { }
        }
    }
}

/** Speaking. His own engine is the system default; nothing here gates on a voice being reported. */
object Speak {
    private var tts: TextToSpeech? = null
    @Volatile private var ready = false

    fun start(context: Context) {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            runCatching { tts?.language = Locale("ar") }
        }
    }

    fun say(context: Context, text: String) {
        if (text.isBlank()) return
        Trace.mark(context, "speak: " + text.take(40))
        runCatching {
            if (tts == null) start(context)
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "nawal-" + System.currentTimeMillis())
        }
    }
}

/** The proxy: register once, then one description per call. */
object Net {
    private const val BASE = "https://nawal-proxy.hasanbelal2000.workers.dev"
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder().build()

    fun describe(context: Context, jpeg: ByteArray, mode: String = "describe"): String {
        val token = Trace.token(context) ?: return ""
        val body = JSONObject().apply {
            put("image", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP))
            put("mode", mode)
        }.toString().toRequestBody(JSON)
        val request = Request.Builder()
            .url(BASE)
            .header("Authorization", "Bearer " + token)
            .header("x-device-id", deviceId(context))
            .post(body)
            .build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                Trace.mark(context, "worker: code=" + response.code + " bytes=" + text.length)
                if (response.code in 200..299) {
                    runCatching { JSONObject(text).optString("text") }.getOrDefault(text)
                } else ""
            }
        }.getOrDefault("")
    }

    private fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences("nawal_device", Context.MODE_PRIVATE)
        return prefs.getString("id", null) ?: ""
    }
}
