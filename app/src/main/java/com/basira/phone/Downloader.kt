package com.basira.phone

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * One downloader for every file the app fetches: the on-device model and the three translator
 * files.
 *
 * It streams to disk instead of holding a whole file in memory, resumes a half-finished file with
 * a Range request, retries a dropped transfer a bounded number of times, follows the CDN redirect
 * HuggingFace answers with, and writes down every step so a failure on his phone can be read
 * rather than guessed. It takes a logger instead of a Context so the same code can be tested off
 * the phone, against a real HTTP server.
 */
object Downloader {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.MINUTES)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private const val CHUNK = 64 * 1024

    /** True when the phone has room for [need] bytes plus headroom. */
    fun hasRoom(freeBytes: Long, need: Long): Boolean = freeBytes > need + 64L * 1024 * 1024

    /**
     * Downloads [urls] (tried in order) into [target]. Returns true only when the file on disk has
     * [size] bytes and hashes to [sha]. Every step goes to [log].
     */
    fun fetch(
        log: (String) -> Unit,
        name: String,
        urls: List<String>,
        target: File,
        size: Long,
        sha: String,
        attempts: Int = 3,
        progress: (Long, Long) -> Unit = { _, _ -> },
        cancelled: () -> Boolean = { false },
    ): Boolean {
        if (target.isFile && target.length() == size && sha256(target) == sha) {
            log("download: " + name + " already whole")
            return true
        }
        val part = File(target.parentFile, target.name + ".part")
        var lastReason = ""
        for (url in urls) {
            for (attempt in 1..attempts) {
                if (part.isFile && part.length() > size) part.delete()
                val start = if (part.isFile) part.length() else 0L
                val request = Request.Builder()
                    .url(url)
                    .apply { if (start > 0) header("Range", "bytes=" + start + "-") }
                    .build()
                val ok = runCatching {
                    client.newCall(request).execute().use { response ->
                        log(
                            "download: " + name + " try=" + attempt + " code=" + response.code +
                                " host=" + response.request.url.host + " resumeFrom=" + start,
                        )
                        if (response.code == 404) {
                            lastReason = "http 404"
                            return@use false
                        }
                        if (response.code !in 200..299) {
                            lastReason = "http " + response.code
                            return@use false
                        }
                        val body = response.body ?: run { lastReason = "no body"; return@use false }
                        val append = start > 0 && response.code == 206
                        var written = if (append) start else 0L
                        java.io.FileOutputStream(part, append).use { out ->
                            body.byteStream().use { input ->
                                val buffer = ByteArray(CHUNK)
                                var lastPercent = -1
                                progress(written, size)
                                while (true) {
                                    if (cancelled()) {
                                        lastReason = "cancelled"
                                        log("download: " + name + " cancelled at " + written)
                                        return@use false
                                    }
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    out.write(buffer, 0, read)
                                    written += read
                                    val percent = if (size > 0) (written * 100 / size).toInt() else 0
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        progress(written, size)
                                        // Every change of the number, so the log shows the shape of
                                        // a slow download and not only its tenths.
                                        log("download: " + name + " " + percent + "% " + written + "/" + size)
                                    }
                                }
                                out.flush()
                            }
                        }
                        if (part.length() != size) {
                            lastReason = "size " + part.length() + " of " + size
                            log("download: " + name + " " + lastReason)
                            false
                        } else if (sha256(part) != sha) {
                            lastReason = "hash mismatch"
                            log("download: " + name + " hash mismatch")
                            part.delete()
                            false
                        } else {
                            part.renameTo(target)
                            log("download: " + name + " ready " + target.length())
                            true
                        }
                    }
                }.getOrElse { failure ->
                    lastReason = failure.javaClass.simpleName + ": " + (failure.message ?: "").take(80)
                    log("download: " + name + " attempt " + attempt + " threw " + lastReason)
                    false
                }
                if (ok) return true
            }
        }
        log("download: " + name + " gave up: " + lastReason)
        return false
    }

    /**
     * Why a download stopped, in one Arabic sentence he can act on.
     *
     * The last line of the log already carries the reason; this only says it in words he can use,
     * because a download that stops must never stop silently.
     */
    fun reasonAr(line: String): String = when {
        line.isBlank() -> "لم يصل شيء من الخادم."
        line.contains("cancelled") -> "أوقفت التنزيل."
        line.contains("404") -> "الملف غير موجود على الخادم."
        line.contains("hash mismatch") -> "الملف نزل تالفاً."
        line.contains("size ") -> "التنزيل توقف قبل أن يكتمل."
        line.contains("http 5") -> "الخادم لا يستجيب الآن."
        line.contains("http ") -> "الخادم رفض الطلب."
        line.contains("UnknownHost", true) || line.contains("resolve", true) -> "لا يوجد اتصال بالإنترنت."
        line.contains("Timeout", true) -> "الاتصال بطيء جداً."
        line.contains("Socket", true) || line.contains("Connect", true) || line.contains("IOException", true) ->
            "انقطع الاتصال أثناء التنزيل."
        else -> "توقف التنزيل."
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(CHUNK)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
