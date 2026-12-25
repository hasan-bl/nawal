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
 * One door for translation.
 *
 * ML Kit en->ar on the phone is the primary path, as he asked: it is the fast one, and it needs no
 * model files of ours. Marian stays behind this same function as the fallback for a phone without
 * Google services, or when ML Kit cannot translate for any reason.
 */
object Translation {
    private var ml: MlTranslator? = null
    private var mlBroken = false

    private fun mlTranslator(context: Context): MlTranslator? {
        ml?.let { return it }
        if (mlBroken) return null
        return runCatching {
            MlKit.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(TranslateLanguage.ENGLISH)
                    .setTargetLanguage(TranslateLanguage.ARABIC)
                    .build(),
            ).also { ml = it }
        }.getOrElse { failure ->
            mlBroken = true
            Trace.mark(context, "mlkit: unavailable " + failure.javaClass.simpleName)
            null
        }
    }

    /** Fetches the en->ar model once, so the first description does not wait for it. */
    suspend fun prepare(context: Context): Boolean = withContext(Dispatchers.IO) {
        val client = mlTranslator(context) ?: return@withContext false
        runCatching {
            Tasks.await(
                client.downloadModelIfNeeded(DownloadConditions.Builder().build()),
                120,
                TimeUnit.SECONDS,
            )
            Trace.mark(context, "mlkit: model ready")
            true
        }.getOrElse { failure ->
            Trace.mark(context, "mlkit: model download failed " + failure.javaClass.simpleName)
            false
        }
    }

    suspend fun translate(context: Context, english: String): String? = withContext(Dispatchers.IO) {
        val client = mlTranslator(context)
        if (client != null) {
            val startedAt = System.currentTimeMillis()
            val text = runCatching { Tasks.await(client.translate(english), 20, TimeUnit.SECONDS) }.getOrNull()
            if (!text.isNullOrBlank()) {
                Trace.mark(
                    context,
                    "translate: mlkit ms=" + (System.currentTimeMillis() - startedAt) + " chars=" + text.length,
                )
                return@withContext text
            }
            Trace.mark(context, "translate: mlkit missed, marian fallback")
        }
        Translator.translate(context, english)
    }

    fun isReady(context: Context): Boolean = mlTranslator(context) != null || Translator.isReady(context)
}
