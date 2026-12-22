package com.livecaption.app

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class LiveBackupTest {

    /**
     * Somebody speaks: one number every 100 ms, and every tenth piece is a pause that ends a
     * sentence. The phone's recognition says what it hears as "11 12 13"; Gemini gets the numbers.
     */
    private class Setup(
        private val test: TestScope,
        var hasModels: Boolean = true,
        worker: CoroutineContext = EmptyCoroutineContext,
    ) : LiveBackup.Listener {
        /** What happened, with the time in milliseconds. */
        val log = mutableListOf<String>()
        val gemini = mutableListOf<Int>()

        /** Sentences of the phone, and when their last word was said. */
        val phone = mutableListOf<List<Int>>()
        val heardAt = mutableListOf<Long>()
        var loads = 0
        var broken = false
        var loadingTakesMs = 1_000L

        /** What sounds like words turns out to be none. */
        var noise = false
        private var spoken = 0
        private var speaker: Job? = null

        private inner class Ears : SpeechToText {
            private val words = mutableListOf<Int>()

            override fun accept(samples: ShortArray, count: Int): Heard? {
                val number = samples[0].toInt()
                if (isPause(number)) return finish()
                words += number
                return Heard.Partial(words.joinToString(" "), VoiceType.UNKNOWN)
            }

            override fun finish(): Heard.Finished? {
                val heard = words.joinToString(" ")
                words.clear()
                return if (heard.isEmpty() || noise) null else Heard.Finished(heard, SpeakerInfo.UNKNOWN)
            }

            override fun close() = Unit
        }

        private val standby = Standby<SpeechToText>(test.backgroundScope) {
            loads++
            delay(loadingTakesMs)
            if (broken) throw IllegalStateException("damaged")
            Ears()
        }

        val backup = LiveBackup(
            test.backgroundScope, { test.currentTime }, { gemini += it[0].toInt() },
            { standby.takeIf { hasModels } }, this, worker,
        )

        var pauses = true
        fun isPause(number: Int) = pauses && number % 10 == 0

        fun startSpeaking() {
            speaker = test.backgroundScope.launch {
                while (true) {
                    delay(100)
                    backup.feed(ShortArray(1_600) { (spoken + 1).toShort() })
                    spoken++
                }
            }
        }

        fun stopSpeaking() = speaker?.cancel()

        val said get() = 1..spoken

        private fun add(event: String) {
            log += "${test.currentTime} $event"
        }

        override fun onPhoneTakesOver(refusal: Exception?) = add(refusal?.let { "phone (${it.message})" } ?: "phone")
        override fun onPhoneIsDone() = add("gemini")
        override fun onNobodyListens(problem: Exception?) = add("nobody (${problem?.message})")
        override fun onHeard(heard: Heard, at: Long) {
            if (heard !is Heard.Finished) return
            phone += heard.text.split(' ').map { it.toInt() }
            heardAt += at
        }
    }

    /** Captions with Gemini connected, which translates everything a second after it was said. */
    private fun TestScope.started(worker: CoroutineContext = EmptyCoroutineContext, change: Setup.() -> Unit = {}): Setup {
        val setup = Setup(this, worker = worker).apply(change)
        setup.backup.geminiReady()
        setup.startSpeaking()
        return setup
    }

    @Test
    fun geminiGetsEverythingWhileItIsConnected() = runTest {
        val s = started()
        advanceTimeBy(20_050)
        s.backup.geminiReady() // It changes to a new connection once in a while.
        advanceTimeBy(1_000)
        assertEquals(s.said.toList(), s.gemini)
        assertEquals(emptyList<String>(), s.log)
        assertEquals(0, s.loads)
    }

    @Test
    fun thePhoneAlsoTranslatesWhatWasSaidWhileTheConnectionWasDying() = runTest {
        val s = started()
        advanceTimeBy(20_050)
        s.backup.geminiTranslated()
        advanceTimeBy(7_000) // Nothing more comes, until a ping is missing.
        s.backup.geminiLost()
        advanceTimeBy(10_000)
        assertEquals(listOf("29050 phone"), s.log)
        // From three seconds before Gemini's last words on.
        assertEquals((171..369).filterNot(s::isPause), s.phone.flatten())
        assertEquals("the time it was said at", 18_000L, s.heardAt.first())
        assertEquals("up to date", currentTime / 1_000, s.heardAt.last() / 1_000)
    }

    @Test
    fun aConnectionThatIsBackSoonOnlyGetsTheSoundLate() = runTest {
        val s = started()
        advanceTimeBy(20_050)
        s.backup.geminiTranslated()
        s.backup.geminiLost()
        advanceTimeBy(1_500)
        assertEquals(200, s.gemini.last())
        s.backup.geminiReady()
        advanceTimeBy(5_000)
        assertEquals(emptyList<String>(), s.log)
        assertEquals(0, s.loads)
        // It gets the last three seconds again: they weren't translated yet.
        assertEquals((1..200) + (171..s.said.last), s.gemini)
    }

    @Test
    fun nobodyWaitsAfterARefusal() = runTest {
        val s = started()
        advanceTimeBy(20_050)
        s.backup.geminiTranslated()
        s.backup.geminiLost()
        advanceTimeBy(500)
        s.backup.geminiLost(refusal = IllegalStateException("no quota left"))
        assertEquals(listOf("20550 phone (no quota left)"), s.log)
        advanceTimeBy(10_000)
        assertEquals("it doesn't take over twice", 1, s.log.size)
        assertEquals((171..300).filterNot(s::isPause), s.phone.flatten())
    }

    @Test
    fun geminiContinuesAfterTheSentence() = runTest {
        val s = started()
        s.backup.geminiLost()
        advanceTimeBy(20_350)
        s.backup.geminiReady() // "201 202 203"
        advanceTimeBy(400)
        assertEquals(1, s.log.size)
        advanceTimeBy(4_000)
        assertEquals(listOf("2000 phone", "21000 gemini"), s.log)
        assertEquals((1..210).filterNot(s::isPause), s.phone.flatten())
        assertEquals((211..s.said.last).toList(), s.gemini)
    }

    @Test
    fun aSentenceWithoutEndIsCut() = runTest {
        val s = started { pauses = false }
        s.backup.geminiLost()
        advanceTimeBy(10_050)
        s.backup.geminiReady()
        advanceTimeBy(6_000)
        assertEquals(listOf("2000 phone", "15100 gemini"), s.log)
        assertEquals((1..150).toList(), s.phone.single())
        assertEquals((151..s.said.last).toList(), s.gemini)
    }

    @Test
    fun geminiGetsAllOfItIfItIsBackBeforeTheModelsAreLoaded() = runTest {
        val s = started()
        advanceTimeBy(10_050)
        s.backup.geminiTranslated()
        s.backup.geminiLost()
        advanceTimeBy(2_500)
        s.backup.geminiReady()
        advanceTimeBy(5_000)
        assertEquals(listOf("12050 phone", "12550 gemini"), s.log)
        assertEquals(emptyList<List<Int>>(), s.phone)
        assertEquals((1..100) + (71..s.said.last), s.gemini)
    }

    @Test
    fun nothingIsLostIfItBreaksAgainWhileGeminiIsCatchingUp() = runTest {
        val s = started()
        advanceTimeBy(20_050)
        s.backup.geminiTranslated()
        advanceTimeBy(7_000) // A dead connection, noticed late.
        s.backup.geminiLost()
        advanceTimeBy(1_000)
        s.backup.geminiReady() // It gets 11 seconds of sound at once…
        advanceTimeBy(1_000)
        s.backup.geminiTranslated() // …and begins with the oldest.
        s.backup.geminiLost()
        advanceTimeBy(10_000)
        assertEquals((171..389).filterNot(s::isPause), s.phone.flatten())
    }

    @Test
    fun whatWasSentAfterTheReturnIsNotLostWhenItBreaksAgain() = runTest {
        val s = started()
        s.backup.geminiLost()
        advanceTimeBy(20_050)
        s.backup.geminiReady()
        advanceTimeBy(3_000) // Gemini hasn't translated anything yet.
        s.backup.geminiLost()
        advanceTimeBy(5_000)
        assertEquals((1..s.said.last).filterNot(s::isPause), s.phone.flatten() + (s.phone.flatten().last() + 1..s.said.last).filterNot(s::isPause))
        assertEquals("the models were still loaded", 1, s.loads)
    }

    @Test
    fun captionsCanStartWithoutGemini() = runTest {
        val s = Setup(this)
        s.backup.geminiLost(patienceMs = 0)
        s.startSpeaking()
        advanceTimeBy(5_050)
        assertEquals("0 phone", s.log.single())
        assertEquals((1..50).filterNot(s::isPause), s.phone.flatten())
    }

    /** The phone needs this long for 100 ms of sound. */
    private fun TestScope.worker(ms: Long) = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            backgroundScope.launch { delay(ms).also { block.run() } }
        }
    }

    @Test
    fun geminiWaitsUntilThePhoneHasCaughtUp() = runTest {
        val s = started(worker(20)) { loadingTakesMs = 20_000 }
        s.backup.geminiLost()
        advanceTimeBy(22_100)
        s.backup.geminiReady() // The phone has only just begun, 22 seconds late: too much for Gemini.
        advanceTimeBy(3_000)
        assertEquals("gemini", s.log.last().substringAfter(' '))
        assertEquals(s.said.filterNot(s::isPause), (s.phone.flatten() + s.gemini).filterNot(s::isPause))
    }

    @Test
    fun aPhoneThatIsTooSlowSkipsALotAtOnce() = runTest {
        val s = started(worker(150))
        s.backup.geminiLost()
        advanceTimeBy(300_000)
        // Numbers are missing in one or two places only; the pauses between sentences aren't heard as numbers.
        val gaps = s.phone.flatten().zipWithNext().filter { (a, b) -> b - a > 2 }
        assertTrue("$gaps", gaps.size in 1..2)
        assertTrue("$gaps", gaps.all { (a, b) -> b - a in 350..450 })
    }

    @Test
    fun aPauseFinishesTheSentence() = runTest {
        val s = started()
        s.backup.geminiLost()
        advanceTimeBy(5_450)
        s.stopSpeaking()
        s.backup.pause()
        advanceTimeBy(100)
        assertEquals(listOf(51, 52, 53, 54), s.phone.last())

        // Gemini has nothing left to do either: what it got before the pause isn't translated twice.
        s.backup.geminiReady()
        s.startSpeaking()
        advanceTimeBy(1_000)
        s.stopSpeaking()
        s.backup.pause()
        s.backup.geminiLost()
        val before = s.phone.size
        advanceTimeBy(10_000)
        assertEquals(before, s.phone.size)
    }

    @Test
    fun aPauseEndsNoiseAsWell() = runTest {
        val s = started { noise = true }
        s.backup.geminiLost()
        advanceTimeBy(5_450)
        s.stopSpeaking()
        s.backup.pause()
        s.backup.geminiReady()
        advanceTimeBy(100)
        assertEquals(listOf("2000 phone", "5450 gemini"), s.log)
    }

    @Test
    fun withoutModelsGeminiGetsTheLastSeconds() = runTest {
        val s = started { hasModels = false }
        s.backup.geminiLost()
        repeat(10) {
            advanceTimeBy(3_000)
            s.backup.geminiLost() // Every time a new connection fails.
        }
        assertEquals("2000 nobody (null)", s.log.first())
        s.backup.geminiReady()
        advanceTimeBy(100)
        assertTrue("${s.gemini.size} pieces", s.gemini.size in 50..53)
        assertEquals(s.said.last, s.gemini.last())
    }

    @Test
    fun brokenModelsAreReported() = runTest {
        val s = started { broken = true }
        s.backup.geminiLost()
        advanceTimeBy(10_000)
        assertEquals(listOf("2000 phone", "3000 nobody (damaged)"), s.log)
        s.backup.geminiReady()
        advanceTimeBy(1_000)
        assertTrue(s.gemini.size in 55..65)
    }

    @Test
    fun theLanguageHeardMostLatelyCounts() {
        val language = SpokenLanguage()
        assertNull(language.tag)
        language.heard("en-US", "Hello everyone and welcome back.")
        language.heard("de", "So")
        assertEquals("en", language.tag)
        repeat(12) { language.heard("cmn-Hans-CN", "大家好") }
        assertEquals("zh", language.tag)
    }
}
