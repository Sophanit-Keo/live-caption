package com.livecaption.app

/** How polite the translation should sound. */
enum class Tone {
    NATURAL, POLITE, CASUAL;

    companion object {
        fun fromName(name: String?): Tone = entries.firstOrNull { it.name == name } ?: NATURAL
    }
}

/** A name or term and the translation to use; null keeps it as it is. */
data class Term(val source: String, val translation: String?)

/** What the user told the Gemini engines about the translation they want. */
data class TranslationStyle(
    /** What is being watched, to help with terms and names. */
    val topic: String = "",
    val tone: Tone = Tone.NATURAL,
    val terms: List<Term> = emptyList(),
) {
    /**
     * The tone and the user's own words as instructions for an interpreter into [targetName]; empty
     * if there are none. The words may have been written for another language than that.
     */
    fun rules(targetName: String): String = buildList {
        when (tone) {
            Tone.NATURAL -> Unit
            Tone.POLITE -> add("Use polite, formal language, as when speaking to an audience or to elders.")
            Tone.CASUAL -> add("Use casual, friendly language, as between close friends.")
        }
        val (kept, fixed) = terms.partition { it.translation == null || it.translation == it.source }
        if (fixed.isNotEmpty()) {
            add(fixed.joinToString(", ", "Always translate ", ".") { "\"${it.source}\" as \"${it.translation}\"" })
            add("If such a translation is a word of another language, use the $targetName word for it instead.")
        }
        if (kept.isNotEmpty()) {
            add(kept.joinToString(", ", "Keep these untranslated and spelled like this: ", ".") { "\"${it.source}\"" })
        }
    }.joinToString(" ")

    companion object {
        private const val MAX_TERMS = 100
        private const val MAX_TERM_CHARS = 80
        private val SEPARATOR = Regex("\\s*(=>|→|=)\\s*")

        /** Reads the user's own words: one per line, "term = translation", or just "term" to keep it as it is. */
        fun parseTerms(text: String): List<Term> =
            text.lineSequence().mapNotNull { line ->
                val parts = line.split(SEPARATOR, limit = 2).map { it.replace('"', '\'').trim().take(MAX_TERM_CHARS) }
                parts[0].takeIf { it.isNotEmpty() }?.let { Term(it, parts.getOrNull(1)?.takeIf(String::isNotEmpty)) }
            }.distinctBy { it.source.lowercase() }.take(MAX_TERMS).toList()
    }
}
