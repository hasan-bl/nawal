package com.basira.phone

/**
 * Guards between a model and his ear.
 *
 * The small model sometimes opens with filler or talks about taking a photo instead of describing
 * the scene, and the translator sometimes leaves English words inside the Arabic. Neither may reach
 * him: [cleanEnglish] strips the boilerplate before translation, and [arabize] makes sure the final
 * string is Arabic letters all the way through, or the sentence is dropped.
 */
object Arabic {

    /** Openers that add nothing: they are cut before the sentence is translated. */
    private val PREAMBLE = listOf(
        "here is a screen capture of",
        "here is a screenshot of",
        "here is a description of",
        "here is what i see",
        "screen capture of",
        "screenshot of",
        "the scene shows",
        "the scene contains",
        "the scene depicts",
        "in the image, there is",
        "in the image there is",
        "in this image, there is",
        "in the picture, there is",
        "in front of you there is",
        "in front of you, there is",
        "in front of you",
        "here is",
        "here's",
        "there is",
        "there are",
        "i see",
        "i can see",
        "you can see",
        "the image shows",
        "the picture shows",
        "the photo shows",
        "this image shows",
        "this is an image of",
        "this is a photo of",
        "this is a picture of",
        "it looks like",
        "main description of the image",
        "main description of the scene",
        "main description of",
        "description of the image",
        "description of the scene",
        "description of this image",
        "image description",
        "scene description",
        "photo description",
        "the main subject is",
        "the main subject of the image is",
        "the main object is",
        "the main focus is",
        "overall,",
        "overall",
        "this is a photo of",
        "this is a picture of",
        "this is an image of",
        "here you can see",
        "what you see is",
        "the following is a description of the image",
        "here is a text model response to the image description",
        "here is a text model response to the image question",
        "here is a text model response to the image",
        "here is a text model response",
        "here is a full sentence describing a scene",
        "here is a full sentence describing the scene",
        "here are the words of the image",
        "here are the words of the scene",
        "here is the description of the image",
        "here is the description",
        "the image description is",
        "a text model response to the image",
    )

    /**
     * The Arabic openers, in the order they are tried: the longest first, so «تُظهر الصورة» goes
     * before «تُظهر». A plain ordered list, not a pattern, so it is readable and can never eat a
     * real sentence: the opener is only cut when what is left is still a sentence of its own.
     */
    private val ARABIC_OPENERS = listOf(
        "تُظهر هذه الصورة",
        "تُظهر الصورة",
        "الصورة تُظهر",
        "هذه الصورة تُظهر",
        "يُظهر هذه الصورة",
        "في هذه الصورة نرى",
        "في الصورة نرى",
        "في هذه الصورة",
        "في الصورة",
        "نرى في هذه الصورة",
        "نرى في الصورة",
        "هذه الصورة",
        "تُظهر",
        "الصورة",
    )

    /** The shortest leftover that is still worth saying: below it the opener took the sentence. */
    private const val SHORTEST_KEPT = 8

    /**
     * The sentence without the opener it began with.
     *
     * He hears one description after another, and eight of nine began «تُظهر الصورة»: words that
     * describe the photograph instead of telling him what is in front of him. The prompt asks the
     * model not to, and this is the net under the prompt.
     */
    fun stripOpener(text: String): String {
        var working = text.trim()
        for (opener in ARABIC_OPENERS) {
            if (!working.startsWith(opener)) continue
            val rest = working.substring(opener.length)
                .trimStart(' ', '\u00a0', '\u060c', '\u061b', '\u061f', '\u002e', '\u003a', '\u2014', '-')
                .trim()
            if (rest.length < SHORTEST_KEPT) return working
            working = rest
            // One opener is enough: a second one would be a different sentence.
            break
        }
        return working
    }

    /** Words that mean the model is talking about the photograph instead of the scene. */
    private val PHOTO_WORDS = listOf(
        "photo", "photograph", "image", "picture", "camera", "resolution", "pixel", "megapixel",
        "snapshot", "capture", "captured", "quality", "high definition", "hd", "lens",
    )

    /** The everyday English words that do survive translation, mapped instead of spelled out. */
    private val GLOSSARY = mapOf(
        "photo" to "صورة", "photograph" to "صورة", "image" to "صورة", "picture" to "صورة",
        "camera" to "كاميرا", "resolution" to "دقة", "screen" to "شاشة", "video" to "فيديو",
        "ok" to "حسناً", "okay" to "حسناً", "wi-fi" to "واي فاي", "wifi" to "واي فاي",
    )

    private val LETTERS = mapOf(
        'a' to "ا", 'b' to "ب", 'c' to "ك", 'd' to "د", 'e' to "ي", 'f' to "ف", 'g' to "غ",
        'h' to "ه", 'i' to "ي", 'j' to "ج", 'k' to "ك", 'l' to "ل", 'm' to "م", 'n' to "ن",
        'o' to "و", 'p' to "ب", 'q' to "ق", 'r' to "ر", 's' to "س", 't' to "ت", 'u' to "و",
        'v' to "ف", 'w' to "و", 'x' to "كس", 'y' to "ي", 'z' to "ز",
    )

    /** Phrases that talk about the picture rather than the scene, cut out of the sentence. */
    private val PHOTO_PHRASES = listOf(
        "the image shows", "this image shows", "the photo shows", "this photo shows",
        "the picture shows", "this picture shows", "in this image", "in the image", "in the photo",
        "in this photo", "in the picture", "this is an image of", "this is a photo of",
        "this is a picture of", "a high resolution photo is being captured",
        "a photo is being taken", "a picture is being taken", "the camera is capturing",
        "captured at high resolution", "high resolution", "low resolution",
    )

    /**
     * One English sentence about the scene, or "" when nothing usable is left.
     *
     * A mention of the photograph is cut out of the sentence, not the whole sentence with it: the
     * small model almost always opens with "The image shows …" and the description that follows is
     * exactly what he needs to hear.
     */
    fun cleanEnglish(text: String): String {
        var working = text.trim()
        if (working.isEmpty()) return ""
        var lower = working.lowercase()
        for (phrase in PHOTO_PHRASES.sortedByDescending { it.length }) {
            if (lower.contains(phrase)) {
                working = working.replace(Regex(Regex.escape(phrase), RegexOption.IGNORE_CASE), " ")
                lower = working.lowercase()
            }
        }
        // A sentence that is only about the photograph, with nothing about the scene, is dropped.
        val sentences = working.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
        val kept = sentences.filter { sentence ->
            val words = sentence.split(Regex("\\s+")).filter { it.any(Char::isLetter) }
            val photographyOnly = words.isNotEmpty() && words.all { word ->
                PHOTO_WORDS.any { word.lowercase().trim('.', ',', ';', ':').startsWith(it) }
            }
            !photographyOnly && words.size >= 2
        }
        working = kept.joinToString(" ").trim()
        if (working.isEmpty()) return ""
        // Strip openers until none matches: the model stacks two or three of them, and the
        // description it is hiding sits behind all of them.
        var openerGuard = 0
        while (openerGuard++ < 8) {
            lower = working.lowercase()
            val cut = openerCut(lower)
            if (cut == 0) break
            // A cut that lands inside a word leaves a fragment ("descrip"); take the whole word.
            var end = cut
            while (end < working.length && working[end].isLetterOrDigit()) end++
            working = working.substring(end).trimStart(' ', ',', ':', '-', '\'', '"', '`', '\u2019', '\u2018')
        }
        working = working.replace(Regex("\\s+"), " ")
        working = working.replace(Regex("\\s+([,.;:!?])"), "$1")
        working = working.replace(Regex("([,.;:!?])\\1+"), "$1")
        working = working.trim().trimStart(',', ':', ';', '-', ' ')
        // "A a scene" from stripping an opener inside another opener.
        working = working.replace(Regex("^(A|An|The)\\s+(a|an|the)\\s+", RegexOption.IGNORE_CASE), "$1 ")
        working = working.replace(Regex("^[,;:\\-\\s]+"), "")
        // Leftovers that survive a stripped opener.
        working = working.replace(Regex("^(a |the )?(scene|image|picture|photo)[:]\\s*", RegexOption.IGNORE_CASE), "")
        working = working.replace(Regex("^(there is|there are)\\s+", RegexOption.IGNORE_CASE), "")
        // Any short label followed by a colon: "Main description of the image: …".
        working = stripColonLabel(working)
        working = working.trim(' ', ',', ';', ':', '-', '\'', '"', '`', '\u2019', '\u2018')
        // A tail of an opener left behind by a cut is not a description.
        val residue = working.lowercase()
        if (RESIDUE.any { residue.contains(it) }) return ""
        working = working.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        return working.trim()
    }


    /**
     * How much of the sentence is an opener, or 0. Matches a whole opener, and also a truncated one:
     * when the token cap cuts the model off mid-opener ("…to the image descript") the fragment is
     * still an opener and must go, or the strip fails and a good frame is lost.
     */
    private fun openerCut(lower: String): Int {
        // The whole sentence is a truncated opener: the cap cut the model off mid-opener
        // ("…to the image descript"). Nothing else can be salvaged, so the sentence goes.
        for (opener in PREAMBLE.sortedByDescending { it.length }) {
            if (opener.length >= 14 && opener.startsWith(lower) && lower.length >= 14) return lower.length
        }
        for (opener in PREAMBLE.sortedByDescending { it.length }) {
            if (lower.startsWith(opener)) return opener.length
        }
        return 0
    }

    /** Fragments that only appear when an opener was cut and something of it survived. */
    private val RESIDUE = listOf(
        "here is", "here are the words", "response to the image", "text model response",
        "full sentence describing", "words of the image", "screen capture of",
    )

    private val TRAILING_STUBS = listOf(
        "and", "with", "of", "in", "on", "at", "to", "the", "a", "an", "that", "which", "near",
        "beside", "next", "is", "are", "was", "were", "its", "his", "her", "their",
    )

    /**
     * Trims an English sentence that was cut off mid-thought by the token cap. A truncated
     * sentence translates into nonsense, which is what he heard as gibberish.
     */
    fun trimIncomplete(english: String): String {
        var working = english.trim()
        if (working.isEmpty()) return ""
        // Drop a dangling conjunction or article at the end: "… in front of you, with a"
        while (true) {
            val lastWord = working.trimEnd('.', ',', ';', ':', '!', '?', ' ').substringAfterLast(' ')
            if (lastWord.lowercase() in TRAILING_STUBS) {
                working = working.trimEnd('.', ',', ';', ':', '!', '?', ' ').substringBeforeLast(' ', "")
            } else break
        }
        working = working.trimEnd(',', ';', ':', ' ', '-')
        if (working.isEmpty()) return ""
        if (working.last() !in ".!?") working += "."
        return working
    }

    private val ARABIC_LETTERS = '\u0600'..'\u06FF'

    /**
     * Whether an Arabic sentence is fit to be spoken: real Arabic letters, long enough to be a
     * description, and not a stutter of the same word (which is what a bad decode looks like).
     */
    fun sane(arabic: String): Boolean {
        val text = arabic.trim()
        if (text.length < 8) return false
        val letters = text.count { it in ARABIC_LETTERS }
        if (letters < 6) return false
        if (latinShare(text) > 0.5) return false
        val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size < 2) return false
        var run = 1
        for (index in 1 until words.size) {
            if (words[index] == words[index - 1]) {
                run++
                if (run >= 3) return false
            } else run = 1
        }
        return true
    }

    /**
     * The model's own output, before translation: is it a description at all, or the kind of
     * invention we must never speak (a web page, a url, a stutter, a note about the camera)?
     */
    /** Markdown, code fences, html and urls, cut out before anything else is judged. */
    fun stripNoise(text: String): String {
        var working = text
        working = working.replace(Regex("!\\[[^\\]]*\\]\\([^)]*\\)"), " ")   // ![alt](url)
        working = working.replace(Regex("```[\\s\\S]*?```"), " ")                     // code fences
        working = working.replace(Regex("<[^>]{1,200}>"), " ")                          // html tags
        working = working.replace(Regex("(?i)<!doctype[^>]*>"), " ")
        working = working.replace(Regex("(?i)\\bhttps?://\\S+"), " ")                  // urls
        working = working.replace(Regex("(?i)\\bwww\\.\\S+"), " ")
        working = working.replace(Regex("(?i)\\bscreen capture of\\b"), " ")
        working = working.replace(Regex("\\s+"), " ")
        return working.trim()
    }

    /**
     * True when the answer is the model saying it cannot do the job.
     *
     * A description that begins with "I can't read the image" is not a description, and speaking it
     * tells him nothing about what he is pointing at. It gets one plainer retry instead.
     */
    fun refusal(text: String): Boolean {
        val t = text.trim().lowercase()
        if (t.isEmpty()) return true
        val english = listOf(
            "i cannot", "i can't", "i can not", "unable to", "not able to", "can not read",
            "cannot read", "no text", "there is no text", "sorry,", "i'm sorry",
        )
        if (english.any { t.startsWith(it) || t.contains(it) }) return true
        val arabic = listOf("لا أستطيع", "لا استطيع", "لا يمكنني", "لم أستطع", "لم استطع", "عذراً", "عذرا")
        return arabic.any { t.contains(it) }
    }

    /** True when what is left is a description worth translating. */
    /**
     * Why a sentence cannot be spoken, or null when it can.
     *
     * The name of the rule is what the log needs: "unusable" alone said nothing about which of
     * five checks refused a description he then never heard.
     */
    fun unusableReason(english: String): String? {
        val text = english.trim()
        if (text.isEmpty()) return "empty"
        if (text.none { it.isLetter() }) return "no-letters"
        if (isAppEcho(text)) return "app-echo"
        if (echoesInstruction(text)) return "instruction-echo"
        if (Regex("(.)\\1{3,}").containsMatchIn(text)) return "repeated-char"
        val lower = text.split(Regex("[^\\p{L}]+")).filter { it.isNotBlank() }.map { it.lowercase() }
        var run = 1
        for (index in 1 until lower.size) {
            if (lower[index] == lower[index - 1]) {
                run++
                if (run >= 3) return "repeated-word"
            } else run = 1
        }
        return null
    }

    fun usable(english: String): Boolean = unusableReason(english) == null

    /**
     * The sentence made speakable: repeats collapsed, stray scripts removed.
     *
     * A model that slips into Chinese inside an Arabic sentence is not a reason to lose the
     * sentence, and a word said three times is not a reason either. Clean first, judge after.
     */
    fun sanitize(text: String): String {
        var working = text
        // Chinese, Japanese, Korean, Cyrillic, Hebrew, Devanagari: nothing he can hear.
        working = working.filter { ch ->
            val block = Character.UnicodeBlock.of(ch)
            block != Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS &&
                block != Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A &&
                block != Character.UnicodeBlock.HIRAGANA &&
                block != Character.UnicodeBlock.KATAKANA &&
                block != Character.UnicodeBlock.HANGUL_SYLLABLES &&
                block != Character.UnicodeBlock.CYRILLIC &&
                block != Character.UnicodeBlock.HEBREW &&
                block != Character.UnicodeBlock.DEVANAGARI
        }
        // "...." and "!!!!" are punctuation, not speech.
        working = working.replace(Regex("([\\p{P}])\\1{2,}"), "$1")
        working = collapseRepeats(working)
        return working.replace(Regex("\\s+"), " ").trim()
    }


    /** The app's own buttons and labels, in the words the model might hand back. */
    private val UI_WORDS = setOf(
        "التقط", "الصورة", "اصف", "أصف", "صف", "ما", "أمامي", "باستمرار", "أوقف", "الوصف",
        "المستمر", "السجل", "التنزيلات", "الصوت", "الحصة", "التحديث", "رجوع", "الكاميرا", "جاهزة",
        "نزل", "النموذج", "المترجم", "دقة", "قياس", "سرعة", "مفصل", "قصير", "فلاش", "الكاميرا",
        "take", "photo", "describe", "stop", "log", "downloads", "voice", "quota", "update",
        "back", "camera", "ready", "settings", "model", "translator", "edge", "measure", "speed",
        "detailed", "short", "flash",
    )

    /**
     * True when the answer is the app's own interface read back: a button, a label, a status line.
     * That is the one thing the gate still rejects, because it describes the app and not the scene.
     */
    fun isAppEcho(text: String): Boolean {
        val norm = normalizeArabic(text)
        if (norm.isBlank()) return false
        val uiPhrases = listOf(
            "التقط الصورة", "اصف الصورة", "صف ما امامي", "صف باستمرار", "اوقف الوصف المستمر",
            "السجل", "التنزيلات", "الصوت", "الحصة", "التحديث", "رجوع", "الكاميرا جاهزة",
            "دقة الصورة", "قياس سرعة النموذج", "الوصف قصير", "الوصف مفصل",
        ).map { normalizeArabic(it) }
        if (uiPhrases.any { norm == it || (it.length >= 6 && norm.startsWith(it)) }) return true
        val words = norm.split(" ").filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 8) return false
        val ui = words.count { it in UI_WORDS }
        return ui == words.size
    }

    fun garbage(english: String): String {
        val text = english.trim()
        if (text.isEmpty()) return "empty"
        val lower = text.lowercase()
        if (latinShare(text) < 0.5) return "" // not the usual case; let the Arabic side decide
        if (lower.contains("http") || lower.contains("www.") || lower.contains("html") ||
            lower.contains("<") || lower.contains("&lt;") || lower.contains("الانغ") ||
            lower.contains("javascript") || lower.contains("screen capture")
        ) return "web fragment"
        if (Regex("(.)\\1{3,}").containsMatchIn(text)) return "punctuation run"
        val words = lower.split(Regex("[^\\p{L}]+")).filter { it.isNotBlank() }
        var run = 1
        for (index in 1 until words.size) {
            if (words[index] == words[index - 1]) {
                run++
                if (run >= 3) return "repeated word"
            } else run = 1
        }
        if (words.size < 3) return "too short"
        if (PHOTO_WORDS.any { lower.contains(it) }) return "photography talk"
        return ""
    }

    /**
     * Where the last finished sentence ends in [text], counting from [from], or [from] when none
     * has finished yet. A full stop only counts once the next word has started, so a number or an
     * abbreviation in the middle of a word never cuts the sentence in two.
     */
    fun sentenceEnd(text: String, from: Int): Int {
        if (from >= text.length) return from
        var end = from
        for (index in from until text.length) {
            val c = text[index]
            if (c != '.' && c != '!' && c != '?' && c != '\u061F') continue
            val next = text.getOrNull(index + 1) ?: continue
            if (next == ' ' || next == '\n' || next == '\u00A0') end = index + 1
        }
        return end
    }

    /** The first complete sentence, for short descriptions of a multi-sentence answer. */
    /**
     * The last guard before a description is spoken: never end on a fragment of a word.
     *
     * His log: «… وخلفه، يوجد باب خ» — the generation stopped on the token budget inside a word,
     * and every cleaner we had trusted a list of connectors instead of looking at the text. This
     * cuts back to the last sentence end when one is close enough, otherwise drops the trailing
     * fragment, and always ends with a full stop.
     */
    fun cutTail(text: String): String {
        var working = text.trim()
        if (working.isEmpty()) return ""
        val enders = charArrayOf('.', '؟', '!', '۔')
        // The last word is checked even when a full stop is already there: his log had
        // «… وخلفهم، يوجد م.» — the model stopped inside a word and something after it added the
        // stop, so an "ends with a full stop, leave it" rule let the fragment through.
        var guard = 0
        while (guard++ < 4) {
            val bare = working.trimEnd(*enders, '،', ',', ' ')
            val cut = bare.lastIndexOf(' ')
            if (cut <= 0) break
            val last = bare.substring(cut + 1).trim('،', '.', ' ', '؟', '!', '؛', ':')
            if (last.length >= 3) break
            working = bare.substring(0, cut).trimEnd('،', ',', ' ')
        }
        working = working.trimEnd('،', ',', ' ', '-', ':', '؛', '.')
        if (working.isEmpty()) return ""
        // A sentence end near the end of the text is a better cut than the word boundary.
        val lastEnd = working.indexOfLast { it in enders }
        if (lastEnd >= 0 && lastEnd >= (working.length * 6) / 10) {
            return working.substring(0, lastEnd + 1).trim()
        }
        return working + "."
    }

    fun firstSentence(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val end = trimmed.indexOfFirst { it == '.' || it == '!' || it == '?' }
        return if (end > 0) trimmed.substring(0, end + 1).trim() else trimmed
    }

    fun hasLatin(text: String): Boolean = text.any { it in 'a'..'z' || it in 'A'..'Z' }

    /** Share of letters that are Latin, 0..1. */
    fun latinShare(text: String): Double {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return 0.0
        val latin = letters.count { it in 'a'..'z' || it in 'A'..'Z' }
        return latin.toDouble() / letters.length
    }

    /** Replaces English words with Arabic ones where known, and spells the rest in Arabic letters. */
    fun arabize(text: String): String {
        if (!hasLatin(text)) return text
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c in 'a'..'z' || c in 'A'..'Z') {
                var j = i
                while (j < text.length && (text[j] in 'a'..'z' || text[j] in 'A'..'Z' || text[j] == '-' || text[j] == '\'')) j++
                val word = text.substring(i, j)
                val known = GLOSSARY[word.lowercase()]
                if (known != null) {
                    out.append(known)
                } else {
                    for (ch in word.lowercase()) {
                        if (ch == '-' || ch == '\'') continue
                        out.append(LETTERS[ch] ?: "")
                    }
                }
                i = j
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    /** Meta-prefixes the translator itself produces, cut before anything is spoken. */
    private val ARABIC_META = listOf(
        "الوصف الرئيسي للصورة",
        "الوصف الرئيسي للمشهد",
        "الوصف الرئيسي",
        "وصف الصورة الرئيسي",
        "وصف الصورة",
        "وصف المشهد",
        "الصورة الرئيسية",
        "هذه صورة لـ",
        "هذه صورة ل",
        "هذه صورة",
        "هذه الصورة تظهر",
        "في هذه الصورة",
        "في الصورة",
        "على الصورة",
        "بشكل عام،",
        "بشكل عام",
        "عموماً",
        "عموما",
        "باختصار",
        "الصورة تظهر",
        "الصورة تُظهر",
        "المشهد يظهر",
        "المشهد يُظهر",
        "يمكنك رؤية",
        "ما تراه هو",
    )

    /** Function words: on their own they say nothing, so they never count as description. */
    private val ARABIC_STOP = setOf(
        "من", "في", "على", "إلى", "الى", "عن", "مع", "هذا", "هذه", "ذلك", "تلك", "التي",
        "الذي", "الذين", "هو", "هي", "هم", "كان", "كانت", "يوجد", "هناك", "أو", "او", "ثم",
        "قد", "و", "ب", "ل", "ما", "لا", "أن", "ان", "إن", "اذا", "إذا", "كل", "بعض", "بين",
        "خلال", "حيث", "كما", "لكن", "بل", "حتى", "عند", "لدى", "نحو", "دون", "سوف", "لم",
        "لن", "إنه", "انه", "أيضا", "أيضاً", "ايضا", "جدا", "جداً",
    )

    private val ARABIC_PUNCT = " \t\n،,.؛;:!?\"'«»”“()\u200f\u200e-—•"

    /** A short label ending in a colon adds nothing: "الوصف الرئيسي للصورة: …". */
    private fun stripColonLabel(text: String): String {
        val match = Regex("^([^:：.؟!]{2,40})[:：]\\s*(.+)$").find(text) ?: return text
        val label = match.groupValues[1].trim()
        val rest = match.groupValues[2].trim()
        if (rest.isEmpty()) return text
        if (label.split(Regex("\\s+")).size > 6) return text
        return rest
    }

    /**
     * The Arabic sentence as he should hear it: meta-prefixes and colon labels cut off, dangling
     * connectors dropped, stray punctuation trimmed.
     */
    /**
     * A small model repeats itself: "ملابس مختيفة، وملابس مختيفة على الأريكة".
     *
     * A word or a pair of words twice in a row says nothing the first time did not, and hearing it
     * read out is how a description stops sounding like a person. Compared without punctuation,
     * because the repeat arrives with a comma in front of it.
     */
    fun collapseRepeats(input: String): String {
        val words = input.split(Regex("\\s+")).filter { it.isNotBlank() }.toMutableList()
        if (words.size < 3) return input
        fun bare(word: String) = word.trim(*ARABIC_PUNCT.toCharArray())
        var guard = 0
        var changed = true
        while (changed && guard++ < 5) {
            changed = false
            var i = 0
            while (i + 3 < words.size) {
                if (bare(words[i]) == bare(words[i + 2]) && bare(words[i + 1]) == bare(words[i + 3])) {
                    words.removeAt(i + 3)
                    words.removeAt(i + 2)
                    changed = true
                } else {
                    i++
                }
            }
            i = 1
            while (i < words.size) {
                if (bare(words[i]) == bare(words[i - 1])) {
                    words.removeAt(i)
                    changed = true
                } else {
                    i++
                }
            }
        }
        return words.joinToString(" ")
    }

    fun cleanArabic(text: String): String {
        var working = text.trim()
        if (working.isEmpty()) return ""
        var guard = 0
        while (guard++ < 6) {
            val before = working
            working = working.trim().trimStart(*ARABIC_PUNCT.toCharArray())
            working = stripColonLabel(working)
            for (prefix in ARABIC_META.sortedByDescending { it.length }) {
                if (working.startsWith(prefix)) {
                    working = working.substring(prefix.length).trimStart(*ARABIC_PUNCT.toCharArray())
                    break
                }
            }
            // A dangling connector at the end means the sentence was cut: drop it.
            val words = working.split(Regex("\\s+")).filter { it.isNotBlank() }.toMutableList()
            while (words.size > 1 && words.last().trim(*ARABIC_PUNCT.toCharArray()) in ARABIC_STOP) {
                words.removeAt(words.size - 1)
            }
            working = words.joinToString(" ")
            working = working.replace(Regex("\\s+"), " ")
            if (working == before) break
        }
        working = collapseRepeats(working)
        working = working.trim().trimEnd(*ARABIC_PUNCT.toCharArray())
        return working.trim()
    }

    /** True when what is left is worth speaking: real Arabic, at least three meaningful words. */
    fun speaksArabic(text: String): Boolean {
        val working = text.trim()
        if (working.isEmpty()) return false
        if (working.none { it.isLetter() }) return false
        if (isAppEcho(working)) return false
        if (echoesInstruction(working)) return false
        if (Regex("(.)\\1{3,}").containsMatchIn(working)) return false
        if (repeatWords(working)) return false
        return true
    }

    /** True when the text carries Arabic letters, whatever else is mixed into it. */
    fun hasArabic(text: String): Boolean = text.any { it in '\u0600'..'\u06FF' }

    /** True when one word comes three times in a row: the model looping on itself. */
    private fun repeatWords(text: String): Boolean {
        val words = text.split(Regex("[\\s\\p{P}]+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return false
        var run = 1
        for (index in 1 until words.size) {
            if (words[index] == words[index - 1]) {
                run++
                if (run >= 3) return true
            } else run = 1
        }
        return false
    }

    /**
     * Why a camera answer must not be spoken, by name, or null when it may be.
     *
     * The name goes to the trace so a rejected answer can be read back instead of guessed at.
     * "noArabic" is reported here for a text with no Arabic letters at all; the camera gate keeps
     * such a text, because the description reaches it already translated.
     */
    fun rejectReason(text: String): String? {
        val working = text.trim()
        if (working.isEmpty()) return "empty"
        if (working.none { it.isLetter() }) return "noLetters"
        if (isAppEcho(working)) return "echo"
        if (echoesInstruction(working)) return "instruction"
        if (Regex("(.)\\1{3,}").containsMatchIn(working)) return "repeatChars"
        if (repeatWords(working)) return "repeatWords"
        if (!hasArabic(working)) return "noArabic"
        return null
    }

    /**
     * True when the answer is the model reporting that there is no text in the picture.
     *
     * This is the answer a screen prompt gives to a camera frame: the frame has no writing on it,
     * so the model truthfully says there is none, and the app spoke it as if it were a description
     * of the street in front of him. It is not a description of anything, in either mode.
     */
    fun noText(text: String): Boolean {
        val t = normalizeArabic(text)
        if (t.isBlank()) return false
        val arabic = listOf(
            "لا يوجد نص", "لا توجد نصوص", "لا نص ", "لا نص.", "لا يحتوي على نص", "لا تحتوي على نص",
            "لا ارى نص", "لا أرى نص", "لا يمكن قراءه نص", "لا يمكن قراءة نص", "لا نص مقروء",
            "لا توجد نصوص مقروءه", "لا توجد نصوص مقروءة", "لا يوجد نص مقروء", "بلا نص",
            "لا تظهر نصوص", "لا يظهر نص", "ليس هناك نص", "لا توجد كتابه", "لا توجد كتابة",
        )
        if (arabic.any { t.contains(normalizeArabic(it)) }) return true
        // The same sentence with a word slipped in between: "لا يحتوي هذا على نص".
        val loose = Regex("لا\\s+(يوجد|توجد|يحتوي|تحتوي|اري|أري|يظهر|تظهر|يمكن|هناك)\\s+.{0,24}?نص")
        if (loose.containsMatchIn(t)) return true
        val english = listOf(
            "no text", "there is no text", "no readable text", "no visible text", "without text",
            "does not contain text", "contains no text", "no writing",
        )
        return english.any { t.contains(it) }
    }

    /**
     * Why a camera answer must not be spoken, by name, or null when it may be.
     *
     * A screen is text on glass, not a scene. The checks that keep preambles and our own
     * instruction out of a camera frame are the wrong tool here: they threw away whole correct
     * answers - a shop name repeated on a sign, a row of dots between two lines - and handed him
     * the phone's vague one-line guess instead. A screen answer is judged on two things only: the
     * model is not refusing the job, and there is something in it to listen to.
     */
    fun cameraRejectReason(text: String): String? {
        val working = text.trim()
        if (working.isEmpty()) return "empty"
        if (working.none { it.isLetter() }) return "noLetters"
        // Checked before refusal, because "there is no text" also sits in the refusal list: the
        // name should say what the answer really was.
        if (noText(working)) return "noText"
        if (refusal(working)) return "refusal"
        if (isAppEcho(working)) return "echo"
        if (echoesInstruction(working)) return "instruction"
        return null
    }

    fun screenRejectReason(text: String): String? {
        val working = text.trim()
        if (working.isEmpty()) return "empty"
        if (working.none { it.isLetter() }) return "noLetters"
        if (refusal(working)) return "refusal"
        return null
    }

    /** Arabic letters without the marks that make comparison brittle. */
    private fun normalizeArabic(text: String): String {
        val out = StringBuilder()
        for (c in text) {
            when {
                c in '\u064B'..'\u0652' || c == '\u0640' -> {}
                c == 'أ' || c == 'إ' || c == 'آ' -> out.append('ا')
                c == 'ى' -> out.append('ي')
                c == 'ة' -> out.append('ه')
                c.isLetter() || c.isDigit() -> out.append(c.lowercaseChar())
                else -> out.append(' ')
            }
        }
        return out.toString().replace(Regex("\\s+"), " ").trim()
    }

    /** Phrases from our own instruction that must never be spoken back to him. */
    private val INSTRUCTION_MARKERS = listOf(
        "صف ما تراه", "صف ما تري", "صف ما امام", "اذكر الجهه", "جمله واحده", "جملتين",
        "بجمله قصيره", "اذكر المسافه", "التفاصيل المهمه", "صف ما امام المستخدم",
    )

    private val ENGLISH_INSTRUCTION_MARKERS = listOf(
        "you describe the scene", "describe the scene in one short sentence", "no preamble",
        "for a blind person", "plain everyday words", "you describe what is in front",
    )

    /**
     * True when the answer is our own instruction coming back. The small model does this under
     * pressure, and the text is worthless: it must never be translated or spoken.
     */
    fun echoesInstruction(text: String): Boolean {
        val working = text.trim()
        if (working.isEmpty()) return false
        val lower = working.lowercase()
        if (ENGLISH_INSTRUCTION_MARKERS.any { lower.contains(it) }) return true
        val norm = normalizeArabic(working)
        if (norm.isBlank()) return false
        if (INSTRUCTION_MARKERS.any { norm.contains(it) }) return true
        val words = norm.split(" ").filter { it.isNotBlank() }
        val instruction = normalizeArabic(Local.PROMPT_SHORT + " " + Local.PROMPT_DETAILED)
        val instructionWords = instruction.split(" ").filter { it.length >= 2 }.toSet()
        if (words.size >= 3 && instructionWords.isNotEmpty()) {
            val overlap = words.count { it in instructionWords }
            if (overlap.toDouble() / words.size >= 0.6) return true
        }
        if (words.size <= 10 && (words.first() == "صف" || words.first() == "اذكر")) return true
        return false
    }
}
