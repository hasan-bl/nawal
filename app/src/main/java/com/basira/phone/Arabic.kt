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
    )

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
        // Strip one opener if the sentence begins with it.
        lower = working.lowercase()
        for (opener in PREAMBLE.sortedByDescending { it.length }) {
            if (lower.startsWith(opener)) {
                working = working.substring(opener.length).trimStart(' ', ',', ':', '-')
                lower = working.lowercase()
                break
            }
        }
        working = working.replace(Regex("\\s+"), " ").trim()
        working = working.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        return working.trim()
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
}
