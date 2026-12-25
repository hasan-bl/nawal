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
    // The size of the file as it comes out of this archive, not the size listed on the model page.
    const val ONNX_SIZE = 63_149_190L
    const val ONNX_SHA = "e8cf4ac98d47831f8a8150b90d25938b74bb6168cd03f431a8d43aa8bc8d8309"
    /** Bytes needed on top of the archive: the unpacked files plus a margin. */
    const val NEEDED_FREE = 220L * 1024 * 1024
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
    fun download(
        context: Context,
        progress: (Long, Long) -> Unit = { _, _ -> },
        stage: (String) -> Unit = {},
    ): Boolean {
        if (ready(context)) return true
        cancelled = false
        val free = runCatching { context.filesDir.usableSpace }.getOrDefault(0L)
        if (free < NEEDED_FREE) {
            stage("لا توجد مساحة كافية. التنزيل يحتاج نحو مئتي ميغا فارغة، والمتاح " + free / (1024 * 1024) + " ميغا.")
            return false
        }
        val part = File(dir(context), "voice.zip.part")
        val zip = File(dir(context), "voice.zip")
        stage("أنزّل الصوت")
        val ok = runCatching { fetch(part, progress) }.getOrDefault(false)
        if (!ok) {
            stage(if (cancelled) "أوقفت التنزيل" else "تعذّر التنزيل. تحقّق من الاتصال ثم أعد المحاولة.")
            return false
        }
        stage("أتحقق من الملف")
        if (part.length() != ZIP_SIZE || sha256(part) != ZIP_SHA) {
            part.delete()
            stage("الملف المنزّل تالف. أعد المحاولة من جديد.")
            return false
        }
        if (!part.renameTo(zip)) {
            stage("تعذّر تجهيز الملف للفك.")
            return false
        }
        stage("أفكّ الملف")
        val unpacked = runCatching { unzip(zip, dir(context)) }.getOrDefault(false)
        zip.delete()
        if (!unpacked) {
            stage("تعذّر فك الملف. أعد المحاولة.")
            return false
        }
        val onnx = onnx(context)
        if (!onnx.isFile || onnx.length() != ONNX_SIZE || sha256(onnx) != ONNX_SHA) {
            stage("ملف الصوت غير مكتمل بعد الفك. أعد التنزيل.")
            return false
        }
        stage("الصوت جاهز")
        return true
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
