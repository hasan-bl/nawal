package com.basira.phone

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The download path, tested for real: a live HTTPS fetch that redirects, a connection killed
 * half way through a file, and a resume that finishes it. No mocks.
 */
class DownloaderTest {

    private fun tempDir(): File = File(System.getProperty("java.io.tmpdir"), "dl-test-" + System.nanoTime()).apply { mkdirs() }

    /** The real thing: HuggingFace answers with a redirect to a CDN; the bytes must still verify. */
    @Test
    fun realFetchFollowsRedirectAndVerifies() {
        val dir = tempDir()
        val target = File(dir, "tokenizer.json")
        val lines = ArrayList<String>()
        val ok = Downloader.fetch(
            log = { lines.add(it) },
            name = "tokenizer",
            urls = listOf("https://huggingface.co/Xenova/opus-mt-en-ar/resolve/main/tokenizer.json"),
            target = target,
            size = 6_748_848L,
            sha = "109bb62e1c598287f5960616c869e15be54785a3c2906903dafe044241d50b61",
            attempts = 2,
        )
        lines.forEach { println("TRACE " + it) }
        assertTrue("expected the fetch to succeed", ok)
        assertEquals(6_748_848L, target.length())
        assertEquals("109bb62e1c598287f5960616c869e15be54785a3c2906903dafe044241d50b61", Downloader.sha256(target))
    }

    /** His failure: the line dies mid-file. The retry must resume, not start over. */
    @Test
    fun killedConnectionResumesAndCompletes() {
        val payload = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
        val expectedSha = Downloader.sha256(File.createTempFile("sha", ".bin").apply { writeBytes(payload) })
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val served = ArrayList<String>()
        var first = true
        server.createContext("/file.bin") { exchange: HttpExchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            served.add("range=" + range)
            val from = range?.removePrefix("bytes=")?.substringBefore("-")?.toIntOrNull() ?: 0
            if (first) {
                // First attempt: promise the whole file, send one megabyte, then drop the connection.
                first = false
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.write(payload, 0, 1024 * 1024)
                exchange.responseBody.flush()
                exchange.close()
                return@createContext
            }
            val slice = payload.copyOfRange(from, payload.size)
            exchange.responseHeaders.add("Content-Range", "bytes " + from + "-" + (payload.size - 1) + "/" + payload.size)
            exchange.sendResponseHeaders(206, slice.size.toLong())
            exchange.responseBody.write(slice)
            exchange.close()
        }
        server.start()
        val port = server.address.port
        val dir = tempDir()
        val target = File(dir, "file.bin")
        val lines = ArrayList<String>()
        val ok = Downloader.fetch(
            log = { lines.add(it) },
            name = "file",
            urls = listOf("http://127.0.0.1:" + port + "/file.bin"),
            target = target,
            size = payload.size.toLong(),
            sha = expectedSha,
            attempts = 3,
        )
        server.stop(0)
        lines.forEach { println("TRACE " + it) }
        served.forEach { println("SERVER " + it) }
        assertTrue("expected the resumed fetch to succeed", ok)
        assertEquals(payload.size.toLong(), target.length())
        assertEquals(expectedSha, Downloader.sha256(target))
        assertTrue("the retry should have asked for a range", served.any { it.startsWith("range=bytes=") })
    }

    /** A dead first host must not stop the second one from delivering the file. */
    @Test
    fun fallsBackToTheNextHost() {
        val payload = ByteArray(256 * 1024) { (it % 97).toByte() }
        val expectedSha = Downloader.sha256(File.createTempFile("sha2", ".bin").apply { writeBytes(payload) })
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/good.bin") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.write(payload)
            exchange.close()
        }
        server.createContext("/missing.bin") { exchange ->
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        server.start()
        val port = server.address.port
        val dir = tempDir()
        val target = File(dir, "good.bin")
        val lines = ArrayList<String>()
        val ok = Downloader.fetch(
            log = { lines.add(it) },
            name = "good",
            urls = listOf("http://127.0.0.1:$port/missing.bin", "http://127.0.0.1:$port/good.bin"),
            target = target,
            size = payload.size.toLong(),
            sha = expectedSha,
            attempts = 1,
        )
        server.stop(0)
        lines.forEach { println("TRACE " + it) }
        assertTrue(ok)
        assertEquals(expectedSha, Downloader.sha256(target))
    }

    /** A file that arrives whole but wrong must be rejected, not kept. */
    @Test
    fun wrongBytesAreRejected() {
        val payload = ByteArray(1024) { 7 }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/bad.bin") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.write(payload)
            exchange.close()
        }
        server.start()
        val port = server.address.port
        val target = File(tempDir(), "bad.bin")
        val lines = ArrayList<String>()
        val ok = Downloader.fetch(
            log = { lines.add(it) },
            name = "bad",
            urls = listOf("http://127.0.0.1:$port/bad.bin"),
            target = target,
            size = payload.size.toLong(),
            sha = "00".repeat(32),
            attempts = 1,
        )
        server.stop(0)
        lines.forEach { println("TRACE " + it) }
        assertFalse(ok)
        assertFalse("a file that failed its hash must not be left in place", target.exists())
    }
}
