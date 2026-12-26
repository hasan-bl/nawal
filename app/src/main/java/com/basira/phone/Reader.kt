package com.basira.phone

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

/**
 * A document he photographed or picked from the gallery, read back to him in the pieces he chooses.
 *
 * Reading a page is not describing a scene: he wants to hear it, stop, go back a sentence, jump to
 * the next paragraph, and come back to it tomorrow. So the text is kept, cut into sentences and
 * paragraphs, and moved through by position rather than by asking the model again.
 *
 * Everything here is local. There is no network on this path and no sentence about one.
 */
object Reader {

    const val SENTENCE = "sentence"
    const val PARAGRAPH = "paragraph"
    const val ALL = "all"

    /** Above this many sentences a document opens with its first paragraph, not the whole text. */
    const val LONG_SENTENCES = 8

    /** Sentences in one paragraph when the engine gave us no paragraph breaks of its own. */
    const val PER_PARAGRAPH = 4

    private const val PREFS = "nawal_reader"

    data class Doc(
        val text: String,
        val sentences: List<String>,
        val paragraphs: List<String>,
        val source: String,
        val chars: Int,
        val ms: Long,
        val at: Long,
    )

    @Volatile private var doc: Doc? = null
    @Volatile private var mode: String = SENTENCE
    @Volatile private var index: Int = 0

    /** Sentences, cut where the writing says a sentence ended. Pure, so it can be tested. */
    fun split(text: String): List<String> {
        val out = ArrayList<String>()
        for (piece in text.split(Regex("(?<=[.!؟؟…])\\s+|\\n+"))) {
            val clean = piece.replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty()) continue
            // One runaway sentence is read in pieces rather than as a wall of words.
            if (clean.length <= 320) {
                out.add(clean)
            } else {
                var rest = clean
                while (rest.length > 320) {
                    val cut = rest.lastIndexOf('،', 300).takeIf { it > 80 } ?: 300
                    out.add(rest.substring(0, cut).trim())
                    rest = rest.substring(cut).trim().trimStart('،').trim()
                }
                if (rest.isNotEmpty()) out.add(rest)
            }
        }
        return out
    }

    /** Paragraphs: the writing's own breaks when it has them, otherwise a few sentences each. */
    fun paragraphs(text: String, sentences: List<String>): List<String> {
        val blocks = text.split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotEmpty() }
        if (blocks.size > 1) return blocks
        if (sentences.isEmpty()) return emptyList()
        return sentences.chunked(PER_PARAGRAPH).map { it.joinToString(" ") }
    }

    fun build(text: String, source: String, ms: Long): Doc {
        val clean = text.trim()
        val sentences = split(clean)
        return Doc(
            text = clean,
            sentences = sentences,
            paragraphs = paragraphs(clean, sentences),
            source = source,
            chars = clean.length,
            ms = ms,
            at = System.currentTimeMillis(),
        )
    }

    /** Kept on the phone, so the document he read yesterday is still there today. */
    fun save(context: Context, value: Doc) {
        doc = value
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("text", value.text)
                .putString("source", value.source)
                .putLong("ms", value.ms)
                .putLong("at", value.at)
                .apply()
        }
        Trace.event(
            context,
            "reader: doc saved source=" + value.source + " chars=" + value.chars +
                " sentences=" + value.sentences.size + " paragraphs=" + value.paragraphs.size +
                " ocrMs=" + value.ms,
        )
    }

    /** The last document, from memory or from the phone. */
    fun last(context: Context): Doc? {
        doc?.let { return it }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val text = prefs.getString("text", null) ?: return null
        if (text.isBlank()) return null
        val value = build(text, prefs.getString("source", "saved") ?: "saved", prefs.getLong("ms", 0L))
            .copy(at = prefs.getLong("at", 0L))
        doc = value
        return value
    }

    fun modeNow(): String = mode

    fun indexNow(): Int = index

    /** Starts at the beginning, and says how to go on when the document is long. */
    fun start(context: Context, value: Doc, at: String = SENTENCE, prefix: String = "") {
        doc = value
        mode = at
        index = 0
        if (value.sentences.isEmpty()) {
            Speak.sayTimed(context, prefix + "ما لقيت نصاً أقرأه.") { }
            return
        }
        if (value.sentences.size > LONG_SENTENCES && at == SENTENCE) {
            val first = value.paragraphs.firstOrNull() ?: value.sentences.first()
            index = split(first).size.coerceAtMost(value.sentences.size)
            Trace.event(
                context,
                "reader: start long sentences=" + value.sentences.size + " index=" + index +
                    " said=first-paragraph",
            )
            Speak.sayTimed(context, prefix + first + ". قل التالي لما تريد تكملة.") { }
            return
        }
        speak(context, "start", prefix)
    }

    fun setMode(context: Context, value: String) {
        mode = value
        index = 0
        Trace.event(context, "reader: mode=" + value + " sentences=" + (doc?.sentences?.size ?: 0))
        when (value) {
            ALL -> speakAll(context)
            else -> speak(context, "mode")
        }
    }

    fun next(context: Context) {
        val value = doc ?: return nothing(context)
        val units = units(value)
        if (units.isEmpty()) return nothing(context)
        if (mode == ALL) {
            Speak.sayTimed(context, "في وضع النص الكامل استخدم أعد من الأول.") { }
            return
        }
        if (index >= units.size - 1) {
            Speak.sayTimed(context, "وصلنا لآخر النص.") { }
            Trace.event(context, "reader: next at end index=" + index + " mode=" + mode)
            return
        }
        index++
        speak(context, "next")
    }

    fun previous(context: Context) {
        val value = doc ?: return nothing(context)
        val units = units(value)
        if (units.isEmpty()) return nothing(context)
        if (mode == ALL) {
            Speak.sayTimed(context, "في وضع النص الكامل استخدم أعد من الأول.") { }
            return
        }
        if (index <= 0) {
            Speak.sayTimed(context, "هذا أول النص.") { }
            Trace.event(context, "reader: previous at start")
            return
        }
        index--
        speak(context, "previous")
    }

    fun restart(context: Context) {
        index = 0
        Trace.event(context, "reader: restart mode=" + mode)
        if (mode == ALL) speakAll(context) else speak(context, "restart")
    }

    fun stop(context: Context) {
        Speak.stopSpeaking(context)
        Trace.event(context, "reader: stop index=" + index + " mode=" + mode)
    }

    fun speakAll(context: Context) {
        val value = doc ?: return nothing(context)
        if (value.text.isBlank()) return nothing(context)
        Trace.event(context, "reader: read mode=all chars=" + value.chars)
        Speak.sayTimed(context, value.text) { }
    }

    /** Says the piece at the current position and says where he is in the document. */
    private fun speak(context: Context, why: String, prefix: String = "") {
        val value = doc ?: return nothing(context)
        val units = units(value)
        if (units.isEmpty()) return nothing(context)
        val at = index.coerceIn(0, units.size - 1)
        index = at
        val piece = units[at]
        val where = when (mode) {
            PARAGRAPH -> "الفقرة " + (at + 1) + " من " + units.size + ". "
            else -> "الجملة " + (at + 1) + " من " + units.size + ". "
        }
        Trace.event(
            context,
            "reader: read why=" + why + " mode=" + mode + " index=" + at +
                " chars=" + piece.length + " units=" + units.size,
        )
        Speak.sayTimed(context, prefix + where + piece) { }
    }

    private fun units(value: Doc): List<String> = when (mode) {
        PARAGRAPH -> value.paragraphs
        ALL -> value.paragraphs
        else -> value.sentences
    }

    private fun nothing(context: Context) {
        Speak.sayTimed(context, "ما في نص محفوظ. صوّر ورقة أو اختر صورة من المعرض.") { }
    }

    fun copy(context: Context, text: String): Boolean {
        if (text.isBlank()) return false
        val ok = runCatching {
            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("إبصار", text))
        }.isSuccess
        Trace.event(context, "reader: clipboard ok=" + ok + " chars=" + text.length)
        return ok
    }
}
