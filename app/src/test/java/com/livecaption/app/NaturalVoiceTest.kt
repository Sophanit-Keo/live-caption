package com.livecaption.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class NaturalVoiceTest {

    /** Everything that happens, with the time in milliseconds. */
    private class Log(private val scope: TestScope) {
        val events = mutableListOf<String>()
        fun add(event: String) = events.add("${scope.currentTime} $event").let {}
        fun matching(word: String) = events.filter { word in it }
    }

    /** A loudspeaker that plays at normal speed. */
    private class FakePlayer(private val scope: TestScope, private val log: Log) : AudioSink {
        private var endsAt = 0L
        override fun enqueue(pcm: ByteArray) {
            if (backlogMs() == 0L) log.add("plays")
            endsAt = maxOf(endsAt, scope.currentTime) + pcm.size / 48
        }

        override fun flush() {
            endsAt = 0
            log.add("flush")
        }

        override fun backlogMs() = (endsAt - scope.currentTime).coerceAtLeast(0)
        override fun setSpeed(speed: Float) = log.add("speed %.2f".format(speed))
    }

    /** The phone's voice; every sentence takes two seconds. */
    private class FakePhone(private val scope: TestScope, private val log: Log) : TranslationVoice {
        private var until = 0L
        override val isSpeaking get() = scope.currentTime < until
        override fun speak(text: String, voice: VoiceType, hurry: Float) {
            until = scope.currentTime + 2_000
            log.add("phone: $text")
        }

        override fun stop() {
            until = 0
        }

        override fun close() = Unit
    }

    /** Sentences of [ms] milliseconds, sent in pieces of half a second after [latency]. */
    private fun speech(log: Log, ms: Int = 3_000, latency: Long = 600) = SpeechSource { text, voice, onAudio ->
        log.add("asks: $text ($voice)")
        delay(latency)
        repeat(ms / 500) { onAudio(ByteArray(500 * 48)) }
    }

    private fun TestScope.voice(
        log: Log,
        source: SpeechSource,
        online: () -> Boolean = { true },
        onUnavailable: (Exception) -> Unit = {},
    ): NaturalVoice {
        val phone = FakePhone(this, log)
        return NaturalVoice(backgroundScope, source, FakePlayer(this, log), { currentTime }, { phone }, online, onUnavailable)
    }

    @Test
    fun sentencesFollowEachOtherWithoutAGap() = runTest {
        val log = Log(this)
        val voice = voice(log, speech(log))
        voice.speak("one", VoiceType.MAN)
        voice.speak("two", VoiceType.WOMAN)
        voice.speak("three")
        advanceTimeBy(20_000)
        // "two" is asked for right away, and "three" once "two" has its turn.
        assertEquals(listOf("0 asks: one (Charon)", "0 asks: two (Kore)", "3480 asks: three (Kore)"), log.matching("asks"))
        // The player never runs empty in between, so it starts only once.
        assertEquals(listOf("600 plays"), log.matching("plays"))
        assertEquals(emptyList<String>(), log.matching("phone"))
        // Faster while others are waiting.
        val speeds = log.matching("speed").map { it.substringAfter("speed ").toFloat() }
        assertEquals(3, speeds.size)
        assertTrue("$speeds", speeds[0] > speeds[1] && speeds[1] > speeds[2] && speeds[2] == 1f)
    }

    @Test
    fun waitingSentencesAreNotSkippedTooEarly() = runTest {
        val log = Log(this)
        val voice = voice(log, speech(log, ms = 1_000))
        advanceTimeBy(5_000)
        val sentences = listOf("first", "second", "third", "fourth", "fifth")
        sentences.forEach { voice.speak(it) }
        advanceTimeBy(20_000)
        assertEquals(sentences, log.matching("asks").map { it.substringAfter(": ").substringBefore(" (") })
    }

    @Test
    fun phoneTakesOverWhileGeminiRefuses() = runTest {
        val log = Log(this)
        val problems = mutableListOf<String?>()
        var limited = true
        val working = speech(log)
        val voice = voice(
            log,
            { text, name, onAudio ->
                if (limited) {
                    log.add("asks: $text")
                    throw RateLimitedException(20_000, "Quota")
                }
                working.speak(text, name, onAudio)
            },
            onUnavailable = { problems += it.message },
        )
        voice.speak("one")
        voice.speak("two")
        advanceTimeBy(10_000)
        // "two" was asked for too, before the first answer came; the phone says both, one after the other.
        assertEquals(listOf("phone: one", "phone: two"), log.matching("phone").map { it.substringAfter(' ') })
        assertEquals(listOf("0 phone: one", "2000 phone: two"), log.matching("phone"))
        assertEquals(listOf<String?>("Quota"), problems)

        // For a while Gemini isn't asked at all, and longer after every refusal.
        val asked = log.matching("asks").size
        voice.speak("three")
        advanceTimeBy(40_000)
        assertEquals(asked, log.matching("asks").size)
        assertEquals(3, log.matching("phone").size)
        limited = false
        advanceTimeBy(100_000)
        voice.speak("four")
        advanceTimeBy(5_000)
        assertEquals(asked + 1, log.matching("asks").size)
        assertEquals(3, log.matching("phone").size)
        assertEquals(1, problems.size)
    }

    @Test
    fun phoneSpeaksWhatTakesGeminiTooLong() = runTest {
        val log = Log(this)
        var hangs = true
        val working = speech(log)
        val voice = voice(log, { text, name, onAudio ->
            if (hangs) CompletableDeferred<Unit>().await()
            working.speak(text, name, onAudio)
        })
        voice.speak("one")
        advanceTimeBy(5_000)
        assertEquals(listOf("4000 phone: one"), log.matching("phone"))
        hangs = false
        advanceTimeBy(6_000)
        voice.speak("two")
        advanceTimeBy(6_000)
        assertEquals(1, log.matching("asks: two").size)
        assertEquals(1, log.matching("phone").size)
    }

    @Test
    fun withoutInternetThePhoneSpeaksAtOnce() = runTest {
        val log = Log(this)
        var online = false
        val voice = voice(log, speech(log), online = { online })
        voice.speak("one")
        runCurrent()
        assertEquals(listOf("0 phone: one"), log.events)
        advanceTimeBy(5_000)
        // Gemini speaks again from the first sentence after the connection is back.
        online = true
        voice.speak("two")
        advanceTimeBy(5_000)
        assertEquals(1, log.matching("asks: two").size)
        assertEquals(1, log.matching("phone").size)
    }

    @Test
    fun speechThatStopsInTheMiddleDoesNotBlockTheNextSentence() = runTest {
        val log = Log(this)
        val working = speech(log)
        val voice = voice(log, { text, name, onAudio ->
            if (text == "one") {
                onAudio(ByteArray(48_000))
                CompletableDeferred<Unit>().await()
            }
            working.speak(text, name, onAudio)
        })
        voice.speak("one")
        voice.speak("two")
        advanceTimeBy(8_000)
        assertEquals(listOf("0 plays", "4000 plays"), log.matching("plays"))
    }

    @Test
    fun onlyTheSentenceGeminiCantSpeakGoesToThePhone() = runTest {
        val log = Log(this)
        val working = speech(log)
        val voice = voice(log, { text, name, onAudio ->
            if (text == "two") throw GeminiException(200, "Gemini returned no speech")
            working.speak(text, name, onAudio)
        })
        listOf("one", "two", "three").forEach { voice.speak(it) }
        advanceTimeBy(20_000)
        // The phone waits until the first sentence is over, and Gemini until the phone is done.
        assertEquals(listOf("600 plays", "3600 phone: two", "5600 plays"), log.events.filter { "plays" in it || "phone" in it })
    }

    @Test
    fun stopSilencesEverythingAndLaterSentencesAreSpoken() = runTest {
        val log = Log(this)
        val voice = voice(log, speech(log))
        listOf("one", "two", "three").forEach { voice.speak(it) }
        advanceTimeBy(1_000)
        voice.stop()
        advanceTimeBy(20_000)
        assertEquals(2, log.matching("asks").size)
        assertEquals(1, log.matching("flush").size)
        voice.speak("later")
        advanceTimeBy(5_000)
        assertEquals(1, log.matching("asks: later").size)
        assertEquals(2, log.matching("plays").size)
        voice.close()
        voice.speak("closed")
        runCurrent()
        assertEquals(0, log.matching("closed").size)
    }

    @Test
    fun voiceFollowsTheChoiceOrTheSpeaker() {
        assertEquals("Charon", VoiceChoice.AUTO.presetFor(VoiceType.MAN))
        assertEquals("Kore", VoiceChoice.AUTO.presetFor(VoiceType.WOMAN))
        assertEquals("Leda", VoiceChoice.AUTO.presetFor(VoiceType.CHILD))
        assertEquals("Kore", VoiceChoice.AUTO.presetFor(VoiceType.UNKNOWN))
        for (speaker in VoiceType.entries) {
            assertEquals("Kore", VoiceChoice.WOMAN.presetFor(speaker))
            assertEquals("Charon", VoiceChoice.MAN.presetFor(speaker))
        }
        // Gemini Live imitates the speaker by itself.
        assertNull(VoiceChoice.AUTO.livePreset)
        assertEquals("Charon", VoiceChoice.MAN.livePreset)
        assertEquals(VoiceChoice.AUTO, VoiceChoice.fromName("unknown"))
    }

    // region Google's service

    private fun event(pcm: ByteArray) =
        """data: {"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/l16;rate=24000;channels=1","data":"${
            Base64.getEncoder().encodeToString(pcm)
        }"}}]}}]}""" + "\r\n\r\n"

    private fun withServer(block: suspend (MockWebServer, GeminiSpeech) -> Unit) {
        val server = MockWebServer().apply { start() }
        try {
            runBlocking { block(server, GeminiSpeech("key", server.url("/").toString().trimEnd('/'))) }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun speechArrivesPieceByPiece() = withServer { server, speech ->
        val pieces = listOf(ByteArray(960) { it.toByte() }, ByteArray(480) { (it * 3).toByte() })
        val end = """data: {"candidates":[{"finishReason":"STOP"}],"usageMetadata":{"totalTokenCount":9}}""" + "\r\n\r\n"
        val first = event(pieces[0])
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(first + event(pieces[1]) + end)
                .throttleBody(first.length.toLong(), 400, TimeUnit.MILLISECONDS),
        )
        val received = mutableListOf<Pair<Long, ByteArray>>()
        speech.speak("សួស្តី", "Kore") { received += System.nanoTime() / 1_000_000 to it }

        assertEquals(2, received.size)
        for (i in 0..1) assertArrayEquals(pieces[i], received[i].second)
        assertTrue("the first piece doesn't wait for the rest", received[1].first - received[0].first >= 250)

        val request = server.takeRequest()
        assertEquals("/v1beta/models/gemini-3.8-flash-lite-tts:streamGenerateContent?alt=sse", request.path)
        assertEquals("key", request.getHeader("x-goog-api-key"))
        val body = JSONObject(request.body.readUtf8())
        val content = body.getJSONArray("contents").getJSONObject(0)
        assertEquals("សួស្តី", content.getJSONArray("parts").getJSONObject(0).getString("text"))
        val config = body.getJSONObject("generationConfig")
        assertEquals("AUDIO", config.getJSONArray("responseModalities").getString(0))
        assertEquals("Kore", config.getJSONObject("speechConfig").getJSONObject("voiceConfig").getString("voice"))
    }

    @Test
    fun refusalsAndEmptyAnswersAreReported() = withServer { server, speech ->
        suspend fun problem(response: MockResponse): IOException {
            server.enqueue(response)
            try {
                speech.speak("hello", "Kore") { fail("no audio expected") }
            } catch (e: IOException) {
                return e
            }
            throw AssertionError("no error")
        }
        val limit = problem(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"Quota","details":[{"retryDelay":"7s"}]}}"""))
        assertEquals(7_000L, (limit as RateLimitedException).retryAfterMs)
        val refused = problem(MockResponse().setResponseCode(403).setBody("""{"error":{"message":"Not allowed"}}"""))
        assertEquals("Not allowed", refused.message)
        val empty = problem(MockResponse().setBody("""data: {"candidates":[{"finishReason":"OTHER"}]}""" + "\n\n"))
        assertEquals(200, (empty as GeminiException).code)
    }

    // endregion
}
