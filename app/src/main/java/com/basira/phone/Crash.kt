package com.basira.phone

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.TimeUnit

/**
 * Every death leaves a body.
 *
 * Three crashes went by with nothing in the reports: the worker accepts `kind=crash` with the stack
 * in `rawExcerpt`, and the app never sent one, so a crash looked exactly like the phone going quiet.
 * This writes the stack to a file first, because the process is about to die and nothing after this
 * point is guaranteed, then tries to send it, and if the send does not make it the file is sent at
 * the next start before anything else happens.
 */
object Crash {

    private const val FILE = "crash-pending.txt"

    /** The worker's budget is per device per day: ten a session is plenty to see a pattern. */
    private const val MAX_PER_SESSION = 10

    private const val MAX_CHARS = 8_000

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    @Volatile private var installed = false
    private var sent = 0

    fun install(context: Context) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            installed = true
        }
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(app, thread, error) }
            // The system still gets its own turn: its crash dialog and its own log stay intact.
            if (previous != null) {
                runCatching { previous.uncaughtException(thread, error) }
            } else {
                runCatching { android.os.Process.killProcess(android.os.Process.myPid()) }
            }
        }
        Thread({
            runCatching { sendPending(app) }
        }, "crash-pending").start()
        Trace.mark(app, "crash: handler installed")
    }

    /** A death from a previous run, sent before anything else asks for the network. */
    fun sendPending(context: Context) {
        val file = File(context.filesDir, FILE)
        if (!file.exists()) return
        val all = runCatching { file.readText() }.getOrNull().orEmpty()
        if (all.isBlank()) {
            runCatching { file.delete() }
            return
        }
        var left = ""
        var ok = 0
        for (block in all.split("\n---\n")) {
            if (block.isBlank()) continue
            if (send(context, block)) ok++ else left += block + "\n---\n"
        }
        runCatching {
            if (left.isBlank()) file.delete() else file.writeText(left)
        }
        Trace.mark(context, "crash: pending sent=" + ok)
    }

    private fun record(context: Context, thread: Thread, error: Throwable) {
        val stack = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val block = "crash at " + System.currentTimeMillis() + " version=" + version(context) +
            " thread=" + thread.name + " sdk=" + android.os.Build.VERSION.SDK_INT + "\n" + stack
        // The file first: nothing after this is certain.
        runCatching { File(context.filesDir, FILE).appendText(block + "\n---\n") }
        runCatching { Trace.mark(context, "crash: " + error.javaClass.name + " " + (error.message ?: "").take(80)) }
        if (send(context, block)) {
            val file = File(context.filesDir, FILE)
            runCatching { if (file.readText().contains(block)) file.delete() }
        }
    }

    /** One report, with the whole stack in rawExcerpt. False means it must wait for the next start. */
    private fun send(context: Context, block: String): Boolean {
        if (sent >= MAX_PER_SESSION) return false
        val token = Trace.token(context) ?: return false
        sent++
        val first = block.lineSequence().firstOrNull().orEmpty()
        return runCatching {
            val body = JSONObject().apply {
                put("appVersion", version(context))
                put("model", "SMOL")
                put("path", "crash")
                put("kind", "crash")
                // rawExcerpt is clipped to 160 characters by the worker, which cuts a stack in
                // the middle. message has room for four thousand, so the crash goes there whole.
                put("message", block.take(4000))
                put("rawExcerpt", block.take(MAX_CHARS))
            }.toString().toRequestBody(JSON)
            val request = Request.Builder()
                .url(Trace.BASE + "/nawal/report")
                .header("Authorization", "Bearer " + token)
                .header("x-device-id", deviceId(context))
                .post(body)
                .build()
            client.newCall(request).execute().use { response -> response.code in 200..299 }
        }.getOrDefault(false)
    }

    private fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences("nawal_device", Context.MODE_PRIVATE)
        prefs.getString("id", null)?.let { return it }
        return "unknown"
    }

    private fun version(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        (info.versionName ?: "?") + " (" + code + ")"
    }.getOrDefault("?")
}
