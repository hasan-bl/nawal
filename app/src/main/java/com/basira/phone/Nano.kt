package com.basira.phone

import android.content.Context
import com.google.mlkit.genai.imagedescription.ImageDescription
import com.google.mlkit.genai.imagedescription.ImageDescriberOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Gemini Nano on this phone: is it there at all?
 *
 * Nothing describes with it yet. The engine is LiteRT-LM on the CPU, and a model that runs on the
 * phone's own silicon would be the same quality for less time - but only on a phone that has it.
 * This asks the question the SDK exists to answer, and writes the answer down where it can be read.
 */
object Nano {

    /** The last answer, in one Arabic line, for the screen and the log. */
    @Volatile
    var status: String = "لم يُفحص بعد"
        private set

    /** The SDK's own name for what it found: AVAILABLE, DOWNLOADABLE, DOWNLOADING, UNAVAILABLE. */
    @Volatile
    var code: String = ""
        private set

    private fun name(value: Int): String = when (value) {
        0 -> "UNAVAILABLE"
        1 -> "DOWNLOADABLE"
        2 -> "DOWNLOADING"
        3 -> "AVAILABLE"
        else -> "UNKNOWN(" + value + ")"
    }

    private fun arabic(value: String): String = when (value) {
        "AVAILABLE" -> "متاح على هذا الهاتف"
        "DOWNLOADABLE" -> "يحتاج تنزيلاً أولاً"
        "DOWNLOADING" -> "قيد التنزيل الآن"
        "UNAVAILABLE" -> "غير متاح على هذا الهاتف"
        else -> value
    }

    /** One question, one answer, written down. Never throws: a check that fails is an answer too. */
    suspend fun check(context: Context): String = withContext(Dispatchers.IO) {
        val line = runCatching {
            val options = ImageDescriberOptions.builder(context).build()
            val describer = ImageDescription.getClient(options)
            // A Guava future, not a GMS task: the SDK answers on its own executor.
            val found = describer.checkFeatureStatus().get(20, TimeUnit.SECONDS)
            runCatching { describer.close() }
            code = name(found)
            "Gemini Nano: " + arabic(code) + " (" + code + ")"
        }.getOrElse { failure ->
            code = "ERROR"
            "Gemini Nano: تعذّر الفحص، " + failure.javaClass.simpleName + ": " +
                (failure.message ?: "").take(120)
        }
        status = line
        Trace.event(context, "nano: " + line)
        line
    }
}
