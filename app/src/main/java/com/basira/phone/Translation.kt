package com.basira.phone

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation as MlKit
import com.google.mlkit.nl.translate.Translator as MlTranslator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * The translator: ML Kit en->ar on the phone, and nothing else.
 *
 * It works without a connection once the ~30 MB model is on the phone, so the model is fetched the
 * first time the camera opens. When ML Kit is missing or the model cannot be fetched, the app says
 * so once, in one short Arabic sentence, and stops trying: there is no second engine behind it.
 */
object Translation {
    private var ml: MlTranslator? = null
    private var modelReady = false
    private var broken = false
    private var announced = false

    /** What to tell him when the translator cannot work at all. Said once, never repeated. */
    const val NEEDS_DOWNLOAD = "المترجم يحتاج تنزيلاً لمرة واحدة. اتصل بالإنترنت مرة ثم أعد المحاولة."
    const val UNAVAILABLE = "المترجم غير متاح على هذا الهاتف."

    var lastError: String? = null
        private set

    private fun client(context: Context): MlTranslator? {
        ml?.let { return it }
        if (broken) return null
        return runCatching {
            MlKit.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(TranslateLanguage.ENGLISH)
                    .setTargetLanguage(TranslateLanguage.ARABIC)
                    .build(),
            ).also { ml = it }
        }.getOrElse { failure ->
            broken = true
            lastError = failure.javaClass.simpleName
            Trace.event(context, "mlkit: unavailable " + failure.javaClass.simpleName)
            null
        }
    }

    /** Fetches the en->ar model once. True when it is on the phone and usable. */
    suspend fun prepare(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (modelReady) return@withContext true
        val client = client(context) ?: return@withContext false
        val ok = runCatching {
            Tasks.await(
                client.downloadModelIfNeeded(DownloadConditions.Builder().build()),
                120,
                TimeUnit.SECONDS,
            )
            true
        }.getOrElse { failure ->
            lastError = failure.javaClass.simpleName
            Trace.event(context, "mlkit: model download failed " + failure.javaClass.simpleName)
            false
        }
        modelReady = ok
        if (ok) Trace.event(context, "mlkit: model ready")
        ok
    }

    fun isReady(context: Context): Boolean = modelReady || (client(context) != null && modelReady)

    suspend fun translate(context: Context, english: String): String? = withContext(Dispatchers.IO) {
        // A sentence that is already Arabic needs no translator, and pushing Arabic through an
        // English-to-Arabic engine turns a good sentence into a broken one.
        if (isArabic(english)) return@withContext english
        val client = client(context)
        if (client == null) {
            lastError = "mlkit unavailable"
            return@withContext null
        }
        val startedAt = System.currentTimeMillis()
        val text = runCatching { Tasks.await(client.translate(english), 20, TimeUnit.SECONDS) }.getOrElse { failure ->
            lastError = failure.javaClass.simpleName + ": " + (failure.message ?: "").take(60)
            Trace.event(context, "mlkit: translate failed " + lastError)
            null
        }
        if (text.isNullOrBlank()) {
            if (lastError == null) lastError = "empty translation"
            return@withContext null
        }
        modelReady = true
        Trace.event(
            context,
            "translate: mlkit ms=" + (System.currentTimeMillis() - startedAt) + " chars=" + text.length,
        )
        text
    }

    /** Mostly Arabic letters: the sentence is already in his language. */
    fun isArabic(text: String): Boolean {
        val letters = text.count { it.isLetter() }
        if (letters == 0) return false
        val arabic = text.count { it in '\u0600'..'\u06FF' }
        return arabic * 2 >= letters
    }

    /** One line for the log screen: whether the translator is usable on this phone. */
    fun state(context: Context): String = when {
        modelReady -> "المترجم: جاهز، ويعمل بلا إنترنت"
        broken -> "المترجم: غير متاح على هذا الهاتف"
        client(context) == null -> "المترجم: غير متاح"
        else -> "المترجم: يحتاج تنزيلاً لمرة واحدة"
    }

    /** True the first time it is asked, so the download sentence is said once and not repeated. */
    fun announceOnce(): Boolean {
        if (announced) return false
        announced = true
        return true
    }
}
