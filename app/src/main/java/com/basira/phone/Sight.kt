package com.basira.phone

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A screen, described by the same rules as a camera frame.
 *
 * The mode is the one he chose: the cloud when a network answers, the phone when it does not. The
 * same gates stand between the model and his ear, because a screen deserves no less care than a
 * street: nothing English, nothing that is the app's own interface, and one sentence.
 */
object Sight {

    /** What he hears when a camera frame cannot be described: never a sentence about a screen. */
    private const val CAMERA_FAILED = "ما قدرت أصف المشهد. ثبّت الهاتف أو أضف ضوءاً ثم أعد المحاولة."

    suspend fun describe(
        context: Context,
        jpeg: ByteArray,
        cloudFirst: Boolean = false,
        detailed: Boolean = false,
        screen: Boolean = false,
        onAnswer: ((String, Boolean) -> Unit)? = null,
    ): String {
        // Text on glass is text: the screen is read before it is described, and the read needs no
        // network at all. Only the screen takes this road; a camera frame is still described.
        if (screen) {
            val textMode = Ocr.mode(context)
            if (textMode != Ocr.MODEL) {
                val readStartedAt = System.currentTimeMillis()
                val read = withContext(Dispatchers.IO) { Ocr.read(context, jpeg) }
                val readMs = read?.ms ?: (System.currentTimeMillis() - readStartedAt)
                Trace.event(
                    context,
                    "sight: ocr used=" + (read != null) + " chars=" + (read?.chars ?: 0) + " ms=" + readMs +
                        " coverage=" + String.format(java.util.Locale.US, "%.2f", read?.coverage ?: 0.0) +
                        " confidence=" + (read?.confidence ?: 0) + " mode=" + textMode,
                )
                if (read != null && read.chars >= Ocr.MIN_CHARS) {
                    onAnswer?.invoke(read.text, true)
                    val note = if (read.coverage < Ocr.SPARSE) " وفي الشاشة عناصر بلا نص." else ""
                    return read.text + note
                }
                if (textMode == Ocr.OCR) {
                    Trace.event(context, "sight: ocr found no text and the mode is OCR")
                    return "ما في نص بالشاشة."
                }
            }
        }
        val mode = Describe.mode(context)
        val modelReady = Local.ready(context)
        val online = if (mode == Describe.CLOUD) true else withContext(Dispatchers.IO) { Describe.online(context) }
        // One screenshot is the shot he wants the best answer for: the cloud first, whatever the
        // general switch says, and the phone only as the fallback.
        val side = Describe.screenSide(
            mode = mode,
            online = online,
            quotaSpent = Describe.quotaSpent(context),
            modelReady = modelReady,
            single = cloudFirst,
        )
        Trace.event(
            context,
            "sight: mode=" + mode + " side=" + side + " sent=" + (if (screen) "screen" else "camera") +
                " online=" + online + " model=" + modelReady +
                " cloudFirst=" + cloudFirst + " detailed=" + detailed,
        )
        var fellBack = false
        var lastCode = 0
        if (side == Describe.CLOUD) {
            val startedAt = System.currentTimeMillis()
            // The mode goes with the frame: a camera frame is never sent as a screen, or the worker
            // answers the "read the text" prompt and truthfully says there is none.
            val cloud = withContext(Dispatchers.IO) { Net.describe(context, jpeg, screen = screen) }
            Trace.event(
                context,
                "sight: cloud ms=" + (System.currentTimeMillis() - startedAt) +
                    " chars=" + cloud.length + " code=" + Net.lastCode,
            )
            if (cloud.isNotBlank()) {
                Describe.cloudAnswered()
                Trace.event(
                    context,
                    "sight: cloud code=" + Net.lastCode + " len=" + cloud.length + " head=" + cloud.take(60),
                )
                val clean = Arabic.cleanArabic(Arabic.arabize(cloud.trim()))
                val reason = if (screen) Arabic.screenRejectReason(clean) else Arabic.cameraRejectReason(clean)
                if (reason == null) {
                    Trace.event(
                        context,
                        "sight: cloud answer accepted lang=" +
                            (if (Arabic.hasArabic(clean)) "ar" else "other") + " chars=" + clean.length,
                    )
                    onAnswer?.invoke(clean, false)
                    return clean
                }
                // Only three answers are turned away now: nothing, no letters, or the model
                // refusing the job. Anything else is the screen's own text and is spoken, so the
                // phone's vague one-line guess never takes the place of a readable answer.
                Trace.event(
                    context,
                    "sight: cloud answer rejected reason=" + reason + " chars=" + clean.length +
                        " head=" + clean.take(40),
                )
            } else {
                Trace.event(context, "sight: cloud empty code=" + Net.lastCode)
            }
            lastCode = Net.lastCode
            Describe.cloudFailed(context, Net.lastCode)
            fellBack = true
        }
        if (!modelReady) {
            return if (screen) "ما في نموذج وصف على الجهاز، وما وصل وصف من الإنترنت." else CAMERA_FAILED
        }
        if (!Translation.isReady(context)) {
            val prepared = withContext(Dispatchers.IO) { Translation.prepare(context) }
            Trace.event(context, "sight: translator prepare ok=" + prepared)
            if (!prepared) return if (screen) "المترجم غير جاهز، فما قدرت أصف الشاشة." else CAMERA_FAILED
        }
        val startedAt = System.currentTimeMillis()
        var english = withContext(Dispatchers.IO) { Local.describe(context, jpeg, screen = detailed) }
        Trace.event(
            context,
            "sight: model ms=" + (System.currentTimeMillis() - startedAt) + " chars=" + english.length +
                " head=" + english.take(60),
        )
        if (detailed && Arabic.refusal(Arabic.cleanEnglish(Arabic.stripNoise(english)))) {
            // The model refused: ask the plainest question once before giving up on it.
            Trace.event(context, "sight: model refused, asking again plainly")
            english = withContext(Dispatchers.IO) {
                Local.describe(context, jpeg, retry = true, screen = true)
            }
            Trace.event(context, "sight: model retry chars=" + english.length + " head=" + english.take(60))
        }
        // A screen is described in full: every element, every number, in order. Only a camera
        // frame is cut to one sentence.
        val cleaned = Arabic.trimIncomplete(
            Arabic.cleanEnglish(Arabic.stripNoise(english)).let { if (detailed) it else Arabic.firstSentence(it) },
        )
        if (!Arabic.usable(cleaned)) return if (screen) "ما قدرت أصف هذه الشاشة." else CAMERA_FAILED
        val arabic = withContext(Dispatchers.IO) { Translation.translate(context, cleaned) }
        if (arabic.isNullOrBlank()) return if (screen) "ما قدرت أترجم وصف الشاشة." else CAMERA_FAILED
        val text = Arabic.cleanArabic(Arabic.arabize(arabic))
        if (!Arabic.speaksArabic(text)) {
            Trace.event(context, "sight: phone answer rejected reason=" + (Arabic.rejectReason(text) ?: "unknown"))
            return if (screen) "ما قدرت أصف هذه الشاشة." else CAMERA_FAILED
        }
        // He is told which side answered, once, in the same sentence: no second utterance.
        val why = when {
            fellBack && lastCode == 429 ->
                Describe.once(context, "quota", "بوصف على الجهاز، حصة الإنترنت خلصت اليوم. ")
            fellBack && lastCode == 502 ->
                Describe.once(context, "server", "بوصف على الجهاز، الخدمة ما ردّت. ")
            fellBack -> Describe.once(context, "offline", "بوصف على الجهاز، الإنترنت مش متاح. ")
            // The cloud was never asked because its quota for today is spent.
            // Only the single shot talks about the quota: the repeat follows the switch and says
            // nothing at all when the switch put it on the phone.
            cloudFirst && side == Describe.DEVICE && Describe.quotaSpent(context) ->
                Describe.once(context, "quota", "بوصف على الجهاز، حصة الإنترنت خلصت اليوم. ")
            else -> ""
        }
        onAnswer?.invoke(text, false)
        return why + text
    }

    /** A bitmap as JPEG bytes small enough to send and sharp enough to read. */
    fun jpeg(bitmap: android.graphics.Bitmap, maxEdge: Int = 1280): ByteArray? {
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest > maxEdge) {
            val factor = maxEdge.toFloat() / longest
            android.graphics.Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * factor).toInt().coerceAtLeast(1),
                (bitmap.height * factor).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        val out = java.io.ByteArrayOutputStream()
        scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
        if (scaled !== bitmap) scaled.recycle()
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }
}
