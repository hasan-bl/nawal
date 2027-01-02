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

    /** The two words that separate the description from the words on the glass. */
    private const val TEXT_LABEL = "النص على الشاشة: "

    /**
     * A frame that is mostly text is answered by the OCR alone.
     *
     * Ten text frames in our own evaluation: the model invented people in five of them, with every
     * wording we tried, while the OCR read the same frames correctly. So the model is never asked
     * about those frames at all. Logged on every frame, so his device shows the decision working.
     */
    suspend fun textGate(context: Context, jpeg: ByteArray, continuous: Boolean = false): String? =
        gateOf(context, readFrame(context, jpeg), continuous)

    /**
     * One reading of the frame, with no model anywhere.
     *
     * The gate and the "text in the picture" line both come from this one read now: asking the
     * engine twice on the same press cost another second and a half and read a smaller copy.
     */
    suspend fun readFrame(context: Context, jpeg: ByteArray): Ocr.Read? {
        if (Ocr.mode(context) == Ocr.MODEL) return null
        return runCatching { withContext(Dispatchers.IO) { Ocr.read(context, jpeg) } }.getOrNull()
    }

    /**
     * The gate's decision on a reading that already happened: no engine, no frame, just the rule.
     *
     * A read made of marks is not writing: it is the engine guessing at noise, and it must not
     * reach him as «نص مكتوب».
     */
    fun gateOf(context: Context, read: Ocr.Read?, continuous: Boolean = false): String? {
        if (read != null && read.junk) {
            Trace.event(
                context,
                "sight: junk read dropped chars=" + read.chars + " letters=" + read.letters +
                    " share=" + String.format(java.util.Locale.US, "%.2f", read.share),
            )
        }
        val usable = read?.takeIf { !it.junk }
        val decision = TextGate.decide(
            Ocr.mode(context),
            usable != null,
            usable?.chars ?: 0,
            usable?.coverage ?: 0.0,
        )
        Trace.event(
            context,
            TextGate.line(decision, usable?.coverage ?: 0.0, usable?.chars ?: 0, usable?.ms ?: 0, continuous),
        )
        return if (decision.isText) usable?.text else null
    }

    /** What he hears for a text frame: that it is writing, then the writing itself. */
    fun textAnswer(read: String): String = "نص مكتوب: " + Arabic.cleanArabic(read)

    /** And the same for a scene: the text is read by the OCR engine, never by the model. */
    const val CAMERA_TEXT_LABEL = "النص في الصورة: "

    /**
     * The text half of a camera answer, and the reason it has none.
     *
     * Every call logs exactly one line, including the calls that read nothing: on 2.11.58 not one
     * `sight:` line appeared in his log, so an absence that should have been a sentence was
     * invisible. `reason` is one of `read`, `no_text`, `no_text:chars=N`, `skipped:mode=model`,
     * `skipped:frame_not_steady`, `error:<class>`.
     */
    suspend fun cameraText(
        context: Context,
        jpeg: ByteArray,
        allowText: Boolean = true,
        continuous: Boolean = false,
    ): String? {
        val mode = Ocr.mode(context)
        var reason = ""
        var read: Ocr.Read? = null
        val at = System.currentTimeMillis()
        if (mode == Ocr.MODEL) {
            reason = "skipped:mode=model"
        } else if (!allowText) {
            reason = "skipped:frame_not_steady"
        } else {
            try {
                read = withContext(Dispatchers.IO) { Ocr.read(context, jpeg) }
                val got = read
                reason = when {
                    got == null -> "no_text"
                    got.chars < Ocr.MIN_CHARS -> "no_text:chars=" + got.chars
                    else -> "read"
                }
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                reason = "error:" + failure.javaClass.simpleName
            }
        }
        Trace.event(
            context,
            "sight: camera text reason=" + reason +
                " chars=" + (read?.chars ?: 0) +
                " ms=" + (read?.ms ?: (System.currentTimeMillis() - at)) +
                " coverage=" + String.format(java.util.Locale.US, "%.2f", read?.coverage ?: 0.0) +
                " confidence=" + (read?.confidence ?: 0) +
                " mode=" + mode + " continuous=" + continuous + " allowText=" + allowText,
        )
        return if (reason == "read") read?.text else null
    }

    /** What he hears when a camera frame cannot be described: never a sentence about a screen. */
    private const val CAMERA_FAILED = "ما قدرت أصف المشهد. ثبّت الهاتف أو أضف ضوءاً ثم أعد المحاولة."

    /**
     * Said once, when a description is asked for before the model has finished getting ready: the
     * wait should be explained rather than silent, and it must never be repeated on every frame.
     */
    private val waitSaid = java.util.concurrent.atomic.AtomicBoolean(false)

    suspend fun describe(
        context: Context,
        jpeg: ByteArray,
        cloudFirst: Boolean = false,
        detailed: Boolean = false,
        screen: Boolean = false,
        retry: Boolean = false,
        onAnswer: ((String, Boolean) -> Unit)? = null,
        // The continuous loop says so, and decides whether this frame is steady enough to read:
        // reading every frame would multiply the cycle and a moving frame gives blurred text.
        continuous: Boolean = false,
        allowText: Boolean = true,
    ): String {
        // Getting ready is not a failure, and it is not silence either: one short line, once, when
        // the model file is on the phone but the engine has not finished loading and warming.
        if (Local.enabled(context) && Local.ready(context) && !Local.readyNow(context) &&
            waitSaid.compareAndSet(false, true)
        ) {
            runCatching { Speak.sayTimed(context, "لحظة واحدة، أُجهّز النموذج.") { } }
        }
        // A text frame never reaches the model. Continuous mode asks the gate only when the loop
        // says the frame is steady, so the cost stays where it was.
        if (!screen && (!continuous || allowText)) {
            val gated = textGate(context, jpeg, continuous = continuous)
            if (gated != null) {
                val line = textAnswer(gated)
                Trace.event(context, "sight: gated text answer chars=" + line.length + " continuous=" + continuous)
                return line
            }
        }
        // A screen gets two answers in one utterance: what is on it, then its text.
        //
        // Text on glass is text, and it is read first because the read needs no network at all.
        // Then the same frame goes to the model, which says what the screen shows and where things
        // sit. Reading the text and stopping there was the fault he found: the shortcut answered
        // with the words and never described the picture. The read is now kept, not returned, and
        // the two are joined at the end - description first, text after it.
        var readText: String? = null
        var sparse = false
        var readMode = Ocr.AUTO
        if (screen) {
            readMode = Ocr.mode(context)
            if (readMode != Ocr.MODEL) {
                val readStartedAt = System.currentTimeMillis()
                val read = withContext(Dispatchers.IO) { Ocr.read(context, jpeg) }
                val readMs = read?.ms ?: (System.currentTimeMillis() - readStartedAt)
                Trace.event(
                    context,
                    "sight: ocr used=" + (read != null) + " chars=" + (read?.chars ?: 0) + " ms=" + readMs +
                        " coverage=" + String.format(java.util.Locale.US, "%.2f", read?.coverage ?: 0.0) +
                        " confidence=" + (read?.confidence ?: 0) + " mode=" + readMode,
                )
                if (read != null && read.chars >= Ocr.MIN_CHARS) {
                    readText = read.text
                    sparse = read.coverage < Ocr.SPARSE
                }
            }
            // "Read the text" is his own setting: then the text is the whole answer, as before.
            if (readMode == Ocr.OCR) {
                val only = readText
                if (only == null) {
                    Trace.event(context, "sight: ocr found no text and the mode is OCR")
                    return "ما في نص بالشاشة."
                }
                Trace.event(context, "sight: ocr only mode, chars=" + only.length)
                onAnswer?.invoke(only, true)
                return both(null, only, sparse)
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
            "sight: mode=" + mode + " side=" + side + " sent=" + (if (screen) "screen" else "camera") + " prompt=describe" +
                " online=" + online + " model=" + modelReady +
                " cloudFirst=" + cloudFirst + " detailed=" + detailed,
        )
        var fellBack = false
        var lastCode = 0
        if (side == Describe.CLOUD) {
            val startedAt = System.currentTimeMillis()
            // Always the describe prompt: the worker knows "describe" and "find", and anything
            // else it does not recognise falls back to "read all the printed text" - which is
            // exactly how a screen came back as text with no description at all.
            val cloud = withContext(Dispatchers.IO) { Net.describe(context, jpeg) }
            Trace.event(
                context,
                "sight: cloud ms=" + (System.currentTimeMillis() - startedAt) +
                    " chars=" + cloud.length + " code=" + Net.lastCode,
            )
            if (cloud.isNotBlank()) {
                Describe.cloudAnswered()
                Trace.event(
                    context,
                    "sight: cloud code=" + Net.lastCode + " len=" + cloud.length + " head=" + cloud.take(160),
                )
                val clean = Arabic.cleanArabic(Arabic.arabize(cloud.trim()))
                val reason = if (screen) Arabic.screenRejectReason(clean) else Arabic.cameraRejectReason(clean)
                if (reason == null) {
                    Trace.event(
                        context,
                        "sight: cloud answer accepted lang=" +
                            (if (Arabic.hasArabic(clean)) "ar" else "other") + " chars=" + clean.length,
                    )
                    onAnswer?.invoke(readText ?: clean, readText != null)
                    return both(clean, readText, sparse)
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
            if (readText != null) return both(null, readText, sparse)
            return if (screen) "ما في نموذج وصف على الجهاز، وما وصل وصف من الإنترنت." else CAMERA_FAILED
        }
        if (!Translation.isReady(context)) {
            val prepared = withContext(Dispatchers.IO) { Translation.prepare(context) }
            Trace.event(context, "sight: translator prepare ok=" + prepared)
            if (!prepared) {
                if (readText != null) return both(null, readText, sparse)
                return if (screen) "المترجم غير جاهز، فما قدرت أصف الشاشة." else CAMERA_FAILED
            }
        }
        val startedAt = System.currentTimeMillis()
        var english = withContext(Dispatchers.IO) { Local.describe(context, jpeg, retry = retry, screen = detailed) }
        Trace.event(
            context,
            "sight: model ms=" + (System.currentTimeMillis() - startedAt) + " chars=" + english.length +
                " head=" + english.take(160),
        )
        if (detailed && Arabic.refusal(Arabic.cleanEnglish(Arabic.stripNoise(english)))) {
            // The model refused: ask the plainest question once before giving up on it.
            Trace.event(context, "sight: model refused, asking again plainly")
            english = withContext(Dispatchers.IO) {
                Local.describe(context, jpeg, retry = true, screen = true)
            }
            Trace.event(context, "sight: model retry chars=" + english.length + " head=" + english.take(160))
        }
        // A screen is described in full: every element, every number, in order. Only a camera
        // frame is cut to one sentence.
        val cleaned = Arabic.trimIncomplete(
            Arabic.cleanEnglish(Arabic.stripNoise(english)).let { if (detailed) it else Arabic.firstSentence(it) },
        )
        if (!Arabic.usable(cleaned)) {
            if (readText != null) return both(null, readText, sparse)
            return if (screen) "ما قدرت أصف هذه الشاشة." else CAMERA_FAILED
        }
        val arabic = withContext(Dispatchers.IO) { Translation.translate(context, cleaned) }
        if (arabic.isNullOrBlank()) {
            if (readText != null) return both(null, readText, sparse)
            return if (screen) "ما قدرت أترجم وصف الشاشة." else CAMERA_FAILED
        }
        val text = Arabic.cutTail(Arabic.cleanArabic(Arabic.arabize(arabic)))
        if (!Arabic.speaksArabic(text)) {
            Trace.event(context, "sight: phone answer rejected reason=" + (Arabic.rejectReason(text) ?: "unknown"))
            if (readText != null) return both(null, readText, sparse)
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
        // Text in the scene is read by the OCR engine, not by the model: the model called a
        // legible shop sign "a sign in Arabic". The call logs a reason whether or not it reads.
        // His instruction, 05:31: text is read when he presses «صف ما أمامي», never inside the
        // continuous loop. The read-screen path is untouched — it is the one that exists for text.
        if (!screen && allowText) {
            readText = cameraText(context, jpeg, allowText = true, continuous = continuous)
            sparse = false
        }
        // The caller that speaks as it goes gets the description, not the text: the text is read
        // after it, and a streamed sentence cannot be followed by a rewrite.
        onAnswer?.invoke(if (screen) (readText ?: text) else text, screen && readText != null)
        // Which half came from which engine, in numbers: the sentence from the model, the words
        // from the OCR. A line that merges them cannot answer "who said this" later.
        Trace.event(
            context,
            "sight: parts model_chars=" + text.length + " ocr_chars=" + (readText?.length ?: 0) +
                " text_source=" + (if (readText != null) "ocr" else "none") +
                " sent=" + (if (screen) "screen" else "camera") + " continuous=" + continuous,
        )
        return why + both(text, readText, sparse, if (screen) TEXT_LABEL else CAMERA_TEXT_LABEL)
    }

    /**
     * The one sentence he hears: the description, then the screen's own text under a short label.
     *
     * Either half alone is still a whole answer - a screen with no readable text is described, and
     * a screen whose description failed still has its text spoken - but when both exist he gets
     * both, which is what he asked for: what is on the screen, and the words on it.
     */
    internal fun both(description: String?, read: String?, sparse: Boolean, label: String = TEXT_LABEL): String {
        val text = read?.trim().orEmpty()
        val note = if (sparse) " وفي الشاشة عناصر بلا نص." else ""
        val said = description?.trim().orEmpty()
        return when {
            said.isEmpty() -> text + note
            text.isEmpty() -> said
            else -> said + "\n" + label + text + note
        }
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
