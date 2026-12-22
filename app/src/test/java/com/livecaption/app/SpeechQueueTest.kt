package com.livecaption.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechQueueTest {

    /** A queue of sentences given by their length in milliseconds. */
    private fun queue(vararg ms: Long) = SpeechQueue<Long> { it }.also { q -> ms.forEach(q::add) }

    private fun SpeechQueue<Long>.rest() = generateSequence { next() }.toList()

    @Test
    fun speaksFasterTheMoreIsWaiting() {
        val q = queue()
        assertEquals(1f, q.speed(aheadMs = 0), 0f)
        assertEquals(1.25f, q.speed(aheadMs = 2_000), 0.001f)
        q.add(1_000)
        assertEquals(1.375f, q.speed(aheadMs = 2_000), 0.001f)
        q.add(20_000)
        assertEquals(SpeechQueue.TOP_SPEED, q.speed(aheadMs = 2_000), 0f)
    }

    @Test
    fun skipsTheOldestSentencesOnlyWhenFarBehind() {
        // 4 s in the engine and 12 s waiting take 12 s at the highest speed: just in time.
        val inTime = queue(3_000, 3_000, 6_000)
        inTime.trim(aheadMs = 4_000)
        assertEquals(0, inTime.dropped)

        // One second more: the newest sentence must start within 8 s.
        val late = queue(4_000, 3_000, 3_000, 3_000)
        late.trim(aheadMs = 4_000)
        assertEquals(1, late.dropped)
        assertEquals(listOf(3_000L, 3_000L, 3_000L), late.rest())
        assertNull(late.next())
    }

    @Test
    fun neverSkipsTheNewestSentence() {
        val q = queue(2_000, 30_000)
        q.trim(aheadMs = 15_000)
        assertEquals(listOf(30_000L), q.rest())
        assertEquals(1, q.dropped)
    }

    @Test
    fun learnsHowLongTheVoiceNeeds() {
        val time = SpeakingTime()
        val sentence = "Today we are cooking fried rice." // 27 letters
        assertEquals(250 + 27 * 70L, time.of(sentence))
        repeat(20) { time.learn(sentence, 250 + 27 * 110L) }
        assertEquals((250 + 27 * 110L).toDouble(), time.of(sentence).toDouble(), 5.0)
        // Very short sentences and wrong reports say nothing about the speed.
        time.learn("Yes.", 5_000)
        time.learn(sentence, 0)
        assertEquals((250 + 27 * 110L).toDouble(), time.of(sentence).toDouble(), 5.0)
        // A Chinese character is a syllable, and the invisible breaks between Khmer words are silent.
        assertEquals(SpeakingTime().of("abcdefghijkl"), SpeakingTime().of("今天天气"))
        assertEquals(SpeakingTime().of("ខ្ញុំរស់"), SpeakingTime().of("ខ្ញុំ\u200Bរស់"))
    }

    /** Plays [quiet] pieces of 40 ms with [backlogMs] waiting at first; returns which ones were skipped. */
    private fun skipped(backlogMs: Long, quiet: List<Boolean>): List<Boolean> {
        val skipper = PauseSkipper()
        var backlog = backlogMs
        return quiet.map { q -> skipper.skip(backlog, 40, q).also { if (it) backlog -= 40 } }
    }

    @Test
    fun skipsSpeechFromOnePauseToAnother() {
        // Half a second of speech, then 200 ms of silence, over and over.
        val sound = List(600) { it % 18 >= 13 }
        assertTrue("nothing is skipped while it keeps up", skipped(11_900, sound).none { it })

        val skips = skipped(13_000, sound)
        val first = skips.indexOf(true)
        val last = skips.lastIndexOf(true)
        assertTrue(first > 0)
        assertTrue("starts in a pause", sound[first] && sound[first - 1])
        assertTrue("ends in a pause", sound[last + 1] && sound[last])
        assertTrue("one jump", skips.subList(first, last + 1).all { it })
        val leftMs = 13_000 - 40L * (last - first + 1)
        assertTrue("$leftMs ms left", leftMs in 2_000..PlaybackPacing.CATCH_UP_TO_MS)
    }

    @Test
    fun skipsSpeechWithoutPausesWhenItMust() {
        val sound = List(600) { false }
        assertTrue(skipped(14_900, sound).none { it })
        val skips = skipped(15_100, sound)
        assertTrue(skips.first())
        assertEquals(15_100 - 1_500, 40L * skips.count { it }, 40)
        assertFalse(skips.last())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun voicesTakeTurns() = runTest {
        val said = mutableListOf<String>()
        var phoneUntil = 0L
        var geminiUntil = 0L
        val turns = TurnTaking(backgroundScope)
        fun phone(text: String, ms: Long) = turns.speak({ currentTime >= geminiUntil }) {
            phoneUntil = maxOf(phoneUntil, currentTime) + ms
            said += "$currentTime phone: $text"
        }
        fun gemini(text: String, ms: Long) = turns.speak({ currentTime >= phoneUntil }) {
            geminiUntil = maxOf(geminiUntil, currentTime) + ms
            said += "$currentTime gemini: $text"
        }
        // One voice may line up as much as it wants, and the other one waits for its end.
        gemini("a", 1_000)
        gemini("b", 1_000)
        phone("c", 500)
        phone("d", 500)
        gemini("e", 1_000)
        assertEquals(listOf("0 gemini: a", "0 gemini: b"), said)
        advanceTimeBy(10_000)
        assertEquals(listOf("2000 phone: c", "2000 phone: d", "3000 gemini: e"), said.drop(2))

        // What waits can be dropped, and later speech isn't held up by it.
        phone("f", 1_000)
        gemini("g", 1_000)
        turns.clear()
        advanceTimeBy(5_000)
        gemini("h", 1_000)
        assertEquals(listOf("10000 phone: f", "15000 gemini: h"), said.drop(5))
    }

    private fun assertEquals(expected: Long, actual: Long, delta: Long) =
        assertTrue("expected about $expected but was $actual", actual in expected - delta..expected + delta)
}
