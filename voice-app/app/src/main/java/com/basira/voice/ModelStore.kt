package com.basira.voice

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** The voice files: one download, then it works with no connection. */
object ModelStore {
    const val ONNX = "ar_JO-kareem-medium.onnx"
    const val ONNX_SIZE = 63_201_421L
    const val ZIP_SIZE = 67_360_255L
    const val ZIP_SHA = "ca1ec89171287988467b3e88c30242042630f51179d66cdad36bdef12e883833"
    const val URL_ZIP = "https://github.com/hasan-bl/nawal/releases/download/tts-v1/kareem-ar-tts.zip"

    fun dir(context: Context): File = File(context.filesDir, "voice").apply { mkdirs() }

    fun onnx(context: Context): File = File(dir(context), ONNX)

    fun ready(context: Context): Boolean = onnx(context).isFile && onnx(context).length() == ONNX_SIZE

    fun partial(context: Context): Long = File(dir(context), "voice.zip.part").let {
        if (it.isFile) it.length() else 0L
    }

    @Volatile
    var cancelled = false

    /** Downloads and unpacks the voice. Returns false, quietly, when anything goes wrong. */
    fun download(context: Context, progress: (Long, Long) -> Unit = { _, _ -> }): Boolean {
        if (ready(context)) return true
        cancelled = false
        val part = File(dir(context), "voice.zip.part")
        val zip = File(dir(context), "voice.zip")
        val ok = runCatching { fetch(part, progress) }.getOrDefault(false)
        if (!ok) return false
        if (part.length() != ZIP_SIZE || sha256(part) != ZIP_SHA) {
            part.delete()
            return false
        }
        if (!part.renameTo(zip)) return false
        val unpacked = runCatching { unzip(zip, dir(context)) }.getOrDefault(false)
        zip.delete()
        return unpacked && ready(context)
    }

    private fun fetch(part: File, progress: (Long, Long) -> Unit): Boolean {
        var start = if (part.isFile) part.length() else 0L
        if (start > ZIP_SIZE) {
            part.delete()
            start = 0
        }
        val connection = (URL(URL_ZIP).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 30000
            instanceFollowRedirects = true
            if (start > 0) setRequestProperty("Range", "bytes=" + start + "-")
        }
        connection.connect()
        val code = connection.responseCode
        if (code !in 200..299) {
            connection.disconnect()
            return false
        }
        val append = start > 0 && code == 206
        var written = if (append) start else 0L
        connection.inputStream.use { input ->
            java.io.FileOutputStream(part, append).use { out ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    if (cancelled) return false
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    written += read
                    progress(written, ZIP_SIZE)
                }
                out.flush()
            }
        }
        connection.disconnect()
        return part.length() == ZIP_SIZE
    }

    private fun unzip(zip: File, target: File): Boolean {
        ZipInputStream(zip.inputStream().buffered()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                val out = File(target, entry.name)
                if (!out.canonicalPath.startsWith(target.canonicalPath)) continue
                if (entry.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { stream -> input.copyTo(stream) }
                }
                input.closeEntry()
            }
        }
        return true
    }

    fun sha256(file: File): String {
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
}
