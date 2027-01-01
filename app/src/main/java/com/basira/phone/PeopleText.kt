package com.basira.phone

/**
 * What the app is allowed to say about people.
 *
 * The model names people who are not there — his words: «يقول: يوجد أشخاص، ولا يوجد أشخاص أبدا في
 * الصورة». Prompt wording failed twice, so the app decides: a detector answers whether there is a
 * person in the frame, and if there is not, every clause about a person is removed before he hears
 * it. This file is the removal, on its own, so a desktop can check it.
 */
object PeopleText {

    /**
     * Every way the model has said "a person" in our own runs, matched word by word.
     *
     * Whole words, not substrings: «أحدهما» (one of the two) contains «أحد», and matching inside
     * words stripped a true sentence about two animals in our own test.
     */
    private val EXACT = setOf(
        "أحد", "أحداً", "أحدا", "شخص", "شخصاً", "شخصا", "شخصان", "أشخاص", "أشخاصاً", "أشخاصا",
        "رجل", "رجلاً", "رجلا", "رجال", "رجالاً", "امرأة", "امرأتان", "نساء", "طفل", "طفلاً",
        "طفلة", "أطفال", "ولد", "بنت", "فتاة", "شاب", "شابة", "وجه", "وجهاً", "وجوه",
        "حشد", "ناس", "أناس", "مارة", "سيدة", "سيد", "الناس", "الأشخاص", "الشخص", "الرجل",
        "المرأة", "الطفل", "الولد", "الفتاة", "الشاب", "الوجه", "الحشد", "السيدة", "شخصين",
        "رجلين", "امرأتين", "أطفالاً", "أشخاصٌ",
    )

    /** Stems that carry the same meaning whatever the ending is. */
    private val STEMS = listOf("أشخاص", "شخص", "رجال", "امرأ", "نساء", "أطفال", "طفل", "وجوه", "وجوها")

    private fun normalize(word: String): String {
        var w = word.trim().trim('،', '.', '؟', '!', ':', '؛', '(', ')', '"', '«', '»', '-')
        w = w.replace("\u064B", "").replace("\u064C", "").replace("\u064D", "")
            .replace("\u064E", "").replace("\u064F", "").replace("\u0650", "")
            .replace("\u0651", "").replace("\u0652", "")
        if (w.length > 2 && (w[0] == 'و' || w[0] == 'ف')) w = w.substring(1)
        return w
    }

    fun mentions(text: String): Boolean = text.split(Regex("\\s+")).any { raw ->
        val w = normalize(raw)
        w.isNotEmpty() && (w in EXACT || STEMS.any { w.startsWith(it) })
    }

    /** The one sentence he hears when there is nobody in the frame. */
    const val NO_ONE = "ولا أرى أحداً في الصورة."

    data class Result(val text: String, val stripped: Int, val saidPeople: Boolean, val added: Boolean)


    /**
     * [text] with every clause about a person removed when [people] is zero, and one true sentence
     * added. When [people] is above zero the text is returned untouched.
     */
    fun strip(text: String, people: Int): Result {
        if (people > 0) return Result(text, 0, mentions(text), false)
        val saidPeople = mentions(text)
        if (!saidPeople) return Result(text, 0, false, false)
        var stripped = 0
        val kept = ArrayList<String>()
        for (sentence in text.split(Regex("(?<=[.؟!\\n])"))) {
            val trimmed = sentence.trim()
            if (trimmed.isEmpty()) continue
            if (!mentions(trimmed)) {
                kept.add(trimmed)
                continue
            }
            // Drop the clauses about people, keep the rest of the sentence when it still stands.
            val clauses = trimmed.split("،", "،", ",").map { it.trim() }.filter { it.isNotEmpty() }
            val survivors = clauses.filter { !mentions(it) }
            stripped += clauses.size - survivors.size
            val rebuilt = survivors.joinToString("، ")
                .trim()
                .trimStart('،', ' ', ',')
                .trimEnd('.', '،', ' ', ',')
            if (rebuilt.split(" ").count { it.isNotBlank() } >= 3) kept.add(rebuilt + ".")
        }
        val body = kept.joinToString(" ").trim()
        return Result(
            text = if (body.isEmpty()) NO_ONE else body + " " + NO_ONE,
            stripped = stripped,
            saidPeople = true,
            added = true,
        )
    }
}
