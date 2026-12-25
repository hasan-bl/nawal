package com.basira.phone

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The three translator files, fetched through the app's own downloader from the host the app will
 * use first: our worker. The bytes must hash to the pins.
 */
class TranslatorSourceTest {

    private fun dir(): File = File(System.getProperty("java.io.tmpdir"), "dl-src-" + System.nanoTime()).apply { mkdirs() }

    private fun fetch(name: String, url: String, size: Long, sha: String): Pair<Boolean, List<String>> {
        val lines = ArrayList<String>()
        val ok = Downloader.fetch(
            log = { lines.add(it) },
            name = name,
            urls = listOf(url),
            target = File(dir(), name),
            size = size,
            sha = sha,
            attempts = 2,
        )
        return ok to lines
    }

    @Test
    fun workerServesTokenizerWhole() {
        val (ok, lines) = fetch(
            "tokenizer.json",
            "https://nawal-proxy.hasanbelal2000.workers.dev/nawal/models/tokenizer.json",
            6_748_848L,
            "109bb62e1c598287f5960616c869e15be54785a3c2906903dafe044241d50b61",
        )
        lines.forEach { println("TRACE " + it) }
        assertTrue("worker tokenizer fetch", ok)
    }

    @Test
    fun workerServesEncoderWhole() {
        val (ok, lines) = fetch(
            "encoder.onnx",
            "https://nawal-proxy.hasanbelal2000.workers.dev/nawal/models/encoder.onnx",
            51_773_854L,
            "53c354d87ced44b39085fe8a46a25f09ea4578d442dbce9663f3977228f8a04e",
        )
        lines.forEach { println("TRACE " + it) }
        assertTrue("worker encoder fetch", ok)
    }

    @Test
    fun workerServesDecoderWhole() {
        val (ok, lines) = fetch(
            "decoder.onnx",
            "https://nawal-proxy.hasanbelal2000.workers.dev/nawal/models/decoder.onnx",
            58_707_418L,
            "94e6bdf90866151787d014b7b77be0adb0f036418ee04d235ec01238aa8426b9",
        )
        lines.forEach { println("TRACE " + it) }
        assertTrue("worker decoder fetch", ok)
    }
}
