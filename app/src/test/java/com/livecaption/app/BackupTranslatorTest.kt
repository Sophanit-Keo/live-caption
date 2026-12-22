package com.livecaption.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

private val WORKING = Connection(Connection.State.WORKING, network = 1)
private val UNSURE = Connection(Connection.State.UNSURE, network = 1)
private val NONE = Connection.NONE

@OptIn(ExperimentalCoroutinesApi::class)
class BackupTranslatorTest {

    /** Everything around a [BackupTranslator]; Gemini turns "x" into "G(x)" and the phone into "P(x)". */
    private class Setup(private val test: TestScope, state: Connection = WORKING) : BackupTranslator.Listener {
        val connection = MutableStateFlow(state)

        /** Requests to Gemini and who translates, with the time in milliseconds. */
        val log = mutableListOf<String>()
        val problems = mutableListOf<Exception>()

        /** How Gemini behaves. */
        var latencyMs = 500L
        val failures = ArrayDeque<Exception>()
        var hangs = false
        var refusesKey = false

        /** How the phone behaves. */
        var loads = 0
        var closes = 0
        var broken = false

        private fun add(event: String) {
            log += "${test.currentTime} $event"
        }

        private suspend fun <T> answer(result: T): T {
            if (hangs) {
                delay(10_000)
                throw SocketTimeoutException("timeout")
            }
            delay(latencyMs)
            if (refusesKey) throw GeminiException(400, "API key not valid")
            failures.removeFirstOrNull()?.let { throw it }
            return result
        }

        private val gemini = object : TextTranslator {
            override val partialIntervalMs = 6_000L
            override val minPartialWords = 10
            override val mergesSentences = true
            override suspend fun prepare(onStatus: (String) -> Unit) {
                add("checks")
                answer(Unit)
            }

            override suspend fun translate(text: String, context: List<TranslatedLine>, voice: VoiceType, draft: Boolean): String {
                add("asks: $text")
                return answer("G($text)")
            }

            override fun close() = Unit
        }

        private fun phoneModel() = object : TextTranslator {
            override val partialIntervalMs = 0L
            override suspend fun prepare(onStatus: (String) -> Unit) {
                loads++
                onStatus("loading")
                delay(1_000)
                if (broken) throw IllegalStateException("model file is damaged")
            }

            override suspend fun translate(text: String, context: List<TranslatedLine>, voice: VoiceType, draft: Boolean): String {
                delay(200)
                return "P($text)"
            }

            override fun close() {
                closes++
            }
        }

        val translator = BackupTranslator(
            test.backgroundScope, gemini, PhoneTranslator(test.backgroundScope, ::phoneModel), connection, { test.currentTime }, this,
        )

        override fun onPhoneTakesOver(refusal: Exception?) = add(
            when (refusal) {
                null -> "phone"
                is RateLimitedException -> "phone (limit)"
                else -> "phone (${refusal.message})"
            },
        )

        override fun onPhoneIsDone() = add("gemini")

        override fun onProblem(e: Exception) {
            problems += e
        }

        /** Translates [text] and gives the result with the time it took. */
        suspend fun translate(text: String): String {
            val start = test.currentTime
            return translator.translate(text) + " in ${test.currentTime - start}"
        }

        fun start(text: String): Deferred<String> = test.backgroundScope.async { translate(text) }

        val asked get() = log.filter { "asks" in it }
    }

    private suspend fun TestScope.started(state: Connection = WORKING, change: Setup.() -> Unit = {}): Setup {
        val setup = Setup(this, state).apply(change)
        setup.translator.prepare {}
        setup.log.clear()
        return setup
    }

    @Test
    fun geminiTranslatesWhileItCanAndTheModelsStayUnloaded() = runTest {
        val s = started()
        assertEquals("G(One.) in 500", s.translate("One."))
        assertEquals(6_000L, s.translator.partialIntervalMs)
        assertTrue(s.translator.mergesSentences)
        assertEquals(0, s.loads)
    }

    @Test
    fun thePhoneTakesOverWhenTheConnectionIsLost() = runTest {
        val s = started()
        s.connection.value = NONE
        advanceTimeBy(3_100) // Two seconds to come back, one to load the models.
        assertEquals("P(One.) in 200", s.translate("One."))
        assertEquals("P(Two.) P(Three.) in 400", s.translate("Two. Three.")) // One after the other.
        assertEquals(listOf("${2_000 + 500} phone"), s.log)
        assertEquals(0L, s.translator.partialIntervalMs)
        assertFalse(s.translator.mergesSentences)
        assertEquals("P(So f) in 200", s.translator.translate("So f", draft = true) + " in 200")
        assertEquals(emptyList<Exception>(), s.problems)
    }

    @Test
    fun geminiTranslatesAgainAsSoonAsTheConnectionIsBack() = runTest {
        val s = started()
        s.connection.value = NONE
        advanceTimeBy(10_000)
        s.translate("One.")
        s.log.clear()
        s.connection.value = UNSURE
        advanceTimeBy(1_000)
        s.connection.value = WORKING
        advanceTimeBy(1_100) // Checked at once, without waiting for a sentence.
        assertEquals(listOf("checks", "gemini"), s.log.map { it.substringAfter(' ') })
        assertEquals("G(Two.) in 500", s.translate("Two."))

        // The models are kept for the next time, but not forever.
        assertEquals(0, s.closes)
        advanceTimeBy(5 * 60_000)
        assertEquals(1, s.closes)
        assertEquals(1, s.loads)
    }

    @Test
    fun aShortGapIsNoReasonToLoadTheModels() = runTest {
        val s = started()
        val sentence = s.start("One.")
        advanceTimeBy(100)
        s.connection.value = NONE
        advanceTimeBy(1_500)
        s.connection.value = UNSURE
        assertEquals("G(One.)", sentence.await().substringBefore(" in"))
        assertTrue("took ${currentTime - 500}", currentTime - 500 < 2_500)
        assertEquals(0, s.loads)
        assertEquals(2, s.asked.size)
    }

    @Test
    fun aCutConnectionIsTriedOnceMoreAtOnce() = runTest {
        val s = started()
        s.failures += IOException("Software caused connection abort")
        assertEquals("G(One.) in 1250", s.translate("One."))
        assertEquals(0, s.loads)
        s.failures += List(2) { IOException("Software caused connection abort") }
        assertEquals("P(Two.)", s.translate("Two.").substringBefore(" in"))
    }

    @Test
    fun switchingToMobileDataOnlyRepeatsTheQuestion() = runTest {
        val s = started()
        s.hangs = true // The Wi-Fi is out of reach: no answer will come.
        val sentence = s.start("One.")
        advanceTimeBy(800)
        s.hangs = false
        s.connection.value = Connection(Connection.State.WORKING, network = 2)
        assertEquals("G(One.) in 1300", sentence.await())
        assertEquals(0, s.loads)
    }

    @Test
    fun nobodyWaitsLongForAConnectionThatIsDead() = runTest {
        // Android still reports a working connection, but nothing gets through.
        val s = started { }
        s.hangs = true
        assertEquals("P(One.) in 5200", s.translate("One.")) // 4 s for Gemini, then loading and translating.
        repeat(300) { s.translate("Sentence $it.").let { answer -> assertTrue(answer, answer.endsWith("in 200")) } }
        // One request at a time, with longer and longer pauses.
        val gaps = s.asked.map { it.substringBefore(' ').toLong() }.zipWithNext { a, b -> b - a }
        assertEquals(listOf(15_000L, 20_000L, 30_000L), gaps.map { it / 1_000 * 1_000 })
        s.hangs = false
        advanceTimeBy(60_000)
        assertEquals("P(Back.) in 200", s.translate("Back."))
        advanceTimeBy(400)
        assertEquals("G(Again.) in 500", s.translate("Again."))
        assertEquals(listOf("phone", "gemini"), s.log.map { it.substringAfter(' ') }.filterNot { "asks" in it })
    }

    @Test
    fun aSlowAnswerIsUsedIfItComesFirst() = runTest {
        val s = started()
        s.latencyMs = 4_600
        assertEquals("G(One.) in 4600", s.translate("One.")) // The phone was still loading.
        assertEquals("P(Two.) in ${1_000 - 600 + 200}", s.translate("Two."))
        assertEquals("answers this slow don't count as a connection", listOf("phone"), s.log.map { it.substringAfter(' ') }.filterNot { "asks" in it })
    }

    @Test
    fun aSentenceThatWaitsForTheModelsStillGetsGeminiFirst() = runTest {
        val s = started()
        s.connection.value = NONE
        val sentence = s.start("One.")
        advanceTimeBy(2_300) // The phone has just begun to load.
        s.latencyMs = 100
        s.connection.value = UNSURE
        assertEquals("G(One.)", sentence.await().substringBefore(" in"))
        assertTrue(currentTime < 500 + 3_000)
    }

    @Test
    fun aLongLimitIsBridgedAndAShortOneIsWaitedFor() = runTest {
        val s = started()
        s.failures += RateLimitedException(3_000, "slow down")
        try {
            s.translate("One.")
            fail()
        } catch (e: RateLimitedException) {
            assertEquals(3_000, e.retryAfterMs)
        }
        assertNull("no drafts for a while", s.translator.partialIntervalMs)

        s.failures += RateLimitedException(30_000, "slow down")
        assertEquals("P(Two.)", s.translate("Two.").substringBefore(" in"))
        assertEquals(0L, s.translator.partialIntervalMs)
        repeat(20) { s.translate("Sentence $it.") }
        assertEquals(2, s.asked.size)
        advanceTimeBy(30_000)
        s.translate("Three.")
        advanceTimeBy(500)
        assertEquals("G(Four.) in 500", s.translate("Four."))
        assertEquals(listOf("phone (limit)", "gemini"), s.log.map { it.substringAfter(' ') }.filterNot { "asks" in it })
    }

    @Test
    fun aRefusedKeyIsReportedOnceAndThePhoneGoesOn() = runTest {
        val s = started()
        s.refusesKey = true
        assertEquals("P(One.)", s.translate("One.").substringBefore(" in"))
        repeat(20) {
            s.translate("Sentence $it.")
            advanceTimeBy(10_000)
        }
        assertEquals(listOf("phone (API key not valid)"), s.log.map { it.substringAfter(' ') }.filterNot { "asks" in it })
        assertEquals(emptyList<Exception>(), s.problems)
        assertTrue("${s.asked.size} requests", s.asked.size in 3..5)
    }

    @Test
    fun aBlockedSentenceIsTranslatedByThePhoneAlone() = runTest {
        val s = started()
        s.failures += GeminiException(200, "Gemini blocked this text")
        assertEquals("P(One.)", s.translate("One.").substringBefore(" in"))
        assertEquals("G(Two.) in 500", s.translate("Two."))
        assertEquals(2, s.asked.size)
        assertEquals("nobody took over", 2, s.log.size)
        advanceTimeBy(6 * 60_000)
        assertEquals("the models were only needed once", 1, s.closes)
    }

    @Test
    fun withoutUsableModelsItIsJustGemini() = runTest {
        val s = started { broken = true }
        s.connection.value = NONE
        val sentence = backgroundScope.async { runCatching { s.translate("One.") } }
        advanceTimeBy(4_000)
        assertTrue(sentence.isCompleted)
        assertEquals("No internet connection", sentence.await().exceptionOrNull()!!.message)
        assertEquals(listOf("model file is damaged"), s.problems.map { it.message })
        assertEquals(6_000L, s.translator.partialIntervalMs)
        s.connection.value = WORKING
        assertEquals("G(Two.) in 500", s.translate("Two."))
        assertEquals(1, s.loads)
        assertEquals(1, s.closes)
    }

    @Test
    fun captionsStartWithoutInternet() = runTest {
        val s = Setup(this, NONE)
        val statuses = mutableListOf<String>()
        s.translator.prepare { statuses += it }
        assertEquals(listOf("loading"), statuses)
        assertEquals("P(One.) in 200", s.translate("One."))
        assertEquals(listOf("0 phone"), s.log)

        // Only now the key can be checked, and a wrong one doesn't stop the captions.
        s.refusesKey = true
        s.connection.value = WORKING
        advanceTimeBy(2_000)
        assertEquals(listOf("API key not valid"), s.problems.map { it.message })
        assertEquals("P(Two.) in 200", s.translate("Two."))
    }

    @Test
    fun captionsDontStartWithAWrongKeyOrWithoutAnyTranslator() = runTest {
        suspend fun Setup.problem() = try {
            translator.prepare {}
            null
        } catch (e: IOException) {
            e.message
        }
        assertEquals("API key not valid", Setup(this).apply { refusesKey = true }.problem())
        assertEquals("No internet connection", Setup(this, NONE).apply { broken = true }.problem())
    }

    @Test
    fun captionsGoOnThroughAnOutage() = runTest {
        val s = started()
        val finals = mutableListOf<TranslatedLine>()
        val drafts = mutableListOf<String>()
        val lost = mutableListOf<String>()
        val pipeline = TranslationPipeline(
            backgroundScope, s.translator, { currentTime },
            object : TranslationPipeline.Listener {
                override fun onPartialTranslation(text: String) {
                    drafts += text
                }

                override fun onFinalTranslation(line: TranslatedLine) {
                    finals += line
                }

                override fun onUntranslated(text: String) {
                    lost += text
                }
            },
        )
        // A sentence every two seconds; no connection from the third to the tenth minute.
        backgroundScope.launch {
            delay(3 * 60_000L + 700)
            s.connection.value = NONE
            delay(7 * 60_000L)
            s.connection.value = WORKING
        }
        repeat(15 * 30) {
            pipeline.submitPartial("Sentence $it with enough words to be translated early")
            advanceTimeBy(1_000)
            pipeline.submitFinal("Sentence $it.")
            advanceTimeBy(1_000)
        }
        runCurrent()
        assertEquals(emptyList<String>(), lost)
        assertEquals(15 * 30, finals.sumOf { it.parts })
        val byPhone = finals.count { "P(" in it.translation }
        assertTrue("$byPhone by the phone", byPhone in 7 * 30 - 2..7 * 30 + 1)
        assertTrue(drafts.count { "P(" in it } > 180)
    }

    @Test
    fun aModelIsLoadedOnceAndFreedWhenNobodyNeedsIt() = runTest {
        class Model : AutoCloseable {
            var closed = false
            override fun close() {
                closed = true
            }
        }
        val gate = CompletableDeferred<Unit>()
        var loads = 0
        val standby = Standby(backgroundScope, keepMs = 1_000) {
            loads++
            gate.await()
            Model()
        }
        val first = backgroundScope.async { standby.get() }
        val second = backgroundScope.async { standby.get() }
        runCurrent()
        first.cancel() // Somebody else is still waiting.
        gate.complete(Unit)
        val model = second.await()
        assertEquals(1, loads)

        standby.release()
        advanceTimeBy(900)
        assertTrue(model === standby.get()) // Needed again.
        advanceTimeBy(5_000)
        assertFalse(model.closed)
        standby.release()
        advanceTimeBy(1_100)
        assertTrue(model.closed)
        assertFalse(standby.get().closed)
        assertEquals(2, loads)
    }

    @Test
    fun closingWhileLoadingDoesNotStopWhoeverWaits() = runTest {
        val standby = Standby(backgroundScope) {
            delay(1_000)
            AutoCloseable { }
        }
        val waiting = backgroundScope.async { runCatching { standby.get() } }
        advanceTimeBy(500)
        standby.close()
        assertTrue(waiting.await().exceptionOrNull() is IOException)
        assertEquals(500, currentTime)
    }
}
