package com.livecaption.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class SentenceCutterTest {

    private val cutter = SentenceCutter()

    /** Speaks [count] words, one per 200 ms at normal loudness; none of them may end the sentence. */
    private fun speak(count: Int): String {
        var text = ""
        repeat(count) {
            text = "$text word$it".trim()
            assertFalse(cutter.shouldEnd(text, 1_000.0))
        }
        return text
    }

    @Test
    fun aLongSentenceEndsAtAShortQuietPause() {
        val text = speak(8)
        assertFalse(cutter.shouldEnd(text, 50.0)) // 200 ms: could be a gap between words.
        assertTrue(cutter.shouldEnd(text, 50.0))
    }

    @Test
    fun aShortSentenceIsLeftToTheRecognizer() {
        val text = speak(7)
        repeat(5) { assertFalse(cutter.shouldEnd(text, 0.0)) }
    }

    @Test
    fun aLongWordOrMusicIsNotAPause() {
        val text = speak(12)
        repeat(5) { assertFalse(cutter.shouldEnd(text, 600.0)) }
    }

    @Test
    fun aVeryLongSentenceEndsAtTheFirstGap() {
        assertTrue(cutter.shouldEnd(speak(25), 200.0))
    }

    @Test
    fun aNewSentenceStartsFromZero() {
        speak(20)
        cutter.reset()
        assertFalse(cutter.shouldEnd("", 0.0))
        val text = speak(3)
        repeat(3) { assertFalse(cutter.shouldEnd(text, 0.0)) }
    }

    @Test
    fun loudnessIsTheRootMeanSquare() {
        assertEquals(sqrt(12.5), CaptionService.loudness(shortArrayOf(3, -4, 0), 2), 1e-9)
        assertEquals(0.0, CaptionService.loudness(ShortArray(5), 0), 0.0)
    }
}
