package com.basira.phone

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The screen description itself, apart from the service that captured the screen.
 *
 * Two routes can now take the picture: the accessibility service (silent, and the one the volume
 * keys use) and the system screen capture. Both must end in the same sentence in his ear and the
 * same text on the clipboard, so the describing lives here and the capture route stays outside.
 */
object ScreenDesc {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Describe [bytes] and speak it. [repeating] is true only for the repeating description, which
     * never touches the clipboard. [onResult] says whether a description came back, so the caller
     * can keep its own counters.
     */
    fun describe(
        context: Context,
        bytes: ByteArray,
        startedAt: Long,
        repeating: Boolean,
        route: String,
        onResult: (Boolean) -> Unit,
    ) {
        Trace.event(context, "screen: describe start bytes=" + bytes.size + " route=" + route)
        scope.launch {
            var answer = ""
            var fromOcr = false
            val line = runCatching {
                Sight.describe(
                    context,
                    bytes,
                    cloudFirst = !repeating,
                    detailed = true,
                    screen = true,
                    onAnswer = { text, ocr ->
                        answer = text
                        fromOcr = ocr
                    },
                )
            }
                .getOrElse { failure ->
                    Trace.event(context, "screen: describe failed " + failure.javaClass.simpleName)
                    ""
                }
            if (line.isBlank()) {
                Trace.event(context, "screen: fail reason=describe route=" + route)
                Speak.sayTimed(context, "ما وصل وصف للشاشة. جرّب مرة ثانية.") { }
                onResult(false)
                return@launch
            }
            Trace.event(
                context,
                "screen: described route=" + route + " ms=" + (System.currentTimeMillis() - startedAt) +
                    " chars=" + line.length,
            )
            Speak.sayTimed(context, line) { }
            if (!repeating) copyText(context, answer, fromOcr)
            onResult(true)
        }
    }

    /**
     * The text on the glass goes to the clipboard, and he hears one short line about it.
     *
     * The line is queued behind the description, never over it: the description owns the voice.
     */
    private fun copyText(context: Context, answer: String, fromOcr: Boolean) {
        // A read is already the screen's text: it is copied as it came, not filtered again.
        val copied = if (fromOcr) ScreenText.Copied(answer.trim(), whole = false) else ScreenText.extract(answer)
        if (copied == null) {
            Trace.event(context, "screen: copy skipped reason=noText chars=" + answer.length)
            Speak.sayNext(context, "ما في نص بالشاشة")
            return
        }
        val ok = ScreenText.copy(context, copied.text)
        Trace.event(
            context,
            "screen: copy ok=" + ok + " chars=" + copied.text.length + " whole=" + copied.whole +
                " source=" + answer.length,
        )
        val notice = when {
            !ok -> "ما قدرت أنسخ النص."
            copied.whole -> "ما قدرت أفصل النص، فنسخت الوصف كامل."
            else -> "نسخت النص."
        }
        Speak.sayNext(context, notice)
    }
}

/**
 * Which route takes the screen picture.
 *
 * «تلقائي» is the default and the one he should never have to think about: the accessibility service
 * when it is running, exactly as today, and the system capture when it is not. «خدمة الوصول» pins
 * the silent route, «بدون خدمة الوصول» pins the system one for the times he turns the service off.
 */
object ScreenRoute {
    const val AUTO = "auto"
    const val SERVICE = "service"
    const val PROJECTION = "projection"

    private fun prefs(context: Context) = context.getSharedPreferences("nawal", Context.MODE_PRIVATE)

    fun mode(context: Context): String =
        when (prefs(context).getString("screen_route", AUTO)) {
            SERVICE -> SERVICE
            PROJECTION -> PROJECTION
            else -> AUTO
        }

    fun setMode(context: Context, value: String) {
        val clean = when (value) {
            SERVICE -> SERVICE
            PROJECTION -> PROJECTION
            else -> AUTO
        }
        prefs(context).edit().putString("screen_route", clean).apply()
        Trace.event(context, "screen: route=" + clean)
    }

    fun label(context: Context): String = when (mode(context)) {
        SERVICE -> "خدمة الوصول"
        PROJECTION -> "بدون خدمة الوصول"
        else -> "تلقائي"
    }

    fun next(current: String): String = when (current) {
        AUTO -> SERVICE
        SERVICE -> PROJECTION
        else -> AUTO
    }
}
