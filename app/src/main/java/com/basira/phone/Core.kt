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
    internal const val BASE = "https://nawal-proxy.hasanbelal2000.workers.dev"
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
        // Long enough for a whole sentence plus the step before it: the sentence is what a
        // description is judged by.
        pending.add(line.take(400))
        startTimer(context)
        runCatching { executor.execute { flush(context) } }
    }

    /**
     * A line that must arrive whole: a failure, its cause, its stack.
     *
     * The ordinary event is cut at 160 characters to keep a report cheap, which is exactly the
     * wrong length for a diagnosis. This one keeps up to 1200 and is posted on its own.
     */
    fun detail(context: Context, step: String) {
        val line = ((System.currentTimeMillis() - startedAt) / 1000).toString() + "s " + step
        runCatching { appendLocal(context, line) }
        pending.add(line.take(1_200))
        startTimer(context)
        runCatching { executor.execute { flush(context) } }
    }

    /**
     * A ticker that drains the queue on its own. Without it a line written in the last twenty
     * seconds of a session sat on the phone until something else happened to trigger a post.
     */
    private fun startTimer(context: Context) {
        if (timerStarted) return
        synchronized(this) {
            if (timerStarted) return
            timerStarted = true
            timerContext = context.applicationContext
            runCatching {
                timer.scheduleWithFixedDelay(
                    {
                        val ctx = timerContext
                        if (ctx != null) runCatching { flushNow(ctx) }
                    },
                    20,
                    20,
                    java.util.concurrent.TimeUnit.SECONDS,
                )
            }
        }
    }

    /** Sends everything queued now, ignoring the twenty-second spacing. */
    fun flushNow(context: Context) {
        var guard = 0
        while (guard++ < 40) {
            val lines = ArrayList<String>()
            var size = 0
            while (lines.size < 10) {
                val next = pending.poll() ?: break
                if (size + next.length > 3_500) {
                    pending.add(next)
                    break
                }
                lines.add(next)
                size += next.length + 3
            }
            if (lines.isEmpty()) return
            lastPostAt = System.currentTimeMillis()
            post(context, lines.joinToString(" | "))
        }
    }

    private val pending = java.util.concurrent.ConcurrentLinkedQueue<String>()
    // What the report path did, so a silent failure can never hide again: a lost report used to
    // look exactly like a quiet session.
    @Volatile private var sentReports = 0
    @Volatile private var failedReports = 0
    @Volatile private var lastReportStatsAt = 0L
    @Volatile private var lastRegisterLogAt = 0L
    @Volatile private var reportsLeft = -1
    @Volatile private var warnedReports = false
    @Volatile private var lastPostAt = 0L
    private val timer = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var timerStarted = false
    @Volatile private var timerContext: Context? = null

    /** Sends everything queued, joined into one short report, at most once every twenty seconds. */
    private fun flush(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastPostAt < 20_000L) return
        val lines = ArrayList<String>()
        var size = 0
        while (lines.size < 10) {
            val next = pending.poll() ?: break
            if (size + next.length > 3_500) {
                // Keep the batch inside the server's 4000 characters, and never lose the tail.
                pending.add(next)
                break
            }
            lines.add(next)
            size += next.length + 3
        }
        if (lines.isEmpty()) return
        lastPostAt = now
        post(context, lines.joinToString(" | "))
    }

    /**
     * One line a minute at most, and only when something is wrong or waiting: a healthy session
     * stays quiet, a failing one says so instead of going dark.
     */
    private fun reportStats(context: Context) {
        if (failedReports == 0 && pending.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastReportStatsAt < 60_000L) return
        lastReportStatsAt = now
        mark(
            context,
            "reports: sent=" + sentReports + " failed=" + failedReports + " queued=" + pending.size,
        )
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
                } else {
                    // Without a token nothing is reported at all, so this line matters more than
                    // the report lines themselves. Once a minute, never per attempt.
                    val now = System.currentTimeMillis()
                    if (now - lastRegisterLogAt > 60_000L) {
                        lastRegisterLogAt = now
                        mark(
                            context,
                            "reports: register failed code=" + response.code + " body=" +
                                text.take(60),
                        )
                    }
                    null
                }
            }
        }.onFailure { failure ->
            val now = System.currentTimeMillis()
            if (now - lastRegisterLogAt > 60_000L) {
                lastRegisterLogAt = now
                mark(
                    context,
                    "reports: register failed " + failure.javaClass.simpleName + ": " +
                        (failure.message ?: "").take(80),
                )
            }
            null
        }.getOrNull()
    }

    /**
     * The installed version, read from the package itself.
     *
     * This field was the constant "2.0.0-clean" from the first day of the app: every report claimed
     * the same version no matter what was installed, so a report could never be tied to a build.
     */
    private fun appVersion(context: Context): String {
        cachedVersion?.let { return it }
        val value = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) {
                info.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION") info.versionCode
            }
            (info.versionName ?: "?") + " (" + code + ")"
        }.getOrDefault("unknown")
        cachedVersion = value
        return value
    }

    @Volatile private var cachedVersion: String? = null

    private fun post(context: Context, line: String) {
        val bearer = token(context) ?: return
        runCatching {
            val body = JSONObject().apply {
                put("appVersion", appVersion(context))
                put("model", "SMOL")
                put("path", "trace")
                put("kind", "step")
                put("message", line.take(4_000))
                put("rawExcerpt", "")
            }.toString().toRequestBody(JSON)
            val request = Request.Builder()
                .url(BASE + "/nawal/report")
                .header("Authorization", "Bearer " + bearer)
                .header("x-device-id", deviceId(context))
                .post(body)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    failedReports++
                    mark(
                        context,
                        "reports: send failed code=" + response.code + " queued=" + pending.size,
                    )
                    reportStats(context)
                    return@use
                }
                sentReports++
                // The worker tells us how much of the daily report budget is left. When it gets
                // thin, one line goes into the next report so the cap is never a silent surprise.
                val remaining = response.header("x-report-remaining")?.toIntOrNull()
                val kind = response.header("x-report-kind")
                if (remaining != null && remaining != reportsLeft) {
                    reportsLeft = remaining
                    if (remaining <= 20 && !warnedReports) {
                        warnedReports = true
                        pending.add("reports: kind=" + (kind ?: "?") + " remaining=" + remaining + " close to the daily cap")
                    }
                }
            }
        }.onFailure { failure ->
            // The line the app used to swallow: an unreachable server, a dead token, a broken
            // worker. The sending behaviour does not change, only the silence does.
            failedReports++
            mark(
                context,
                "reports: send failed " + failure.javaClass.simpleName + ": " +
                    (failure.message ?: "").take(80) + " queued=" + pending.size,
            )
            reportStats(context)
        }
        reportStats(context)
    }
}


/**
 * What the app has said out loud, kept for him to hear again.
 *
 * The trace log is for us: short lines, overwritten, and only the last 64 KB. This is his own
 * record of the descriptions he heard, so he can go back over a walk and check what the app told
 * him. Ten thousand lines, grouped by hour, deletable by the hour or all at once.
 */
object SpeechLog {
    private const val FILE = "spoken.txt"
    private const val MAX_LINES = 10_000

    private fun file(context: Context) = File(context.filesDir, FILE)

    /** One spoken description, with the hour it belongs to kept implicitly in its timestamp. */
    fun add(context: Context, text: String) {
        val line = text.replace('\n', ' ').trim()
        if (line.length < 8) return
        runCatching {
            val f = file(context)
            // A rewrite only when the file has outgrown the limit: appending is cheap, and this
            // runs on the frame path.
            if (f.exists() && f.length() > 400_000) trim(f)
            f.appendText(System.currentTimeMillis().toString() + "\t" + line + "\n")
        }
    }

    private fun trim(f: File) {
        val kept = f.readLines().takeLast(MAX_LINES)
        f.writeText(kept.joinToString("\n") + "\n")
    }

    /** Every stored line, oldest first, as (timestamp, text). */
    fun lines(context: Context): List<Pair<Long, String>> = runCatching {
        val f = file(context)
        if (!f.exists()) return@runCatching emptyList()
        f.readLines().mapNotNull { raw ->
            val at = raw.indexOf('\t')
            if (at <= 0) null else {
                val stamp = raw.substring(0, at).toLongOrNull() ?: return@mapNotNull null
                stamp to raw.substring(at + 1)
            }
        }.takeLast(MAX_LINES)
    }.getOrDefault(emptyList())

    /** The hour a line belongs to, as "yyyy-MM-dd HH" in the phone's own time zone. */
    fun hourOf(stamp: Long): String {
        val format = java.text.SimpleDateFormat("yyyy-MM-dd HH", java.util.Locale.US)
        return format.format(java.util.Date(stamp))
    }

    /** Hours newest first, each with how many lines it holds. */
    fun hours(context: Context): List<Pair<String, Int>> =
        lines(context).groupBy { hourOf(it.first) }.map { it.key to it.value.size }
            .sortedByDescending { it.first }

    fun read(context: Context, hour: String): List<String> =
        lines(context).filter { hourOf(it.first) == hour }.map { it.second }

    fun deleteHour(context: Context, hour: String) {
        runCatching {
            val kept = lines(context).filterNot { hourOf(it.first) == hour }
            file(context).writeText(
                kept.joinToString("") { it.first.toString() + "\t" + it.second + "\n" },
            )
        }
    }

    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }
}

/**
 * Who reads the description: the app, or the screen reader.
 *
 * He asked for the choice: Jieshuo already has the voice and the speed he tuned, and a new
 * description interrupts the old one there instead of waiting for the app to finish speaking.
 * The app stays the default until he compares the two by ear.
 */
object DescReader {
    const val APP = "app"
    const val JIESHUO = "jieshuo"

    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)

    fun mode(context: Context): String =
        if (prefs(context).getString("desc_reader", APP) == JIESHUO) JIESHUO else APP

    fun setMode(context: Context, value: String) {
        prefs(context).edit().putString("desc_reader", if (value == JIESHUO) JIESHUO else APP).apply()
        Trace.event(context, "voice: desc-reader=" + mode(context))
    }

    /** True when the reader should be the one to say it: chosen, and actually running. */
    fun byReader(context: Context): Boolean = mode(context) == JIESHUO && Speak.readerActive(context)

    /**
     * Which route carried the description, and was the screen locked at that moment.
     *
     * The live region needs the screen: a locked screen is the case most likely to lose the
     * description, and a log that does not say so leaves us guessing why he heard nothing.
     */
    fun logRoute(context: Context, via: String, chars: Int) {
        val locked = try {
            val km = context.getSystemService(android.app.KeyguardManager::class.java)
            km != null && km.isKeyguardLocked
        } catch (t: Throwable) {
            false
        }
        Trace.event(context, "desc: route=" + via + " chars=" + chars + " locked=" + locked)
    }
}

/** Turns a full-size camera JPEG into something a slow uplink can actually send. */
object Photo {
    /** Mean brightness of a frame, 0..255, measured on a 64-pixel thumbnail. */
    fun meanLuminance(jpeg: ByteArray): Int {
        return runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 64) sample *= 2
            val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return 128
            var total = 0L
            var count = 0
            for (x in 0 until bitmap.width step 2) {
                for (y in 0 until bitmap.height step 2) {
                    val pixel = bitmap.getPixel(x, y)
                    val r = (pixel shr 16) and 0xFF
                    val g = (pixel shr 8) and 0xFF
                    val b = pixel and 0xFF
                    total += (r * 299 + g * 587 + b * 114) / 1000
                    count++
                }
            }
            bitmap.recycle()
            if (count == 0) 128 else (total / count).toInt()
        }.getOrDefault(128)
    }

    /** The edge he chose: 384 fast, 640 default, 1024 accurate. Smaller is much faster. */
    /**
     * The long edge of the frame the model sees.
     *
     * Three sizes, his numbers: 512 for a sign across the street or small print, 256 the balance he
     * asked to be the default, 196 the fast one for a general description. The key is unchanged, so
     * a phone that already chose 256 stays on 256; anything else - the old 192 included - reads as
     * the fast choice. The glasses camera reads this too, so one setting covers both cameras.
     */
    /**
     * One-time: the default moves to 512.
     *
     * Measured on his own phone: at 512 the same scene gave a longer sentence, a third more detail
     * and no repeated lines at all, for about a sixth more time. A setting he chose himself is
     * left alone; only the old default moves.
     */
    /**
     * One-time: the default frame size moves to 768.
     *
     * 2.11.40 was 512, and 2.11.41 is the same build with this one number changed, so the two logs
     * answer one question: does the model take more detail, and what does it cost.
     */
    fun migrateDefault768(context: Context) {
        val prefs = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)
        if (prefs.getBoolean("edge_768_migrated", false)) return
        prefs.edit().putString("edge", "768").putBoolean("edge_768_migrated", true).apply()
        Trace.event(context, "photo: edge default moved to 768 once")
    }

    fun migrateDefault512(context: Context) {
        val prefs = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)
        if (prefs.getBoolean("edge_512_migrated", false)) return
        val current = prefs.getString("edge", "256")
        if (current == "256" || current == null) {
            prefs.edit().putString("edge", "512").putBoolean("edge_512_migrated", true).apply()
            Trace.event(context, "photo: edge default moved to 512 once")
        } else {
            prefs.edit().putBoolean("edge_512_migrated", true).apply()
        }
    }

    fun edge(context: Context): Int {
        val value = context.getSharedPreferences("nawal", Context.MODE_PRIVATE).getString("edge", "768")
        return when (value) {
            "768" -> 768
            "512" -> 512
            "256" -> 256
            else -> 196
        }
    }

    /** What each size is for, in the words the settings screen says out loud. */
    fun edgeLabel(edge: Int): String = when (edge) {
        512 -> "للنصوص البعيدة والتفاصيل الصغيرة"
        256 -> "متوازنة، وهي الافتراضية"
        else -> "سريعة، للوصف العام"
    }

    fun setEdge(context: Context, value: String) =
        context.getSharedPreferences("nawal", Context.MODE_PRIVATE).edit().putString("edge", value).apply()

    /** How much fine detail a frame carries: mean difference between neighbouring pixels. */
    fun detail(jpeg: ByteArray): Int {
        return runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 48) sample *= 2
            val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return 99
            var total = 0L
            var count = 0
            for (x in 1 until bitmap.width) {
                for (y in 1 until bitmap.height) {
                    val here = bitmap.getPixel(x, y) and 0xFF
                    val left = bitmap.getPixel(x - 1, y) and 0xFF
                    total += kotlin.math.abs(here - left)
                    count++
                }
            }
            bitmap.recycle()
            if (count == 0) 99 else (total / count).toInt()
        }.getOrDefault(99)
    }

    /** Downscales to [maxEdge] pixels on the long side and re-encodes at [quality]. */
    fun shrink(jpeg: ByteArray, maxEdge: Int = 1024, quality: Int = 80, trace: Context? = null): ByteArray {
        return runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            // The largest decode that is still at or above the edge asked for, then one exact
            // scale down. Halving until the decode fell *under* the edge is what left a 12 MP
            // frame at 382x510 however large the edge was: the ladder jumps from 1020 to 510, so
            // asking for 512 and asking for 768 gave the same picture.
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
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
            // Before and after, measured: the size the camera gave and the size the model gets.
            if (trace != null) {
                Trace.event(
                    trace,
                    "photo: raw=" + bounds.outWidth + "x" + bounds.outHeight + " edge=" + maxEdge +
                        " decoded=" + decoded.width + "x" + decoded.height +
                        " out=" + scaled.width + "x" + scaled.height + " sample=" + sample,
                )
            }
            val out = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) jpeg else bytes
        }.getOrDefault(jpeg)
    }
}

/**
 * Speaking, through an engine he chooses.
 *
 * The app never assumes it can share the screen reader's voice: it speaks through a named engine
 * and voice, saved in its own settings, with the system default as the fallback. If the chosen
 * engine or voice disappears, it says so once in Arabic and keeps working on the default.
 */
object Speak {
    private var tts: TextToSpeech? = null
    private var boundEngine: String? = null
    @Volatile private var ready = false
    @Volatile private var languageSet = false

    /** True while a sentence is being spoken, so a progress number never talks over it. */
    @Volatile var speaking = false
        private set

    /** When the Arabic description was ready. The gap to the first sound is what he actually feels. */
    @Volatile var descriptionReadyAt = 0L
        private set

    fun markDescriptionReady() {
        descriptionReadyAt = System.currentTimeMillis()
    }

    /**
     * Binds the engine and says nothing at startup, so the first description does not pay for the
     * engine's cold start. Returns how long that took, in milliseconds.
     */
    fun warm(context: Context): Long {
        val started = System.currentTimeMillis()
        start(context)
        val instance = tts ?: return -1
        runCatching { instance.setSpeechRate(rate(context)) }
        runCatching { instance.language = Locale("ar") }
        runCatching { instance.speak(" ", TextToSpeech.QUEUE_FLUSH, null, "nawal-warm") }
        val spent = System.currentTimeMillis() - started
        Trace.event(context, "voice: warm at startup ok=" + (tts != null) + " ms=" + spent)
        return spent
    }

    private val finishedCallbacks = java.util.concurrent.ConcurrentHashMap<String, (Long) -> Unit>()
    private val pendingText = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val queuedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val retried = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    private val utteranceStart = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private const val PREFS = "nawal_voice"
    private const val KEY_ENGINE = "engine"
    private const val KEY_VOICE = "voice"
    private const val KEY_RATE = "rate"
    private const val KEY_STREAM = "stream"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun engine(context: Context): String? = prefs(context).getString(KEY_ENGINE, null)
    fun voice(context: Context): String? = prefs(context).getString(KEY_VOICE, null)
    private const val KEY_CEILING = "rate_ceiling"
    private const val KEY_PROBE_KEY = "rate_probe_key"
    private const val KEY_FOLLOWED = "rate_followed"

    /**
     * The fastest this phone's engine will really speak, measured once and kept.
     *
     * TextToSpeech has no public way to ask an engine for its maximum: setSpeechRate takes any
     * float, and each engine clamps it somewhere private. Above the clamp the rate silently stops
     * changing, so the ceiling is read from the audio instead of assumed.
     */
    fun ceiling(context: Context): Float =
        prefs(context).getFloat(KEY_CEILING, Rate.DEFAULT).coerceIn(1.0f, Rate.HARD_MAX)

    /** 1.4 by default: he heard 1.0 as too slow and asked for faster, and 1.4 is the setting he
     *  confirmed. The buttons move it in 0.1 steps from 1.0 up to the measured ceiling. */
    fun rate(context: Context): Float =
        prefs(context).getFloat(KEY_RATE, 1.4f).coerceIn(1.0f, ceiling(context))

    /** The delay from "the text was ready" to the engine's own first sound, in milliseconds. */
    @Volatile var lastFirstMs = -1L
        private set

    /**
     * Which stream the description is spoken on.
     *
     * "accessibility" follows the volume he uses for his screen reader and is not silenced by
     * other apps' media; "media" behaves like music and gets ducked or paused by other playback.
     * The accessibility stream is the default because a screen-reader user is the one who gains.
     */
    fun stream(context: Context): String {
        // A silent media stream is a silent app: the default is the accessibility path, which
        // follows the screen reader's own volume.
        migrateStream(context)
        return prefs(context).getString(KEY_STREAM, "accessibility") ?: "accessibility"
    }

    /**
     * Anyone who was left on the media path by the old default, and never chose it himself, is moved
     * once. A deliberate choice is never touched.
     */
    private fun migrateStream(context: Context) {
        val p = prefs(context)
        if (p.getBoolean("stream_chosen", false)) return
        if (!p.getBoolean("stream_migrated", false)) {
            p.edit().putString(KEY_STREAM, "accessibility").putBoolean("stream_migrated", true).apply()
            Trace.event(context, "voice: stream defaulted to accessibility")
        }
    }

    fun setStream(context: Context, value: String) {
        // A deliberate choice: the one-time migration must never override it.
        prefs(context).edit().putString(KEY_STREAM, value).putBoolean("stream_chosen", true).apply()
        applyAudio(context)
    }

    private var streamSwitchLoggedAt = 0L

    /**
     * The stream the app really speaks on.
     *
     * The accessibility stream follows the screen reader's own level, and with no reader running it
     * can sit at zero: then every line the app says is silent while everything in the code looks
     * right. A stream at zero is never a choice he made about the app, so the app moves to the other
     * one and says so in the log once a minute.
     */
    fun activeStream(context: Context): String {
        val chosen = stream(context)
        if (volume(context) != 0) return chosen
        val other = if (chosen == "accessibility") "media" else "accessibility"
        val otherVolume = runCatching {
            val manager = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            manager?.getStreamVolume(
                if (other == "accessibility") android.media.AudioManager.STREAM_ACCESSIBILITY
                else android.media.AudioManager.STREAM_MUSIC,
            )
        }.getOrDefault(0) ?: 0
        if (otherVolume > 0) {
            val now = System.currentTimeMillis()
            if (now - streamSwitchLoggedAt > 60_000L) {
                streamSwitchLoggedAt = now
                Trace.event(context, "voice: " + chosen + " volume 0, speaking on " + other)
            }
            return other
        }
        return chosen
    }

    private fun attributes(stream: String): android.media.AudioAttributes =
        android.media.AudioAttributes.Builder()
            .setUsage(
                if (stream == "media") android.media.AudioAttributes.USAGE_MEDIA
                else android.media.AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
            )
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    /** Puts the chosen stream on the live engine, if there is one. */
    fun applyAudio(context: Context) {
        runCatching { tts?.setAudioAttributes(attributes(activeStream(context))) }
    }

    fun setEngine(context: Context, packageName: String?) {
        prefs(context).edit().putString(KEY_ENGINE, packageName).apply()
        shutdown()
    }

    fun setVoice(context: Context, name: String?) {
        prefs(context).edit().putString(KEY_VOICE, name).apply()
        runCatching { tts?.voice = name?.let { tts?.voices?.firstOrNull { v -> v.name == it } } }
    }

    fun setRate(context: Context, value: Float) {
        val clamped = value.coerceIn(1.0f, ceiling(context))
        prefs(context).edit().putFloat(KEY_RATE, clamped).apply()
        runCatching { tts?.setSpeechRate(clamped) }
        Trace.mark(context, "rate: applied=" + clamped + " ceiling=" + ceiling(context))
    }

    /**
     * Keeps the engine warm while the model is thinking, so the first word is not the engine's own
     * cold start. A silent space, added behind whatever is playing, never cuts a sentence.
     */
    fun preWarm(context: Context) {
        runCatching {
            if (tts == null) start(context)
            tts?.speak(" ", TextToSpeech.QUEUE_ADD, null, "nawal-pre-" + System.currentTimeMillis())
        }
    }

    @Volatile private var probing = false

    /**
     * Measures the engine's real maximum rate once per engine and voice, in the background.
     *
     * The probe binds its own engine instance, so it can never cut a description he is hearing,
     * and it gives up the moment a sentence starts. When it finishes, his saved rate follows the
     * measured ceiling once: he asked for the fastest the phone can do.
     */
    fun probeRate(context: Context, follow: Boolean = true, force: Boolean = false) {
        val app = context.applicationContext
        if (probing) return
        if (screenOpen && !force) {
            Trace.event(app, "rate: probe skipped, the voice screen is open")
            return
        }
        val key = (engine(app) ?: "default") + "|" + (voice(app) ?: "default") + "|" + android.os.Build.VERSION.SDK_INT
        if (prefs(app).getString(KEY_PROBE_KEY, null) == key) return
        probing = true
        val thread = Thread({
            var probeEngine: TextToSpeech? = null
            try {
                val ready = java.util.concurrent.CountDownLatch(1)
                probeEngine = TextToSpeech(app, { ready.countDown() }, engine(app))
                if (!ready.await(6, java.util.concurrent.TimeUnit.SECONDS)) {
                    Trace.event(app, "rate: probe engine did not start")
                    return@Thread
                }
                val steps = ArrayList<Rate.Step>()
                for (rate in Rate.LADDER) {
                    val ms = measure(app, probeEngine, rate)
                    steps.add(Rate.Step(rate, ms))
                    if (ms <= 0) break
                    if (speaking || (screenOpen && !force)) {
                        Trace.event(
                            app,
                            "rate: probe stopped, " + (if (speaking) "a sentence started" else "the voice screen opened"),
                        )
                        break
                    }
                }
                if (steps.count { it.ms > 0 } < 2) {
                    Trace.event(app, "rate: probe gave up steps=" + steps.joinToString(" "))
                    return@Thread
                }
                val measured = Rate.decide(steps)
                prefs(app).edit().putFloat(KEY_CEILING, measured).putString(KEY_PROBE_KEY, key).apply()
                Trace.event(
                    app,
                    "rate: probe " + steps.joinToString(" ") + " -> ceiling=" + measured +
                        " engine=" + (engine(app) ?: "default") + " voice=" + (voice(app) ?: "default"),
                )
                if (follow && !prefs(app).getBoolean(KEY_FOLLOWED, false)) {
                    prefs(app).edit().putBoolean(KEY_FOLLOWED, true).apply()
                    val now = rate(app)
                    if (measured > now) {
                        prefs(app).edit().putFloat(KEY_RATE, measured).apply()
                        runCatching { tts?.setSpeechRate(measured) }
                        Trace.event(app, "rate: followed ceiling from=" + now + " to=" + measured)
                    }
                }
            } catch (t: Throwable) {
                Trace.event(app, "rate: probe failed " + t.javaClass.simpleName)
            } finally {
                runCatching { probeEngine?.shutdown() }
                probing = false
            }
        }, "basira-rate")
        thread.isDaemon = true
        thread.start()
    }

    /** How long the engine takes to say one fixed sentence at [rate], or 0 when it refuses. */
    private fun measure(context: Context, probeEngine: TextToSpeech?, rate: Float): Long {
        val engine = probeEngine ?: return 0
        val tag = (rate * 10).toInt()
        val file = File(context.cacheDir, "rate-probe-" + tag + ".wav")
        val done = java.util.concurrent.CountDownLatch(1)
        val id = "nawal-probe-" + tag
        runCatching {
            engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    done.countDown()
                }

                @Deprecated("older API")
                override fun onError(utteranceId: String?) {
                    done.countDown()
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    done.countDown()
                }
            })
            engine.setSpeechRate(rate)
        }
        val queued = runCatching { engine.synthesizeToFile(Rate.PROBE_TEXT, android.os.Bundle(), file, id) }
            .getOrDefault(TextToSpeech.ERROR)
        if (queued != TextToSpeech.SUCCESS) {
            file.delete()
            return 0
        }
        val finished = done.await(6, java.util.concurrent.TimeUnit.SECONDS)
        val bytes = if (finished && file.isFile) runCatching { file.readBytes() }.getOrDefault(ByteArray(0)) else ByteArray(0)
        file.delete()
        val wav = Voice.Wav.parse(bytes) ?: return 0
        if (wav.samples.isEmpty() || wav.sampleRate <= 0 || wav.channels <= 0) return 0
        val frames = wav.samples.size / wav.channels
        return frames * 1000L / wav.sampleRate
    }

    fun shutdown() {
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        boundEngine = null
        ready = false
    }

    private const val KEY_ENGINES = "engines_cache"

    /** Every text-to-speech engine installed on the phone, as package to label. */
    fun engines(context: Context): List<Pair<String, String>> {
        val intent = android.content.Intent("android.intent.action.TTS_SERVICE")
        val manager = context.packageManager
        val found = runCatching { manager.queryIntentServices(intent, 0) }.getOrDefault(emptyList())
        val list = found.mapNotNull { info ->
            val pkg = info.serviceInfo?.packageName ?: return@mapNotNull null
            val label = runCatching { manager.getApplicationLabel(manager.getApplicationInfo(pkg, 0)).toString() }
                .getOrDefault(pkg)
            pkg to label
        }.distinctBy { it.first }
        if (list.isNotEmpty()) {
            prefs(context).edit().putString(KEY_ENGINES, encodePairs(list)).apply()
        }
        return list
    }

    /**
     * The installed engines without asking the package manager, when one is already known.
     *
     * The voice screen draws from this so it never waits on a system query while he is scrolling.
     */
    fun cachedEngines(context: Context): List<Pair<String, String>> {
        val cached = decodePairs(prefs(context).getString(KEY_ENGINES, null))
        if (cached.isNotEmpty()) return cached
        return runCatching { engines(context) }.getOrDefault(emptyList())
    }

    /** One voice as the screen needs it: a name to save, a locale to read, a label to speak. */
    class VoiceLine(val name: String, val locale: String, val label: String) {
        val arabic: Boolean get() = locale.startsWith("ar")
    }

    internal fun encodeVoices(lines: List<VoiceLine>): String = lines.joinToString("\n") { line ->
        clean(line.name) + "\t" + clean(line.locale) + "\t" + clean(line.label)
    }

    internal fun decodeVoices(text: String?): List<VoiceLine> = (text ?: "").split("\n").mapNotNull { line ->
        val parts = line.split("\t")
        if (parts.size < 3 || parts[0].isBlank()) null else VoiceLine(parts[0], parts[1], parts[2])
    }

    private fun clean(value: String) = value.replace('\n', ' ').replace('\t', ' ')

    internal fun encodePairs(pairs: List<Pair<String, String>>): String =
        pairs.joinToString("\n") { clean(it.first) + "\t" + clean(it.second) }

    internal fun decodePairs(text: String?): List<Pair<String, String>> =
        (text ?: "").split("\n").mapNotNull { line ->
            val parts = line.split("\t")
            if (parts.size < 2 || parts[0].isBlank()) null else parts[0] to parts[1]
        }

    private fun voicesKey(packageName: String?) = "voices_" + (packageName ?: "default")

    /**
     * The voices of one engine, Arabic first.
     *
     * This binds the engine and waits for it, so it is only ever called off the main thread. What
     * it learns is kept, and the screen reads the kept copy: binding an engine every time the
     * voice screen opened is what made the app feel heavy.
     */
    fun voices(context: Context, packageName: String?): List<VoiceLine> {
        // The engine answers with its voices only after it has initialised. Reading them straight
        // after construction is what made the list look empty on his phone.
        val latch = java.util.concurrent.CountDownLatch(1)
        val instance = runCatching {
            TextToSpeech(context.applicationContext, { _ -> latch.countDown() }, packageName)
        }.getOrNull() ?: return emptyList()
        latch.await(4, java.util.concurrent.TimeUnit.SECONDS)
        val list: List<android.speech.tts.Voice> =
            runCatching { instance.voices?.toList() ?: emptyList<android.speech.tts.Voice>() }
                .getOrDefault(emptyList())
        runCatching { instance.shutdown() }
        if (list.isEmpty()) {
            Trace.event(context, "voice: engine " + (packageName ?: "default") + " returned no voices")
            return emptyList()
        }
        val ordered = list.filter { it.locale.language == "ar" }.sortedBy { it.name } +
            list.filter { it.locale.language != "ar" }
        val lines = ordered.map { VoiceLine(it.name, it.locale.toLanguageTag(), it.locale.displayName) }
        prefs(context).edit().putString(voicesKey(packageName), encodeVoices(lines)).apply()
        return lines
    }

    /** The voices already known for an engine, read without binding anything. */
    fun cachedVoices(context: Context, packageName: String?): List<VoiceLine> =
        decodeVoices(prefs(context).getString(voicesKey(packageName), null))

    /** True while the voice screen is on the glass: nothing heavy runs behind it. */
    @Volatile var screenOpen = false

    fun start(context: Context) {
        if (tts != null) return
        val chosen = validEngine(context)
        boundEngine = chosen
        val listener = TextToSpeech.OnInitListener { status ->
            ready = status == TextToSpeech.SUCCESS
            val instance = tts
            if (instance != null) {
                val wanted = voice(context)
                val applied = wanted != null && runCatching {
                    instance.voice = instance.voices?.firstOrNull { it.name == wanted }
                }.isSuccess && instance.voice?.name == wanted
                if (!applied) {
                    runCatching { instance.language = Locale("ar") }
                }
                runCatching { instance.setSpeechRate(rate(context)) }
                runCatching { instance.setAudioAttributes(attributes(activeStream(context))) }
                runCatching {
                    instance.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            speaking = true
                            if (utteranceId != null) {
                                utteranceStart[utteranceId] = System.currentTimeMillis()
                                val queued = queuedAt.remove(utteranceId)
                                val ready = descriptionReadyAt
                                val first = if (queued == null) -1L else System.currentTimeMillis() - queued
                                if (first >= 0) lastFirstMs = first
                                Trace.mark(
                                    context,
                                    "voice: started id=" + utteranceId.takeLast(6) +
                                        " onStart_ms=" + first +
                                        " speak: from_desc_ms=" + (if (ready <= 0) -1 else System.currentTimeMillis() - ready) +
                                        " rate=" + rate(context) + " ceiling=" + ceiling(context),
                                )
                            }
                        }
                        override fun onDone(utteranceId: String?) {
                            speaking = false
                            val callback = utteranceId?.let { finishedCallbacks.remove(it) }
                            val began = utteranceId?.let { utteranceStart.remove(it) }
                            if (utteranceId != null && began != null) {
                                val ms = System.currentTimeMillis() - began
                                val chars = pendingText.remove(utteranceId)?.length ?: -1
                                Trace.mark(
                                    context,
                                    "speak: sentence ms=" + ms + " chars=" + chars +
                                        " cps=" + (if (ms > 0 && chars > 0) chars * 1000L / ms else -1) +
                                        " rate=" + rate(context),
                                )
                            }
                            if (callback != null && began != null) callback(System.currentTimeMillis() - began)
                        }
                        @Deprecated("older API")
                        override fun onError(utteranceId: String?) { speaking = false }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            speaking = false
                            val id = utteranceId ?: return
                            val started = utteranceStart.remove(id) != null
                            val text = pendingText.remove(id)
                            queuedAt.remove(id)
                            finishedCallbacks.remove(id)
                            Trace.event(
                                context,
                                "voice: error id=" + id.takeLast(6) + " code=" + errorCode + " started=" + started,
                            )
                            // Only a sentence the engine itself reports as failed, and only if it
                            // never started, is spoken again. A slow engine is not a failure.
                            if (!started && text != null && retried.add(id)) {
                                Trace.event(context, "voice: retried reason=onError code=" + errorCode + " onStart_ms=-1")
                                val retryId = "nawal-e-" + System.currentTimeMillis()
                                pendingText[retryId] = text
                                queuedAt[retryId] = System.currentTimeMillis()
                                runCatching { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, retryId) }
                            }
                        }
                    })
                }
                if (!ready && chosen != null) {
                    // The chosen engine did not come up: go back to the default and say so.
                    Trace.event(context, "voice: engine failed " + chosen)
                    tts = null
                    boundEngine = null
                    startDefault(context)
                    say(context, "تعذّر تشغيل الصوت المختار. أعدتُ الصوت الافتراضي.")
                }
            }
        }
        tts = if (chosen != null) TextToSpeech(context.applicationContext, listener, chosen) else TextToSpeech(context.applicationContext, listener)
    }

    /**
     * The engine he picked, but only if it is still installed and is not one that cannot speak.
     * A saved package name outlives the app that owned it, and binding to a dead engine is silence.
     */
    fun validEngine(context: Context): String? {
        val chosen = engine(context) ?: return null
        if (chosen == context.packageName || chosen == "com.basira.voice") {
            Trace.event(context, "voice: dropping engine " + chosen)
            setEngine(context, null)
            return null
        }
        val installed = runCatching {
            context.packageManager.getPackageInfo(chosen, 0) != null
        }.getOrDefault(false)
        if (!installed) {
            Trace.event(context, "voice: engine not installed " + chosen)
            setEngine(context, null)
            return null
        }
        return chosen
    }

    /** Throws away a dead binding and starts again on the phone's default engine. */
    fun resetToDefault(context: Context) {
        runCatching { tts?.shutdown() }
        tts = null
        boundEngine = null
        ready = false
        languageSet = false
        setEngine(context, null)
        setVoice(context, null)
        Trace.event(context, "voice: reset to the default engine")
        startDefault(context)
    }

    private fun startDefault(context: Context) {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            Trace.event(context, "voice: default init status=" + status)
            runCatching {
                tts?.language = Locale("ar")
                languageSet = true
                tts?.setSpeechRate(rate(context))
                tts?.setAudioAttributes(attributes(activeStream(context)))
            }
        }
    }

    /** Speaks through the app's own level when he has turned it on, and directly otherwise. */
    fun say(context: Context, text: String) {
        if (Voice.enabled(context) && Voice.say(context, text, flush = true)) return
        sayDirect(context, text)
    }

    /** Cuts whatever is being said, now: used when he stops the loop mid-sentence. */
    fun stopSpeaking(context: Context) {
        Voice.stop()
        runCatching { tts?.stop() }
        speaking = false
        Trace.mark(context, "speak: stopped")
    }

    /** The proven path: the engine speaks to its own stream. Voice falls back to this. */
    fun sayDirect(context: Context, text: String) {
        if (text.isBlank()) return
        Trace.mark(context, "speak: " + text.take(40))
        runCatching {
            if (tts == null) start(context)
            runCatching { tts?.setSpeechRate(rate(context)) }
            runCatching { tts?.setAudioAttributes(attributes(activeStream(context))) }
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "nawal-" + System.currentTimeMillis())
        }
    }

    /**
     * A short number for a download in progress. It waits its turn: if a description is being
     * spoken, the number is dropped rather than cutting it off.
     */
    /** Speaks [text] and reports how long the speech took, so the frame trace can include it. */
    /** The volume of the path we are about to use, 0..max. */
    fun volume(context: Context): Int {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return -1
        val streamType = if (stream(context) == "accessibility") {
            android.media.AudioManager.STREAM_ACCESSIBILITY
        } else {
            android.media.AudioManager.STREAM_MUSIC
        }
        return runCatching { manager.getStreamVolume(streamType) }.getOrDefault(-1)
    }

    /**
     * Queues a short line behind whatever is being spoken instead of cutting it.
     *
     * The description owns the voice; a name is added after it. Speaking the name with QUEUE_FLUSH
     * would chop the description in half, which is worse than the name arriving a second later.
     */
    /**
     * A line the interface says about itself.
     *
     * Silent while a screen reader is running: the reader already announces the control he touched,
     * and two voices saying the same thing is noise. The description, the screen share and the
     * continuous loop never come through here - they always use the app's own voice.
     */
    /**
     * The one view the app announces through.
     *
     * The app stays silent while a screen reader runs, and that was right: its own voice talked
     * over the reader. But a press that changes a control and says nothing is a press that reads
     * as a dead button - he pressed the description switch four times and concluded the switch
     * was gone. So the line goes to the reader itself, in the reader's own voice, once per press.
     */
    private var uiView: java.lang.ref.WeakReference<android.view.View>? = null

    fun attachUi(view: android.view.View) {
        uiView = java.lang.ref.WeakReference(view)
    }

    /** One announcement, through the accessibility service. Never the app's own voice. */
    fun announce(text: String) {
        if (text.isBlank()) return
        val view = uiView?.get() ?: return
        runCatching { view.post { runCatching { view.announceForAccessibility(text) } } }
    }

    /**
     * A line about the interface: the reader says it, the app does not.
     *
     * His words, 27 December: «في الأزرار والتنقل، لا داعي للبرنامج أن يتكلم، فقط الجيشو.» So when
     * a reader is running this is an announcement and nothing more; when no reader is running the
     * line is not spoken by the app either, because an app that talks about its own buttons is the
     * double voice he complained about. Errors and descriptions do not come through here.
     */
    fun ui(context: Context, text: String): Boolean {
        if (readerActive(context)) {
            announce(text)
            return false
        }
        Trace.mark(context, "voice: ui line not spoken, no reader: " + text.take(60))
        return false
    }

    /**
     * A failure that blocks him: always the app's own voice when no reader is running.
     *
     * His rule was about buttons and navigation, not about errors. A download that failed, a model
     * that would not load, a frame that could not be read: those have to reach his ear even with no
     * screen reader, or the app is silent about the one thing he needs to know.
     */
    fun failure(context: Context, text: String) {
        if (readerActive(context)) {
            announce(text)
        } else {
            say(context, text)
        }
    }

    /**
     * A long text cut at a sentence end, never in the middle of a word.
     *
     * Android refuses an utterance past its own input limit, and a cut that lands mid-sentence
     * sounds like the app broke. The cut happens at the last full stop that fits, and the trace
     * says how much was dropped rather than leaving it a mystery.
     */
    fun fitForSpeech(context: Context, text: String, limit: Int = 3_000): String {
        if (text.length <= limit) return text
        val head = text.substring(0, limit)
        val cut = head.lastIndexOfAny(charArrayOf('\u061F', '\u002E', '\u0021', '\n'))
        val kept = if (cut > limit / 2) head.substring(0, cut + 1) else head
        Trace.event(
            context,
            "voice: text trimmed kept=" + kept.length + " of " + text.length,
        )
        return kept
    }

    fun uiNext(context: Context, text: String): Boolean {
        if (readerActive(context)) {
            announce(text)
            return false
        }
        sayNext(context, text)
        return true
    }

    /** True when touch exploration is on, which is how a screen reader drives the phone. */
    fun readerActive(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
            as android.view.accessibility.AccessibilityManager
        manager.isEnabled && manager.isTouchExplorationEnabled
    }.getOrDefault(false)

    fun sayNext(context: Context, text: String) {
        if (Voice.enabled(context) && Voice.say(context, text, flush = false)) return
        sayNextDirect(context, text)
    }

    fun sayNextDirect(context: Context, text: String) {
        if (text.isBlank()) return
        runCatching {
            if (tts == null) start(context)
            runCatching { tts?.setSpeechRate(rate(context)) }
            if (!languageSet) {
                runCatching { tts?.language = Locale("ar") }
                languageSet = true
            }
            val result = tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "nawal-n-" + System.currentTimeMillis())
            if (result != TextToSpeech.SUCCESS) Trace.event(context, "voice: queued line refused code=" + result)
        }
    }

    fun sayTimed(context: Context, text: String, onSpoken: (Long) -> Unit) {
        val spokenText = fitForSpeech(context, text)
        // The app's own level, when he asked for it: one line at a time, on the accessibility
        // stream, with a gain this app owns. Anything that goes wrong falls back to the engine.
        if (Voice.enabled(context) && Voice.say(context, spokenText, flush = true)) return
        if (spokenText.isBlank()) return
        // Never go silent without a reason he can act on.
        val level = volume(context)
        if (level == 0) {
            Trace.event(context, "voice: volume 0 on " + stream(context) + ", using the other path")
            runCatching { tts?.setAudioAttributes(attributes(if (stream(context) == "accessibility") "media" else "accessibility")) }
        }
        runCatching {
            if (tts == null) start(context)
            if (!languageSet) {
                runCatching { tts?.language = Locale("ar") }
                languageSet = true
            }
            val id = "nawal-t-" + System.currentTimeMillis()
            finishedCallbacks[id] = onSpoken
            pendingText[id] = spokenText
            queuedAt[id] = System.currentTimeMillis()
            Trace.mark(
                context,
                "speak: try engine=" + (boundEngine ?: "default") + " chars=" + spokenText.length +
                    " volume=" + level + " path=" + stream(context) + " rate=" + rate(context),
            )
            val result = tts?.speak(spokenText, TextToSpeech.QUEUE_FLUSH, null, id)
            if (result != TextToSpeech.SUCCESS) {
                Trace.event(context, "voice: speak refused code=" + result)
                pendingText.remove(id)
                queuedAt.remove(id)
                onSpoken(0L)
            }
            // No stopwatch. The engine's own onStart decides whether a sentence started, and its
            // own onError decides whether it failed: a timer here spoke the description twice.
        }.onFailure { onSpoken(0L) }
    }

}

/** The proxy: register once, then one description per call. */
/** What the update route says is the newest build. */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val sha256: String,
    val url: String,
)

object Net {
    internal const val BASE = "https://nawal-proxy.hasanbelal2000.workers.dev"
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder().build()

    /** The newest published build, or null when the check cannot be made. */
    fun version(context: Context): UpdateInfo? = runCatching {
        val request = Request.Builder()
            .url(BASE + "/nawal/version.json")
            .header("x-device-id", deviceId(context))
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code !in 200..299) return null
            val json = JSONObject(response.body?.string().orEmpty())
            UpdateInfo(
                versionCode = json.optInt("versionCode"),
                versionName = json.optString("versionName"),
                size = json.optLong("size"),
                sha256 = json.optString("sha256"),
                url = json.optString("url"),
            )
        }
    }.getOrNull()

    /** What the server says is left today, in its own numbers. Null when it cannot be read. */
    fun quota(context: Context): Triple<Int, Int, Int>? {
        val token = Trace.token(context) ?: return null
        val request = Request.Builder()
            .url(BASE + "/nawal/quota")
            .header("Authorization", "Bearer " + token)
            .header("x-device-id", deviceId(context))
            .get()
            .build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                if (response.code !in 200..299) return null
                val text = response.body?.string().orEmpty()
                val json = JSONObject(text)
                Triple(json.optInt("remaining"), json.optInt("limit"), json.optInt("used"))
            }
        }.getOrNull()
    }

    /** The HTTP code of the last describe, so the caller can tell "no quota" from "no network". */
    @Volatile var lastCode: Int = 0
        private set

    /**
     * A screen is a different request from a camera frame: the worker answers it with a long
     * detailed reading, which needs longer timeouts than a one-sentence frame.
     */
    private val screenClient = OkHttpClient.Builder()
        .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(22, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    fun describe(context: Context, jpeg: ByteArray, mode: String = "describe", screen: Boolean = false): String {
        // A call that never happens must not inherit the last answer: a stale 429 from an earlier
        // attempt was enough to convince the app the whole day's quota was gone.
        lastCode = 0
        val token = Trace.token(context) ?: return ""
        val startedAt = System.currentTimeMillis()
        Trace.mark(context, "worker: sending " + jpeg.size + " bytes")
        val body = JSONObject().apply {
            put("image", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP))
            put("mode", if (screen) "screen" else mode)
        }.toString().toRequestBody(JSON)
        val request = Request.Builder()
            .url(BASE)
            .header("Authorization", "Bearer " + token)
            .header("x-device-id", deviceId(context))
            .post(body)
            .build()
        return runCatching {
            (if (screen) screenClient else client).newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                lastCode = response.code
                Trace.mark(
                    context,
                    "worker: code=" + response.code + " bytes=" + text.length +
                        " ms=" + (System.currentTimeMillis() - startedAt),
                )
                if (response.code in 200..299) {
                    val parsed = runCatching { JSONObject(text) }.getOrNull()
                    val answer = parsed?.optString("text").orEmpty().ifEmpty { if (parsed == null) text else "" }
                    val finish = parsed?.optString("finishReason").orEmpty()
                        .ifEmpty { parsed?.optString("finish").orEmpty() }
                    // Every cloud call says what came back, not only that it came: an empty body with
                    // no reason is what left thirteen frames silent and nothing to go on.
                    Trace.mark(
                        context,
                        "worker: answer chars=" + answer.length + " finish=" +
                            (finish.ifEmpty { "-" }) + " body=" + text.length,
                    )
                    answer
                } else ""
            }
        }.getOrDefault("")
    }

    private fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences("nawal_device", Context.MODE_PRIVATE)
        return prefs.getString("id", null) ?: ""
    }
}
