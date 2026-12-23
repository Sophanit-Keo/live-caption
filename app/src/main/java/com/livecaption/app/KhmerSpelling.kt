package com.livecaption.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

/** Asks Gemini's text model to spell a Khmer caption right that is partly written in Thai letters. */
class KhmerCorrector(
    private val apiKey: String,
    private val key: GeminiTranslator.Key,
    private val baseUrl: String = Gemini.BASE_URL,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    /**
     * The same [caption] in Khmer letters only. What was [said] in the other language helps to find the words.
     * Throws an exception if there is no usable answer.
     */
    suspend fun correct(caption: String, said: String): String {
        val answer = key.ask(clock) { model ->
            Gemini.generate(baseUrl, apiKey, model, Gemini.requestBody(model, INSTRUCTION, userText(caption, said)), TIMEOUT_MS)
        }
        return tidy(answer, caption) ?: throw IOException("Gemini's answer isn't the caption")
    }

    companion object {
        private const val TIMEOUT_MS = 6_000L

        /** For captions in Khmer, unless the user has asked for words in other letters. */
        fun of(
            target: TargetLanguage?,
            style: TranslationStyle,
            apiKey: String,
            key: GeminiTranslator.Key,
            baseUrl: String,
            clock: () -> Long,
        ): KhmerCorrector? =
            if (target?.tag != TargetLanguage.KHMER || style.terms.any { KhmerLetters.foreignIn(it.translation ?: it.source) }) null
            else KhmerCorrector(apiKey, key, baseUrl, clock)

        internal const val INSTRUCTION =
            "You correct live captions in Khmer. A voice said the caption in Khmer, but the speech recognition that wrote it " +
                "down took some of the words for Thai or another language. It wrote them in that language's script, by their " +
                "sound or by their meaning. Reply with only the corrected caption: in place of those words the Khmer words " +
                "that the voice must have said, all in Khmer script and with the usual Khmer spelling. What is already right " +
                "stays as it is, in the same order. Do not translate the caption anew, and do not add, leave out or explain " +
                "anything. Names and brands in Latin letters, and numbers, stay as they are. " +
                "Do not put spaces between Khmer words; use spaces only where Khmer writing normally separates phrases. " +
                "If the caption stops in the middle of a sentence, so does your reply."

        internal fun userText(caption: String, said: String): String = buildString {
            if (said.isNotBlank()) {
                append("What the voice was translating, to help you find the words (it may be more than the caption):\n")
                append(said.trim()).append("\n\n")
            }
            append("Correct this caption:\n").append(caption)
        }

        /** The [answer] as a caption, or null if it can't be the same [caption] in Khmer. */
        internal fun tidy(answer: String, caption: String): String? {
            val line = answer.lines().joinToString(" ") { it.trim() }.trim(' ', '"', '“', '”')
            if (line.length !in caption.length / 2..caption.length * 2 + 20 || line.none { it in 'ក'..'៓' }) return null
            // It goes on where the caption went on, and ends where it ended.
            val end = caption.takeLastWhile { it in SENTENCE_ENDS }
            return KhmerLetters.from(line.trimEnd { it in SENTENCE_ENDS || it == ' ' } + end)
        }

        private const val SENTENCE_ENDS = "។៕.!?…"
    }
}

/**
 * Keeps the captions of Gemini Live in Khmer. Gemini writes down what its own voice says, and now and then it
 * takes that for Thai. Nobody sees the Thai letters: at first the Khmer ones for them are shown ([KhmerLetters]),
 * and a moment later the sentence as Gemini's text model spells it ([correct]).
 *
 * Free keys allow only a few requests per minute, so whole sentences are corrected, and what there is of a longer
 * one only while there are enough requests left. The newest comes first, because that is what the user is reading.
 *
 * Call from [scope]'s single thread.
 */
class KhmerSpelling(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val correct: suspend (caption: String, said: String) -> String,
    /** More is spelled right than before: what is on the screen can be shown again. */
    private val onCorrected: () -> Unit,
    private val onProblem: (Exception) -> Unit = {},
) {
    /** A sentence as Gemini wrote it, and what was said at that time. */
    private class Wrong(val text: String, val said: String)

    /** Something that has been written down as it was [shown] first. */
    private class Kept(val text: String, var shown: String, val again: (String) -> Unit)

    /** What Gemini wrote, and how it is spelled right; the newest last. */
    private val corrections = LinkedHashMap<String, String>()

    /** What was said lately, and the sentence that Gemini is writing down. */
    private val said = StringBuilder()
    private val open = StringBuilder()
    private var lastPieceAt = Long.MIN_VALUE / 2

    /** [open] has had foreign letters since then. */
    private var wrongSince: Long? = null
    private var pause: Job? = null

    /** Sentences to correct, the newest last. */
    private val waiting = ArrayDeque<Wrong>()
    private var work: Job? = null

    /** When there were requests in the last minute, and until when there can be none. */
    private val requests = ArrayDeque<Long>()
    private var restingUntil = Long.MIN_VALUE
    private var isRefused = false
    private val kept = ArrayDeque<Kept>()

    /** [text], which Gemini wrote, as well as it can be spelled at this moment. */
    fun shown(text: String): String = if (KhmerLetters.foreignIn(text)) KhmerLetters.from(read(text).text) else text

    /** For [text] that has been written down as it is [shown] now: calls [again] whenever more of it is right. */
    fun keep(text: String, again: (String) -> Unit) {
        if (read(text).isRight) return
        kept.addLast(Kept(text, shown(text), again))
        while (kept.size > MAX_KEPT) kept.removeFirst()
        Sentences.split(text).forEach(::check) // It may have been cut elsewhere than the sentences so far.
    }

    /** Somebody said [text], in the language that is translated. */
    fun heard(text: String) {
        said.append(text)
        if (said.length > 2 * MAX_SAID) said.delete(0, said.length - MAX_SAID)
    }

    /** The next piece of what Gemini writes down. */
    fun append(piece: String) {
        if (clock() - lastPieceAt > SentenceBuffer.RESET_AFTER_MS) endSentence()
        lastPieceAt = clock()
        open.append(piece)
        Sentences.boundaries(open.toString(), streaming = true).lastOrNull()?.let(::finish)
        checkOpen()
    }

    /** The voice paused for longer: what it was saying is a finished sentence. */
    fun endSentence() = finish(open.length)

    /** What Gemini wrote up to [end] is corrected by itself, and the rest begins with a new word. */
    private fun finish(end: Int) {
        pause?.cancel()
        wrongSince = null
        val text = open.substring(0, end)
        open.delete(0, end)
        Sentences.split(text).forEach(::check)
    }

    /** The sentence may still take long: corrects what there is of it. */
    private fun checkOpen() {
        pause?.cancel()
        val text = open.toString().trim()
        if (text.isNotEmpty() && text.last() in "។!?") return check(text) // More may follow, but not in this sentence.
        if (!KhmerLetters.foreignIn(read(text).text)) {
            wrongSince = null
            return
        }
        val since = wrongSince ?: clock().also { wrongSince = it }
        val words = open.indexOfLast { it == ' ' || it == ZERO_WIDTH_SPACE } + 1 // Those that are written to their end.
        if (clock() - since >= PATIENCE_MS && areEnoughLeft() && !read(open.substring(0, words)).isRight) {
            finish(words)
            return checkOpen()
        }
        pause = scope.launch {
            delay(PAUSE_MS)
            if (areEnoughLeft()) check(text)
        }
    }

    /** Has [text] corrected if it needs that. */
    private fun check(text: String) {
        if (isRefused || read(text).isRight) return
        // Nobody needs the same sentence as it was when there was less of it, unless it has been written down like that.
        waiting.removeAll { w -> w.text == text || text.startsWith(w.text) && kept.none { w.text in it.text } }
        waiting.addLast(Wrong(text, said.takeLast(MAX_SAID).toString()))
        while (waiting.size > MAX_WAITING) waiting.removeFirst()
        if (work?.isActive != true) work = scope.launch { correctAll() }
    }

    private suspend fun correctAll() {
        while (true) {
            val next = waiting.lastOrNull() ?: return
            val wait = nextRequestAt() - clock()
            if (wait > 0) {
                delay(wait) // By then there may be a newer one.
                continue
            }
            waiting.removeLast()
            if (read(next.text).isRight) continue
            requests.addLast(clock())
            try {
                learn(next.text, correct(next.text, next.said))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onProblem(e)
                if (e is RateLimitedException) {
                    restingUntil = clock() + e.retryAfterMs
                    waiting.addFirst(next)
                } else if (e is GeminiException && e.code in 400..499) { // It would be the same each time.
                    isRefused = true
                    waiting.clear()
                }
            }
        }
    }

    private fun nextRequestAt(): Long =
        maxOf(restingUntil, if (requestsLately() < MAX_PER_MINUTE) Long.MIN_VALUE / 2 else requests.first() + MINUTE_MS)

    private fun requestsLately(): Int {
        while (requests.isNotEmpty() && clock() - requests.first() >= MINUTE_MS) requests.removeFirst()
        return requests.size
    }

    /** The sentences that will be finished in the next minute won't have to wait because of one that isn't. */
    private fun areEnoughLeft() = requestsLately() < MAX_PER_MINUTE / 3

    private fun learn(wrong: String, right: String) {
        corrections[wrong] = right
        while (corrections.size > MAX_CORRECTIONS) corrections.remove(corrections.keys.first())
        for (k in kept) {
            val now = shown(k.text)
            if (now != k.shown) k.again(now)
            k.shown = now
        }
        kept.removeAll { read(it.text).isRight }
        onCorrected()
    }

    /** A text with all corrections that are known. It [isRight] if there is nothing left to correct. */
    private class Reading(val text: String, val isRight: Boolean)

    private fun read(text: String): Reading {
        if (!KhmerLetters.foreignIn(text)) return Reading(text, isRight = true)
        val result = StringBuilder()
        val unknown = StringBuilder()
        var isCut = false
        var i = 0
        while (i < text.length) {
            // The longest correction knows the most of the sentence. They all begin with a whole word.
            val known = if (isInWord(text, i)) null else corrections.entries.filter { text.startsWith(it.key, i) }.maxByOrNull { it.key.length }
            if (known == null) {
                result.append(text[i])
                unknown.append(text[i])
                i++
            } else {
                result.append(known.value)
                i += known.key.length
                if (isInWord(text, i)) isCut = true // It is from when there was less of the sentence: half a word.
            }
        }
        return Reading(result.toString(), isRight = !isCut && !KhmerLetters.foreignIn(unknown.toString()))
    }

    /** Whether the same word goes on at [i]. */
    private fun isInWord(text: String, i: Int) = i > 0 && i < text.length && isLetter(text[i - 1]) && isLetter(text[i])

    private fun isLetter(c: Char) = c.isLetter() || c.category in MARKS

    private companion object {
        val MARKS = setOf(CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK)
        const val ZERO_WIDTH_SPACE = '\u200B'

        /** Without a new piece for so long, the voice has come to the end of a phrase. */
        const val PAUSE_MS = 800L

        /** A sentence that is wrong for so long is corrected before it is finished. */
        const val PATIENCE_MS = 3_000L

        /** About as much as free keys allow. */
        const val MAX_PER_MINUTE = 12
        const val MINUTE_MS = 60_000L

        const val MAX_SAID = 300
        const val MAX_WAITING = 10
        const val MAX_CORRECTIONS = 50
        const val MAX_KEPT = 20
    }
}
