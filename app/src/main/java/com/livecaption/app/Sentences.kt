package com.livecaption.app

/** Finds where sentences end, in many scripts. */
object Sentences {
    /** End a sentence wherever they appear (no space needed after them, as in Khmer and Chinese). */
    private const val STRONG_ENDS = "!?…。！？។៕؟।॥።"
    private const val CLOSERS = "\"'”’)]}»」』）"
    private val ABBREVIATIONS = setOf("mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "e.g", "i.e", "no", "fig", "approx")

    /**
     * End offsets of the complete sentences in [text]. A full stop ends a sentence only when
     * followed by a space (not in "3.5") and not after a known abbreviation ("Mr.") or an
     * initial ("J."). With [streaming], nothing at the very end counts yet: the next piece of
     * text may still continue it ("3." then "5", or "?" then "!").
     */
    fun boundaries(text: String, streaming: Boolean = false): List<Int> {
        val ends = ArrayList<Int>()
        var sentenceStart = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            var end = -1
            if (c in STRONG_ENDS || c == '.') {
                var j = i + 1
                while (j < text.length && (text[j] in STRONG_ENDS || text[j] == '.')) j++
                while (j < text.length && text[j] in CLOSERS) j++
                val atEnd = j >= text.length
                val strong = text.substring(i, j).any { it in STRONG_ENDS }
                end = when {
                    atEnd -> if (streaming) -1 else j
                    strong -> j
                    text[j].isWhitespace() && !isAbbreviation(text, sentenceStart, i) -> j
                    else -> -1
                }
                if (end < 0) {
                    i = j
                    continue
                }
            }
            if (end > 0) {
                if (text.substring(sentenceStart, end).isNotBlank()) ends += end
                sentenceStart = end
                i = end
            } else {
                i++
            }
        }
        return ends
    }

    /** [text] cut into trimmed sentences; the last one may be unfinished. */
    fun split(text: String, streaming: Boolean = false): List<String> {
        val result = ArrayList<String>()
        var start = 0
        for (end in boundaries(text, streaming)) {
            text.substring(start, end).trim().takeIf { it.isNotEmpty() }?.let(result::add)
            start = end
        }
        text.substring(start).trim().takeIf { it.isNotEmpty() }?.let(result::add)
        return result
    }

    private fun isAbbreviation(text: String, sentenceStart: Int, dot: Int): Boolean {
        var k = dot - 1
        while (k >= sentenceStart && (text[k].isLetter() || text[k] == '.')) k--
        val word = text.substring(k + 1, dot)
        return word.lowercase() in ABBREVIATIONS || (word.length == 1 && word[0].isUpperCase())
    }

    /**
     * How many of the newest items fit: the smallest start index such that items from there to
     * the end take at most [maxLines] lines ([linesFrom] measures them). The newest item is
     * always kept, even when it alone is longer.
     */
    fun fitNewest(count: Int, maxLines: Int, linesFrom: (Int) -> Int): Int {
        if (count <= 1) return 0
        var best = count - 1
        for (from in count - 2 downTo 0) {
            if (linesFrom(from) <= maxLines) best = from else break
        }
        return best
    }
}

/** One finished sentence and who said it (when known). */
data class Sentence(val text: String, val speaker: SpeakerInfo? = null)

/**
 * What the subtitles hold: finished sentences (oldest first) and the sentence being spoken,
 * whose part from [pendingStart] on may still change.
 */
data class SentenceSnapshot(
    val done: List<Sentence>,
    val current: String,
    val pendingStart: Int = current.length,
    val currentSpeaker: SpeakerInfo? = null,
) {
    val isEmpty: Boolean get() = done.isEmpty() && current.isEmpty()

    /** The sentence being spoken, or else the last finished one. */
    fun newest(): CaptionText =
        if (current.isNotEmpty()) CaptionText(current, pendingStart) else CaptionText(done.lastOrNull()?.text.orEmpty())

    /** Who said [newest]. */
    fun newestSpeaker(): SpeakerInfo? = if (current.isNotEmpty()) currentSpeaker else done.lastOrNull()?.speaker

    /**
     * All of it as one run of text, cut from the front to [maxChars] (continuous subtitles).
     * [marker] gives text to put before a sentence whose speaker differs from the one before.
     */
    fun continuous(maxChars: Int = DEFAULT_MAX_CHARS, marker: (SpeakerInfo?) -> String = { "" }): CaptionText {
        val parts = done.map { it.text to it.speaker } + listOfNotNull((current to currentSpeaker).takeIf { current.isNotEmpty() })
        var previous: SpeakerInfo? = null
        val full = parts.joinToString(" ") { (text, speaker) ->
            val changed = speaker != null && speaker != previous
            previous = speaker ?: previous
            (if (changed) marker(speaker) else "") + text
        }
        val tail = displayTail(full, maxChars)
        val pendingLength = current.length - pendingStart
        return CaptionText(tail, if (pendingLength <= 0) tail.length else (tail.length - pendingLength).coerceAtLeast(0))
    }

    companion object {
        val EMPTY = SentenceSnapshot(emptyList(), "")

        /** Sentences without speaker information. */
        fun of(done: List<String>, current: String, pendingStart: Int = current.length) =
            SentenceSnapshot(done.map { Sentence(it) }, current, pendingStart)
    }
}

/**
 * Caption text, kept as sentences so the subtitles can show them one by one. Text arrives as
 * whole finished chunks ([commit]: a recognised utterance or a translation), as streaming
 * fragments ([append]: Gemini Live transcripts), or as a replaceable guess for the words being
 * spoken ([setPending]). Each can say who is speaking. After [resetAfterMs] of silence the
 * next text starts afresh. [spelled] gives the way to show a sentence, or the beginning of one, at this moment.
 */
class SentenceBuffer(
    private val maxSentences: Int = 6,
    private val resetAfterMs: Long = RESET_AFTER_MS,
    private val spelled: (String) -> String = { it },
    private val clock: () -> Long,
) {
    private val done = ArrayDeque<Sentence>()
    private val open = StringBuilder()
    private var openSpeaker: SpeakerInfo? = null
    private var pending = ""
    private var pendingSpeaker: SpeakerInfo? = null
    private var lastUpdate = Long.MIN_VALUE / 2

    /** A finished piece of text: every sentence in it is complete. */
    fun commit(text: String, speaker: SpeakerInfo? = null) {
        touch()
        closeOpen()
        addDone(Sentences.split(text), speaker)
        pending = ""
        pendingSpeaker = null
    }

    /** Streaming final text, exactly as received (fragments carry their own spaces). */
    fun append(fragment: String, speaker: SpeakerInfo? = null) {
        if (fragment.isEmpty()) return
        touch()
        if (speaker != null) openSpeaker = speaker
        open.append(fragment)
        pending = ""
        pendingSpeaker = null
        val ends = Sentences.boundaries(open.toString(), streaming = true)
        if (ends.isNotEmpty()) {
            val text = open.toString()
            addDone(Sentences.split(text.substring(0, ends.last())), openSpeaker)
            open.setLength(0)
            open.append(text.substring(ends.last()).trimStart())
        }
    }

    /** The words being spoken now; replaced by the next guess, cleared by [commit] or [append]. */
    fun setPending(text: String, speaker: SpeakerInfo? = null) {
        touch()
        pending = text.trim()
        if (speaker != null) pendingSpeaker = speaker
    }

    /** The speaker paused: what was being said is a finished sentence. */
    fun endSegment() = closeOpen()

    fun clear() {
        done.clear()
        open.setLength(0)
        openSpeaker = null
        pending = ""
        pendingSpeaker = null
    }

    /** The next text starts afresh, and what is here isn't on the screen any more. */
    val isOver: Boolean get() = clock() - lastUpdate > resetAfterMs

    fun snapshot(): SentenceSnapshot {
        val guess = spelled(pending)
        val current = listOf(spelled(open.toString().trim()), guess).filter { it.isNotEmpty() }.joinToString(" ")
        val finished = done.map { it.copy(text = spelled(it.text)) }.filter { it.text.isNotEmpty() }
        return SentenceSnapshot(finished, current, current.length - guess.length, pendingSpeaker ?: openSpeaker)
    }

    private fun closeOpen() {
        if (open.isNotBlank()) addDone(Sentences.split(open.toString()), openSpeaker)
        open.setLength(0)
    }

    private fun addDone(sentences: List<String>, speaker: SpeakerInfo?) {
        for (s in sentences) if (s.isNotBlank()) done.addLast(Sentence(s, speaker))
        while (done.size > maxSentences) done.removeFirst()
    }

    private fun touch() {
        if (isOver) clear()
        lastUpdate = clock()
    }

    companion object {
        const val RESET_AFTER_MS = 8_000L
    }
}
