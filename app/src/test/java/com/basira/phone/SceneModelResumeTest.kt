package com.basira.phone

import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The real thing, at the real size: the 363 MB scene model from our own worker. The transfer is
 * interrupted on purpose past 100 MB, exactly as a dropped line would, and the app's downloader
 * must resume from the partial file and finish with the pinned hash.
 */
class SceneModelResumeTest {

    private val url = "https://nawal-proxy.hasanbelal2000.workers.dev/nawal/models/SmolVLM2-500M.litertlm"
    private val size = 363_085_824L
    private val sha = "7b432bbc0a5c54ba15ecb2f039a7711c1cfb1fe38badec01397a076b5043f74e"
    private val interruptAfter = 120L * 1024 * 1024

    @Test
    fun resumesPastHundredMegabytes() {
        val dir = File(System.getProperty("java.io.tmpdir"), "dl-model-" + System.nanoTime()).apply { mkdirs() }
        val target = File(dir, "SmolVLM2-500M.litertlm")
        val part = File(dir, target.name + ".part")

        // A real transfer that dies on purpose: read 120 MB from the worker, then drop the socket.
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 20000
        connection.readTimeout = 60000
        connection.inputStream.use { input ->
            FileOutputStream(part).use { output ->
                val buffer = ByteArray(64 * 1024)
                var written = 0L
                while (written < interruptAfter) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    written += read
                }
                output.flush()
                println("TRACE interrupted at " + written + " bytes")
            }
        }
        connection.disconnect()
        assertTrue("expected a partial file past 100 MB", part.length() > 100L * 1024 * 1024)

        val lines = ArrayList<String>()
        val ok = Downloader.fetch(
            log = { lines.add(it) },
            name = "model",
            urls = listOf(url),
            target = target,
            size = size,
            sha = sha,
            attempts = 2,
        )
        lines.forEach { println("TRACE " + it) }
        assertTrue("resumed download should complete", ok)
        assertEquals(size, target.length())
        assertEquals(sha, Downloader.sha256(target))
        assertTrue("the resume must have used a Range request", lines.any { it.contains("resumeFrom=") && !it.contains("resumeFrom=0") })
    }
}
