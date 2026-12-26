package com.basira.phone

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

/**
 * The text on the glass, taken out of the description and put in his clipboard.
 *
 * He asked for it after a single screenshot: if the app can read the screen, let him paste what it
 * read into a message or a note. What he wants is the screen's own text, not the model's account of
 * where things sit, so the description is cut down to the lines that read like text: a name, a
 * date, an amount, a foreign word. When nothing can be separated and the answer still carries a
 * number or a foreign word, the whole answer is copied rather than nothing, and he is told.
 *
 * The repeat never comes here: a copy every five seconds would wipe whatever he had put there.
 */
object ScreenText {

    private const val PREFS = "nawal_screen_text"
    private const val KEY_LAST = "last"

    /** The text to copy, and whether it is the whole answer because nothing could be separated. */
    data class Copied(val text: String, val whole: Boolean)

    /** Words that place a thing or name the parts of a screen: a line carrying one is prose. */
    private val PROSE = listOf(
        "يظهر", "تظهر", "يوجد", "توجد", "يبدو", "تبدو", "تعرض", "يعرض", "مكتوب", "مكتوبة",
        "في الأعلى", "في الأسفل", "في الوسط", "على اليمين", "على اليسار", "أعلى الشاشة",
        "أسفل الشاشة", "يمين", "يسار", "فوق", "تحت", "بجانب", "خلف", "أمام", "وسط",
        "زر", "أيقونة", "شريط", "خانة", "حقل", "قائمة", "نافذة", "شاشة", "واجهة", "تطبيق", "صفحة",
    )

    private val MONEY = listOf(
        "ل.س", "ليرة", "دولار", "يورو", "ريال", "درهم", "دينار", "جنيه", "$", "%", "€", "₺",
    )

    /**
     * Lines, hard separators, sentence ends and commas. A comma only splits when a space follows
     * it, so a number like 250,000 stays one piece.
     */
    private val SPLIT = Regex("[\\n\\r]+|[|•·؛]+|(?<=[.!؟])\\s+|[,\u060C]\\s+")

    private val LATIN = Regex("[A-Za-z]{2,}")

    /** What he would copy from this answer, or null when the screen carries no text. */
    fun extract(answer: String): Copied? {
        val text = answer.trim()
        if (text.isEmpty()) return null
        val quoted = quotedSpans(text)
        if (quoted.isNotEmpty()) return Copied(quoted.joinToString("\n"), whole = false)
        val clean = ArrayList<String>()
        var mixed = false
        for (raw in text.split(SPLIT)) {
            val line = raw.trim().trim('،', ',', '.', ':', '؛', '-', '—')
            if (line.isEmpty()) continue
            val prose = PROSE.any { line.contains(it) }
            val carries = carriesText(line)
            when {
                // A line with no prose in it, and either a number, a foreign word, money, or just
                // a few words: that is a name, a date, an amount, a label.
                !prose && (carries || line.split(Regex("\\s+")).count { it.isNotBlank() } <= 6) ->
                    clean.add(line)
                // Prose carrying text is the answer where nothing could be separated.
                prose && carries -> mixed = true
            }
        }
        if (clean.isNotEmpty()) return Copied(clean.joinToString("\n"), whole = false)
        if (mixed) return Copied(text, whole = true)
        return null
    }

    /** A number, a foreign word or money: the marks of text read off a screen. */
    private fun carriesText(line: String): Boolean =
        line.any { it.isDigit() } || LATIN.containsMatchIn(line) || MONEY.any { line.contains(it) }

    /** Text the model put in quotes is the screen's text by its own account. */
    private fun quotedSpans(text: String): List<String> {
        val out = ArrayList<String>()
        for ((open, close) in listOf('«' to '»', '“' to '”', '"' to '"')) {
            var from = 0
            while (true) {
                val start = text.indexOf(open, from)
                if (start < 0) break
                val end = text.indexOf(close, start + 1)
                if (end < 0) break
                val span = text.substring(start + 1, end).trim()
                if (span.length >= 2) out.add(span)
                from = end + 1
            }
        }
        return out
    }

    /**
     * Puts the text in the clipboard and keeps it for the button that reads it again.
     *
     * The clipboard is left alone afterwards: it is his, and it survives the app closing.
     */
    fun copy(context: Context, text: String): Boolean {
        if (text.isBlank()) return false
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_LAST, text).apply()
        }
        val ok = runCatching {
            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("إبصار", text))
        }.isSuccess
        Trace.event(context, "screen: clipboard ok=" + ok + " chars=" + text.length)
        return ok
    }

    /** The last text copied, for the button that reads it again. It outlives the app. */
    fun last(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST, null)
}
