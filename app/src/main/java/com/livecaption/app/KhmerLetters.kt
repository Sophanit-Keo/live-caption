package com.livecaption.app

import java.lang.Character.UnicodeScript

/**
 * Khmer and Thai have the same old script behind them, and many of the same words: "ភាសា" (language)
 * is "ภาษา" in Thai. Gemini takes Khmer for Thai now and then, and writes it down in Thai letters.
 * With the Khmer letters for them, such words can be read again: some are right at once, the others
 * are spelled about as they sound.
 */
object KhmerLetters {

    /** Khmer, names in Latin letters, formulas, and everything that belongs to no script: digits, punctuation, emoji. */
    private val AT_HOME = setOf(
        UnicodeScript.KHMER, UnicodeScript.LATIN, UnicodeScript.GREEK, UnicodeScript.COMMON, UnicodeScript.INHERITED,
        UnicodeScript.UNKNOWN,
    )

    /** Whether [text] has letters that have no place in Khmer captions. */
    fun foreignIn(text: String): Boolean = text.codePoints().anyMatch { UnicodeScript.of(it) !in AT_HOME }

    /** [text] with Khmer letters for Thai (and Lao) ones. Those of other scripts stay as they are. */
    fun from(text: String): String {
        if (text.none(::isThaiOrLao)) return text
        // Lao has the same letters at the same places, one block further.
        val thai = text.map { if (it in '\u0E80'..'\u0EFF') it - 0x80 else it }.joinToString("")
        return Reader(PATTERNS.fold(thai) { t, (pattern, khmer) -> pattern.replace(t, khmer) }).read()
    }

    /** All but the sign for the Thai currency, which belongs to no script. */
    private fun isThaiOrLao(c: Char) = c in '\u0E01'..'\u0EFF' && c != '฿'

    private const val SUBSCRIPT = '្'

    /** Whole words and syllables, before the letters are read one by one. */
    private val PATTERNS = listOf(
        "เขมร" to "ខ្មែរ",
        "กัมพูชา" to "កម្ពុជា",
        "ไทย" to "ថៃ",
        "สวัสดี" to "សួស្តី",
        "(?<![เแ])ก็" to "ក៏",
        "[\u0E47-\u0E4B\u0E4E]" to "", // Tones and shortness: Khmer has no signs for them.
        "ประ(?=[ก-ฮเแโใไ])" to "ប្រ",
        "รรม" to "ម្ម",
        "รร(?=[ก-ฮ])" to "ั",
    ).map { (thai, khmer) -> Regex(thai) to khmer }

    /** From ก to ฮ. */
    private val CONSONANTS =
        "ក ខ ខ គ គ ឃ ង ច ឆ ជ ស ឈ ញ ដ ដ ឋ ឌ ឍ ណ ដ ត ថ ទ ធ ន ប ប ផ ហ្វ ព ហ្វ ភ ម យ រ ឫ ល ឭ វ ស ស ស ហ ឡ អ ហ"
            .split(' ').withIndex().associate { (i, khmer) -> 'ก' + i to khmer }

    private val SIGNS = mapOf(
        'ะ' to "ះ", 'ั' to "័", 'า' to "ា", 'ำ' to "ាំ", 'ิ' to "ិ", 'ี' to "ី", 'ึ' to "ឹ", 'ื' to "ឺ", 'ุ' to "ុ", 'ู' to "ូ",
        '์' to "៍", 'ํ' to "ំ", 'ๆ' to "ៗ",
        '\u0E3C' to "្ល", '\u0E3D' to "ៀ", '\u0E5C' to "ណ", '\u0E5D' to "ម៉", // Only Lao has these.
    ) + ('๐'..'๙').associateWith { ('០' + (it - '๐')).toString() }

    /** The vowels that Thai writes before the consonant that they follow. */
    private val BEFORE = mapOf('เ' to "េ", 'แ' to "ែ", 'โ' to "ោ", 'ใ' to "ៃ", 'ไ' to "ៃ")

    /** The vowels above, below and behind a consonant. */
    private const val AFTER = "ะัาำิีึืุู"

    /** Two consonants said as one. Thai just writes both, Khmer puts the second one below the first. */
    private val PAIRS =
        "กร กล กว ขร ขล ขว คร คล คว จร ชร ซร ดร ตร ทร บร บล ปร ปล พร พล ฟร ฟล ศร สร".split(' ').toSet()

    /** After a ห that isn't said itself, but changes how they sound. */
    private val AFTER_H =
        mapOf('ง' to "ង៉", 'ญ' to "ញ៉", 'น' to "ណ", 'ม' to "ម៉", 'ย' to "យ៉", 'ร' to "រ៉", 'ล' to "ឡ", 'ว' to "វ៉")

    /** Reads Thai syllable by syllable: its vowels stand all around the consonants. */
    private class Reader(private val text: String) {
        private val out = StringBuilder(text.length * 2)
        private var i = 0

        fun read(): String {
            while (i < text.length) {
                val c = text[i]
                if (c in BEFORE || c in CONSONANTS) readSyllable() else {
                    i++
                    out.append(SIGNS[c] ?: if (isThaiOrLao(c)) "" else c)
                }
            }
            return out.toString()
        }

        private fun readSyllable() {
            val before = text[i].takeIf { it in BEFORE }
            if (before != null) i++
            if (before != null && !isConsonant(i)) {
                if (i < text.length) out.append(BEFORE[before]) // Otherwise its consonant hasn't come yet.
                return
            }
            readConsonants(before)
            out.append(if (before != null) vowelAround(before) else vowelAfter())
        }

        private fun readConsonants(before: Char?) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            val khmer = CONSONANTS[c]
            when {
                khmer == null -> {
                    out.append(c)
                    i++
                    while (text.getOrNull(i) == SUBSCRIPT && isConsonant(i + 1)) out.append(SUBSCRIPT).append(text[i + 1]).also { i += 2 }
                }
                out.endsWith(SUBSCRIPT) -> out.append(khmer).also { i++ }
                c == 'ห' && next in AFTER_H && isSilentH(before, next) -> out.append(AFTER_H[next]).also { i += 2 }
                c == 'อ' && next == 'ย' && hasVowel(i + 1) -> out.append(AFTER_H['ย']).also { i += 2 }
                "$c$next" in PAIRS && isPair(before, next) -> out.append(khmer).append(SUBSCRIPT).append(CONSONANTS[next]).also { i += 2 }
                c == 'ด' && before == null && endsSyllable() -> out.append('ត').also { i++ }
                else -> out.append(khmer).also { i++ }
            }
        }

        private fun isSilentH(before: Char?, next: Char?) =
            before != null || hasVowel(i + 1) || (next != 'ว' && isConsonant(i + 2))

        /** Whether the consonants at [i] and after it are said as one: "กรม", but "กร-ณี" and "พร". */
        private fun isPair(before: Char?, next: Char?): Boolean = when (before) {
            null -> hasVowel(i + 1) || (next != 'ว' && isConsonant(i + 2) && !hasVowel(i + 2))
            'เ' -> hasVowel(i + 1) || (isConsonant(i + 2) && !hasVowel(i + 2))
            else -> !hasVowel(i + 1)
        }

        /** The consonant at [i] comes after a vowel, and has none itself. */
        private fun endsSyllable() =
            i > 0 && (text[i - 1] in AFTER || isConsonant(i - 1)) && !hasVowel(i) && !isVowelO(i + 1) && !isVowelU(i + 1)

        private fun vowelAround(before: Char): String = when (before) {
            'เ' -> when {
                take("ีย") || take("ี") -> "ៀ"
                take("ือ") || take("ื") -> "ឿ"
                take("ิ") -> "ើ"
                take("าะ") -> "ោះ"
                take("า") -> "ៅ"
                isVowelO(i) -> "ើ".also { i++ }
                text.getOrNull(i) == 'ย' && !hasVowel(i) -> "ើ"
                else -> "េ"
            }
            'ใ', 'ไ' -> "ៃ".also { if (text.getOrNull(i) == 'ย' && !hasVowel(i)) i++ }
            else -> BEFORE.getValue(before)
        }

        private fun vowelAfter(): String = when {
            take("ัว") -> "ួ"
            take("ัย") -> "័យ"
            take("ัง") -> "ាំង"
            take("ัม") -> "ាំ"
            text.getOrNull(i) == 'ั' && isConsonant(i + 1) ->
                (if (text[i + 1] == 'ด') "ត" else CONSONANTS[text[i + 1]] ?: text[i + 1].toString()).let { "ា$it់" }.also { i += 2 }
            take("ือ") -> "ឺ"
            isVowelU(i) -> "ួ".also { i++ }
            isVowelO(i) -> "".also { i++ } // Khmer consonants have this vowel by themselves.
            else -> ""
        }

        private fun take(signs: String): Boolean = text.startsWith(signs, i).also { if (it) i += signs.length }

        private fun isConsonant(at: Int) = text.getOrNull(at).let { it != null && (it in CONSONANTS || it in 'ក'..'អ') }

        /** The consonant [at] this place has a vowel behind, above or below it. */
        private fun hasVowel(at: Int) = text.getOrNull(at + 1).let { it != null && (it in AFTER || it in 'ា'..'ៅ') }

        /** An อ behind a consonant is a vowel, unless it has one itself or begins a word like "อยู่". */
        private fun isVowelO(at: Int) =
            text.getOrNull(at) == 'อ' && !hasVowel(at) && !(text.getOrNull(at + 1) == 'ย' && hasVowel(at + 1))

        /** A ว between two consonants is a vowel: "สวน". */
        private fun isVowelU(at: Int) = text.getOrNull(at) == 'ว' && isConsonant(at + 1) && !hasVowel(at + 1)
    }
}
