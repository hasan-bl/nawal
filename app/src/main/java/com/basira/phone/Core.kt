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

    /** A step worth keeping on the phone only: cheap, never posted. */
    fun mark(context: Context, step: String) {
        val line = ((System.currentTimeMillis() - startedAt) / 1000).toString() + "s " + step
        runCatching { appendLocal(context, line) }
    }

    /**
     * A step worth telling the developer about. It is written locally at once and posted later,
     * batched with the other events of the session, so a whole session is a few reports and not
     * one row per step.
     */
    fun event(context: Context, step: String) {
        val line = ((System.currentTimeMillis() - startedAt) / 1000).toString() + "s " + step
        runCatching { appendLocal(context, line) }
        pending.add(line.take(160))
        runCatching { executor.execute { flush(context) } }
    }

    private val pending = java.util.concurrent.ConcurrentLinkedQueue<String>()
    @Volatile private var lastPostAt = 0L

    /** Sends everything queued, joined into one short report, at most once every twenty seconds. */
    private fun flush(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastPostAt < 20_000L) return
        val lines = ArrayList<String>()
        while (lines.size < 6) {
            val next = pending.poll() ?: break
            lines.add(next)
        }
        if (lines.isEmpty()) return
        lastPostAt = now
        post(context, lines.joinToString(" | "))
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


/** Turns a full-size camera JPEG into something a slow uplink can actually send. */
object Photo {
    /** Downscales to [maxEdge] pixels on the long side and re-encodes at [quality]. */
    fun shrink(jpeg: ByteArray, maxEdge: Int = 1024, quality: Int = 80): ByteArray {
        return runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxEdge * 2) sample *= 2
            val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
                ?: return jpeg
            val long = maxOf(decoded.width, decoded.height)
            val scaled = if (long > maxEdge) {
                val ratio = maxEdge.toFloat() / long
                android.graphics.Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * ratio).toInt().coerceAtLeast(1),
                    (decoded.height * ratio).toInt().coerceAtLeast(1),
                    true,
                )
            } else decoded
            val out = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) jpeg else bytes
        }.getOrDefault(jpeg)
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
        val startedAt = System.currentTimeMillis()
        Trace.mark(context, "worker: sending " + jpeg.size + " bytes")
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
                Trace.mark(
                    context,
                    "worker: code=" + response.code + " bytes=" + text.length +
                        " ms=" + (System.currentTimeMillis() - startedAt),
                )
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
