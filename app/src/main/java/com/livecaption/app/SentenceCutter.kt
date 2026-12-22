package com.livecaption.app

/**
 * Ends long sentences at short pauses. The speech recognizer waits for half a second to a
 * second of silence, and fluent speakers rarely pause that long: in 20 minutes of read English
 * (LibriSpeech, 8 speakers, small model) its median sentence took 9.2 seconds and one in ten ran
 * into its limit of 20, with the translation and the voice waiting all that time. With these
 * pauses the median is 4.6 seconds and the 90th percentile 9.2. Word errors went from 10.7% to
 * 11.0%, and English → Khmer translations of 60 long sentences were as good in pieces as whole
 * (chrF 42.7 and 42.6).
 *
 * Only real pauses count, when nothing new is heard and it is quiet. Cutting on missing words
 * alone would also work over loud music, but raised word errors to 13.6%.
 */
class SentenceCutter {
    private var last = ""
    private var unchanged = 0
    private val speech = ArrayList<Double>()

    /**
     * Called after every 200 ms of audio with the sentence so far ([partial]) and how loud those
     * 200 ms were ([level], any linear scale). Returns true if the sentence should end here.
     */
    fun shouldEnd(partial: String, level: Double): Boolean {
        if (partial.isEmpty()) return false
        if (partial != last) {
            last = partial
            unchanged = 0
            speech += level
            return false
        }
        unchanged++
        val words = partial.count { it == ' ' } + 1
        val usual = speech.sorted()[speech.size / 2]
        return PAUSES.any { words >= it.words && unchanged >= it.chunks && level < it.quiet * usual }
    }

    /** A new sentence begins. */
    fun reset() {
        last = ""
        unchanged = 0
        speech.clear()
    }

    /** With at least [words] words, [chunks] without a new one end the sentence if quieter than [quiet] × speech. */
    private class Pause(val words: Int, val chunks: Int, val quiet: Double)

    private companion object {
        /** The longer the sentence, the shorter the pause that ends it. */
        val PAUSES = listOf(Pause(8, 2, 0.2), Pause(25, 1, 0.3))
    }
}
