package com.basira.phone

import android.content.Context

/**
 * One door for translation, so swapping the engine later is one class and not a refactor.
 *
 * Today it is Marian: our own ONNX files on the phone, greedy decoding, capped length, and a cache
 * keyed on the sentence. ML Kit is the plan B if his numbers say this is still too slow; it would
 * be a second implementation behind this same function, not a change to the description path.
 */
object Translation {
    suspend fun translate(context: Context, english: String): String? =
        Translator.translate(context, english)

    fun isReady(context: Context): Boolean = Translator.isReady(context)
}
