package com.livecaption.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.asCompletableFuture
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class LiveTranslateTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient()
    private val executor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())

    private fun connection(): FakeGemini = FakeGemini().also {
        server.enqueue(MockResponse().withWebSocketUpgrade(it))
    }

    private val url get() = server.url("/ws").toString().replaceFirst("http", "ws")

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        scope.cancel()
        executor.shutdown()
        server.shutdown()
    }

    /** Records session callbacks as strings for easy assertions. */
    private class Events : LiveTranslateSession.Listener {
        val log = LinkedBlockingQueue<String>()
        val audio = LinkedBlockingQueue<ByteArray>()
        override fun onReady(session: LiveTranslateSession) {
            log.add("ready")
        }

        override fun onInputTranscript(session: LiveTranslateSession, text: String, interim: Boolean, language: String?) {
            log.add((if (interim) "interim" else "input") + (language?.let { "($it)" } ?: "") + ":$text")
        }

        override fun onOutputTranscript(session: LiveTranslateSession, text: String) {
            log.add("output:$text")
        }

        override fun onAudio(session: LiveTranslateSession, pcm: ByteArray, sampleRate: Int) {
            audio.add(pcm)
            log.add("audio@$sampleRate")
        }

        override fun onTurnComplete(session: LiveTranslateSession) {
            log.add("turn")
        }

        override fun onInterrupted(session: LiveTranslateSession) {
            log.add("interrupted")
        }

        override fun onGoAway(session: LiveTranslateSession, timeLeftMs: Long) {
            log.add("goaway:$timeLeftMs")
        }

        override fun onClosed(session: LiveTranslateSession, error: String?, wasReady: Boolean) {
            log.add("closed:$wasReady:$error")
        }

        fun next(): String = log.poll(5, TimeUnit.SECONDS) ?: error("No event")
    }

    @Test
    fun speaksTheDocumentedProtocol() {
        val gemini = connection()
        val events = Events()
        val session = LiveTranslateSession(client, url, "km", events)
        session.start()

        val setup = gemini.next().getJSONObject("setup")
        assertEquals("models/gemini-4-live-translate", setup.getString("model"))
        assertTrue(setup.has("inputAudioTranscription"))
        assertEquals("{}", setup.getJSONObject("outputAudioTranscription").toString())
        val config = setup.getJSONObject("generationConfig")
        assertFalse(config.has("speechConfig")) // Imitates each speaker's voice.
        assertEquals("AUDIO", config.getJSONArray("responseModalities").getString(0))
        val translation = config.getJSONObject("translationConfig")
        assertEquals("km", translation.getString("targetLanguageCode"))
        assertFalse(translation.getBoolean("echoTargetLanguage"))

        // Audio sent before setup completes is held back, then delivered in order.
        val pcm = ByteArray(3200) { it.toByte() }
        session.sendAudio(pcm)
        assertEquals(null, gemini.received.poll(300, TimeUnit.MILLISECONDS))
        gemini.send("""{"setupComplete":{}}""")
        assertEquals("ready", events.next())
        val audio = gemini.next().getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        assertArrayEquals(pcm, Base64.getDecoder().decode(audio.getString("data")))

        val voice = ByteArray(480) { (it * 7).toByte() }
        gemini.send(
            """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000",
            "data":"${Base64.getEncoder().encodeToString(voice)}"}}]}}}""",
        )
        assertEquals("audio@24000", events.next())
        assertArrayEquals(voice, events.audio.poll(5, TimeUnit.SECONDS))

        gemini.send("""{"serverContent":{"interimInputTranscription":{"text":"Hello wor"}}}""")
        assertEquals("interim:Hello wor", events.next())
        gemini.send("""{"serverContent":{"inputTranscription":{"text":"Hello world","languageCode":"en"}}}""")
        assertEquals("input(en):Hello world", events.next())
        gemini.send("""{"serverContent":{"outputTranscription":{"text":"សួស្តីពិភពលោក"}}}""")
        assertEquals("output:សួស្តីពិភពលោក", events.next())
        gemini.send("""{"serverContent":{"interrupted":true}}""")
        assertEquals("interrupted", events.next())
        gemini.send("""{"serverContent":{"turnComplete":true}}""")
        assertEquals("turn", events.next())
        gemini.send("""{"goAway":{"timeLeft":"12.5s"}}""")
        assertEquals("goaway:12500", events.next())

        // Pausing tells Gemini the audio stopped, so it translates what it still holds.
        session.endAudioStream()
        assertTrue(gemini.next().getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))

        session.close()
        assertEquals("closed:true:null", events.next())
    }

    @Test
    fun geminiIsToldThatItWritesDownKhmer() {
        val gemini = connection()
        val khmer = TargetLanguage.byTag("km")!!
        val session = LiveTranslateSession(client, url, khmer.live!!, Events(), transcriptLanguage = khmer.transcriptCode)
        session.start()
        val setup = gemini.next().getJSONObject("setup")
        assertEquals("""{"languageCodes":["km-KH"]}""", setup.getJSONObject("outputAudioTranscription").toString())
        assertEquals("any language can be spoken", "{}", setup.getJSONObject("inputAudioTranscription").toString())
        assertEquals(listOf("km"), TargetLanguage.ALL.filter { it.transcriptCode != null }.map { it.tag })
        session.close()
    }

    @Test
    fun refusedSetupReportsGooglesReason() {
        val gemini = connection()
        val events = Events()
        LiveTranslateSession(client, url, "km", events).start()
        gemini.next() // setup
        gemini.socket!!.close(1008, "API key not valid. Please pass a valid API key.")
        assertEquals("closed:false:API key not valid. Please pass a valid API key.", events.next())
    }

    /** Collects manager events. */
    private class ManagerEvents : LiveTranslator.Events {
        val log = LinkedBlockingQueue<String>()
        override fun onConnected() {
            log.add("connected")
        }

        override fun onReconnecting() {
            log.add("reconnecting")
        }

        override fun onInputTranscript(text: String, interim: Boolean, language: String?) {
            log.add("input:$text")
        }

        override fun onOutputTranscript(text: String) {
            log.add("output:$text")
        }

        override fun onAudio(pcm: ByteArray, sampleRate: Int) {
            log.add("audio")
        }

        override fun onTurnComplete() = Unit
        override fun onInterrupted() = Unit
        override fun onFatal(message: String) {
            log.add("fatal:$message")
        }

        fun next(): String = log.poll(5, TimeUnit.SECONDS) ?: error("No event")
    }

    /** The voice asked for by sessions of [manager], and what they say about the language of the transcript. */
    @Volatile private var voiceName: String? = null
    @Volatile private var transcriptLanguage: String? = null

    private fun manager(
        events: ManagerEvents,
        timing: LiveTranslator.Timing = LiveTranslator.Timing(),
        canWait: Boolean = false,
    ) = LiveTranslator(
        scope,
        { listener, model -> LiveTranslateSession(client, url, "km", listener, null, model, voiceName, transcriptLanguage) },
        events,
        canWait,
        timing,
    )

    /** Runs [block] where the manager wants to be called. */
    private fun onScope(block: () -> Unit) {
        scope.launch { block() }.asCompletableFuture().get(5, TimeUnit.SECONDS)
    }

    /** The model and voice in a setup message. */
    private fun FakeGemini.setup(): Pair<String, String?> {
        val setup = next().getJSONObject("setup")
        val voice = setup.getJSONObject("generationConfig").optJSONObject("speechConfig")
            ?.getJSONObject("voiceConfig")?.getJSONObject("prebuiltVoiceConfig")?.getString("voiceName")
        return setup.getString("model").removePrefix("models/") to voice
    }

    /** The model in a setup message, and whether it was told the language of its transcript. */
    private fun FakeGemini.modelAndHint(): Pair<String, Boolean> {
        val setup = next().getJSONObject("setup")
        return setup.getString("model").removePrefix("models/") to setup.getJSONObject("outputAudioTranscription").has("languageCodes")
    }

    /** A second of Gemini's voice, or of silence with a little noise. */
    private fun FakeGemini.speaks(loud: Boolean = true) {
        val pcm = ByteArray(48_000) { i -> if (i % 2 == 0) (i % 200).toByte() else if (loud && i % 40 == 1) 20 else 0 }
        val data = Base64.getEncoder().encodeToString(pcm)
        send("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$data"}}]}}}""")
    }

    /** Audio that can be told apart by its first byte. */
    private fun chunk(id: Int) = ByteArray(3200).also { it[0] = id.toByte() }

    private fun FakeGemini.nextChunkId(): Int {
        val audio = next().getJSONObject("realtimeInput").getJSONObject("audio")
        return Base64.getDecoder().decode(audio.getString("data"))[0].toInt()
    }

    @Test
    fun firstConnectionRefusedIsFatal() {
        val gemini = connection()
        val events = ManagerEvents()
        manager(events).start()
        gemini.next()
        gemini.socket!!.close(1008, "API key not valid.")
        assertEquals("fatal:API key not valid.", events.next())
    }

    @Test
    fun modelThisKeyCantUseIsReplacedByTheNext() {
        val first = connection()
        val second = connection()
        val events = ManagerEvents()
        voiceName = "Kore"
        val live = manager(events)
        live.start()
        assertEquals("gemini-4-live-translate" to "Kore", first.setup())
        live.sendAudio(chunk(1))
        first.socket!!.close(1008, "models/gemini-4-live-translate is not found for API version v1beta")
        // The older model has no preset voices and would refuse one.
        assertEquals("gemini-3.5-live-translate-preview" to null, second.setup())
        second.ready()
        assertEquals("connected", events.next())
        live.stop()
    }

    @Test
    fun aRefusedLanguageHintIsLeftOut() {
        transcriptLanguage = "km-KH"
        val first = connection()
        val second = connection()
        val events = ManagerEvents()
        val live = manager(events)
        live.start()
        assertEquals("gemini-4-live-translate" to true, first.modelAndHint())
        live.sendAudio(chunk(1))
        first.socket!!.close(1007, "Language code km-KH is not supported.")
        assertEquals("gemini-4-live-translate" to false, second.modelAndHint())
        second.ready()
        assertEquals("connected", events.next())
        live.stop()
    }

    /** Gemini may accept the setup, and refuse only when it has something to write down. */
    @Test
    fun aHintThatIsRefusedLaterIsLeftOut() {
        transcriptLanguage = "km-KH"
        val first = connection()
        val second = connection()
        val events = ManagerEvents()
        val live = manager(events)
        live.start()
        assertEquals("gemini-4-live-translate" to true, first.modelAndHint())
        first.ready()
        assertEquals("connected", events.next())
        first.speaks()
        assertEquals("audio", events.next())
        first.socket!!.close(1007, "Request contains an invalid argument.")
        assertEquals("reconnecting", events.next())
        assertEquals("gemini-4-live-translate" to false, second.modelAndHint())
        second.ready()
        assertEquals("connected", events.next())
        live.stop()
    }

    @Test
    fun withoutAnAnswerTheHintIsLeftOut() {
        transcriptLanguage = "km-KH"
        val first = connection()
        val second = connection()
        val events = ManagerEvents()
        val live = manager(events, LiveTranslator.Timing(connectWithinMs = 500, retryDelaysMs = listOf(10)))
        live.start()
        assertEquals("gemini-4-live-translate" to true, first.modelAndHint())
        assertEquals("reconnecting", events.next())
        assertEquals("gemini-4-live-translate" to false, second.modelAndHint())
        second.ready()
        assertEquals("connected", events.next())
        live.stop()
    }

    @Test
    fun aDeadNetworkSaysNothingAboutTheHint() {
        transcriptLanguage = "km-KH"
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val second = connection()
        val events = ManagerEvents()
        val live = manager(events, LiveTranslator.Timing(connectWithinMs = 500, retryDelaysMs = listOf(10)))
        live.start()
        assertEquals("reconnecting", events.next())
        assertEquals("gemini-4-live-translate" to true, second.modelAndHint())
        second.ready()
        assertEquals("connected", events.next())
        live.stop()
    }

    @Test
    fun aRefusalThatHasNothingToDoWithTheHintIsShown() {
        transcriptLanguage = "km-KH"
        val first = connection()
        val second = connection()
        val third = connection()
        val fourth = connection()
        val events = ManagerEvents()
        val live = manager(events)
        live.start()
        assertEquals("gemini-4-live-translate" to true, first.modelAndHint())
        first.socket!!.close(1008, "models/gemini-4-live-translate is not found for API version v1beta")
        // The next model gets the hint too, and may refuse it.
        assertEquals("gemini-3.5-live-translate-preview" to true, second.modelAndHint())
        second.socket!!.close(1007, "Request contains an invalid argument.")
        assertEquals("gemini-3.5-live-translate-preview" to false, third.modelAndHint())
        third.socket!!.close(1007, "Request contains an invalid argument.")
        assertEquals("fatal:models/gemini-4-live-translate is not found for API version v1beta", events.next())

        onScope { manager(events).start() }
        assertEquals("gemini-4-live-translate" to true, fourth.modelAndHint())
        fourth.socket!!.close(1007, "API key not valid. Please pass a valid API key.")
        assertEquals("no other try with a wrong key", "fatal:API key not valid. Please pass a valid API key.", events.next())
    }

    @Test
    fun voiceWithoutTranscriptEndsTheHint() {
        transcriptLanguage = "km-KH"
        val first = connection()
        val events = ManagerEvents()
        val live = manager(events)
        live.start()
        assertEquals("gemini-4-live-translate" to true, first.modelAndHint())
        first.ready()
        assertEquals("connected", events.next())
        repeat(10) { first.speaks(loud = false) } // Between sentences.
        repeat(5) { first.speaks() }
        repeat(15) { assertEquals("audio", events.next()) }
        assertEquals(1, server.requestCount)

        val second = connection()
        first.speaks()
        assertEquals("gemini-4-live-translate" to false, second.modelAndHint())
        assertEquals("audio", events.next())
        first.speaks()
        assertEquals("the old connection goes on meanwhile", "audio", events.next())
        second.ready()
        assertEquals("connected", events.next())
        second.speaks()
        second.says("សួស្តី")
        assertEquals(listOf("audio", "output:សួស្តី"), List(2) { events.next() })
        live.stop()
    }

    @Test
    fun aHintThatWorksIsKept() {
        transcriptLanguage = "km-KH"
        val first = connection()
        val events = ManagerEvents()
        val live = manager(events, LiveTranslator.Timing(retryDelaysMs = listOf(10)))
        live.start()
        first.modelAndHint()
        first.ready()
        assertEquals("connected", events.next())
        first.says("សួស្តី")
        assertEquals("output:សួស្តី", events.next())
        repeat(10) { first.speaks() }
        repeat(10) { assertEquals("audio", events.next()) }
        assertEquals(1, server.requestCount)

        // Whatever Gemini refuses later, it isn't the hint.
        val second = connection()
        val third = connection()
        first.socket!!.close(1011, "Internal error")
        assertEquals("reconnecting", events.next())
        assertEquals("gemini-4-live-translate" to true, second.modelAndHint())
        second.socket!!.close(1007, "Request contains an invalid argument.")
        assertEquals("reconnecting", events.next())
        assertEquals("gemini-4-live-translate" to true, third.modelAndHint())
        live.stop()
    }

    @Test
    fun withoutAnyUsableModelTheFirstReasonIsShown() {
        val first = connection()
        val second = connection()
        val events = ManagerEvents()
        manager(events).start()
        first.next()
        first.socket!!.close(1011, "You exceeded your current quota.")
        second.next()
        second.socket!!.close(1008, "Something about an old model.")
        assertEquals("fatal:You exceeded your current quota.", events.next())
    }

    @Test
    fun unreachableServerIsTriedAgainAtTheStart() {
        val events = ManagerEvents()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val second = connection()
        val live = manager(events)
        live.start()
        assertEquals("reconnecting", events.next())
        second.next()
        second.ready()
        assertEquals("connected", events.next())
        live.stop()
    }

    @Test
    fun speechDuringAReconnectIsNotLost() {
        val first = connection()
        val second = connection()
        val events = ManagerEvents()
        val live = manager(events)
        live.start()
        first.next()
        first.ready()
        assertEquals("connected", events.next())
        first.socket!!.close(1011, "Internal error")
        assertEquals("reconnecting", events.next())
        Thread.sleep(100) // The new session takes over right after that event.
        for (i in 1..60) live.sendAudio(chunk(i))
        second.next() // setup
        second.ready()
        assertEquals("connected", events.next())
        live.sendAudio(chunk(61))
        // The last five seconds, in order.
        for (i in 11..61) assertEquals(i, second.nextChunkId())
        live.stop()
    }

    @Test
    fun longPauseClosesTheConnectionAndResumeOpensANewOne() {
        val first = connection()
        val second = connection()
        val events = ManagerEvents()
        val live = manager(events, LiveTranslator.Timing(pauseClosesAfterMs = 300))
        live.start()
        first.next()
        first.ready()
        assertEquals("connected", events.next())

        // A short pause keeps it open.
        scope.launch { live.pause() }
        assertTrue(first.next().getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
        scope.launch { live.resume() }
        Thread.sleep(500)
        live.sendAudio(chunk(1))
        assertEquals(1, first.nextChunkId())

        scope.launch { live.pause() }
        assertTrue(first.next().getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
        assertEquals(1000, first.closed.poll(5, TimeUnit.SECONDS))
        assertNull(events.log.poll(200, TimeUnit.MILLISECONDS)) // Closing it is not an error.
        live.sendAudio(chunk(2)) // Goes nowhere.
        scope.launch { live.resume() }
        assertEquals("reconnecting", events.next())
        second.next()
        second.ready()
        assertEquals("connected", events.next())
        live.stop()
    }

    @Test
    fun newVoiceIsUsedAtOnce() {
        val first = connection()
        val second = connection()
        val third = connection()
        val events = ManagerEvents()
        val live = manager(events)
        live.start()
        assertEquals(null, first.setup().second)
        voiceName = "Charon"
        scope.launch { live.renew() }.asCompletableFuture().get(5, TimeUnit.SECONDS) // Still connecting: a little later.
        first.ready()
        assertEquals("connected", events.next())
        assertEquals("Charon", second.setup().second)
        second.ready()
        assertEquals("connected", events.next())

        // While paused: once captions go on.
        scope.launch { live.pause() }
        assertTrue(second.next().getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
        voiceName = "Kore"
        scope.launch {
            live.renew()
            live.resume()
        }
        assertEquals("reconnecting", events.next())
        assertEquals("Kore", third.setup().second)
        live.stop()
    }

    @Test
    fun goAwayHandsOverToANewSessionWithoutStopping() {
        val first = connection()
        val second = connection()
        val events = ManagerEvents()
        val live = manager(events)
        live.start()
        first.next()
        first.send("""{"setupComplete":{}}""")
        assertEquals("connected", events.next())

        first.send("""{"goAway":{"timeLeft":"10s"}}""")
        assertNotNull(second.opened.poll(5, TimeUnit.SECONDS))
        second.next() // setup of the new session
        // The old session still translates while the new one gets ready.
        first.send("""{"serverContent":{"outputTranscription":{"text":"មុន"}}}""")
        assertEquals("output:មុន", events.next())
        second.send("""{"setupComplete":{}}""")
        assertEquals("connected", events.next())

        live.sendAudio(ByteArray(320))
        assertTrue(second.next().has("realtimeInput"))
        live.stop()
    }

    @Test
    fun oldConnectionEndingBeforeTheNewOneIsReadyIsNotAnError() {
        val first = connection()
        val second = connection()
        val events = ManagerEvents()
        val live = manager(events)
        live.start()
        first.next()
        first.send("""{"setupComplete":{}}""")
        assertEquals("connected", events.next())
        first.send("""{"goAway":{"timeLeft":"1s"}}""")
        second.next() // the replacement is connecting
        first.socket!!.close(1001, "Session time limit reached")
        Thread.sleep(500) // let the app notice the old connection is gone
        live.sendAudio(ByteArray(320)) // goes to the replacement, held until it is ready
        second.send("""{"setupComplete":{}}""")
        assertEquals("connected", events.next()) // no "reconnecting" in between
        assertTrue(second.next().has("realtimeInput"))
        live.stop()
    }

    @Test
    fun droppedConnectionIsRetried() {
        val first = connection()
        val second = connection()
        val events = ManagerEvents()
        val live = manager(events)
        live.start()
        first.next()
        first.send("""{"setupComplete":{}}""")
        assertEquals("connected", events.next())
        first.socket!!.close(1011, "Internal error")
        assertEquals("reconnecting", events.next())
        second.next() // reconnected after the first back-off second
        second.send("""{"setupComplete":{}}""")
        assertEquals("connected", events.next())
        live.stop()
    }

    @Test
    fun lostNetworkIsNoticedAtOnceAndLeftAsSoonAsItIsBack() {
        val first = connection()
        val events = ManagerEvents()
        val live = manager(events, LiveTranslator.Timing(retryDelaysMs = listOf(60_000)))
        live.start()
        first.next()
        first.ready()
        assertEquals("connected", events.next())
        onScope { live.networkLost() } // The server hasn't said anything.
        assertEquals("reconnecting", events.next())

        val second = connection()
        onScope { live.networkBack() } // Doesn't wait for the next try, a minute later.
        second.next()
        second.ready()
        assertEquals("connected", events.next())
        onScope { live.networkBack() } // Nothing to do.
        live.sendAudio(chunk(1))
        assertEquals(1, second.nextChunkId())
        live.stop()
    }

    @Test
    fun anUnreachableServerIsTriedForAsLongAsItTakes() {
        val first = connection()
        repeat(12) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) }
        val back = connection()
        val events = ManagerEvents()
        val live = manager(events, LiveTranslator.Timing(retryDelaysMs = listOf(1, 5)))
        live.start()
        first.next()
        first.ready()
        assertEquals("connected", events.next())
        onScope { live.networkLost() }
        repeat(13) { assertEquals("reconnecting", events.next()) }
        back.next()
        back.ready()
        assertEquals("connected", events.next())
        live.stop()
    }

    @Test
    fun aConnectionThatNeverGetsReadyIsGivenUp() {
        val silent = connection() // Accepts the connection, but never answers.
        val second = connection()
        val events = ManagerEvents()
        val live = manager(events, LiveTranslator.Timing(connectWithinMs = 300, retryDelaysMs = listOf(1)))
        live.start()
        silent.next()
        assertEquals("reconnecting", events.next())
        second.next()
        second.ready()
        assertEquals("connected", events.next())
        assertNull("a ready one is left alone", events.log.poll(600, TimeUnit.MILLISECONDS))
        live.stop()
    }

    @Test
    fun withoutGeminiAtTheStartCaptionsCanWaitForIt() {
        repeat(6) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) }
        val refusing = connection()
        val accepting = connection()
        val events = ManagerEvents()
        val timing = LiveTranslator.Timing(retryDelaysMs = listOf(1), retryRefusedAfterMs = 200)
        val live = manager(events, timing, canWait = true)
        live.start()
        repeat(6) { assertEquals("reconnecting", events.next()) }
        refusing.next()
        refusing.socket!!.close(1011, "You exceeded your current quota.")
        // Out of quota with the best model; the next one is refused too.
        accepting.next()
        accepting.socket!!.close(1008, "Something about an old model.")
        assertEquals("fatal:You exceeded your current quota.", events.next())

        val later = connection()
        onScope { live.retryLater() }
        assertEquals("gemini-4-live-translate", later.setup().first) // The best one again.
        later.ready()
        assertEquals("connected", events.next())
        live.stop()
    }

    @Test
    fun aPauseAfterARefusalOpensOnlyOneConnection() {
        val first = connection()
        val events = ManagerEvents()
        val live = manager(events, LiveTranslator.Timing(retryDelaysMs = listOf(1), retryRefusedAfterMs = 500))
        live.start()
        first.next()
        first.ready()
        assertEquals("connected", events.next())
        val refusing = List(5) { connection() }
        first.socket!!.close(1008, "Not now.")
        refusing.forEach {
            assertEquals("reconnecting", events.next())
            it.next()
            it.socket!!.close(1008, "Not now.")
        }
        assertEquals("fatal:Not now.", events.next())

        val later = connection()
        onScope {
            live.retryLater()
            live.pause()
            live.resume()
        }
        assertEquals("reconnecting", events.next())
        later.next()
        later.ready()
        assertEquals("connected", events.next())
        val before = server.requestCount
        assertNull(events.log.poll(1_000, TimeUnit.MILLISECONDS))
        assertEquals(before, server.requestCount)
        live.stop()
    }

    @Test
    fun parsesDurationsAndSampleRates() {
        assertEquals(1500L, LiveTranslateSession.parseDurationMs("1.5s"))
        assertEquals(2250L, LiveTranslateSession.parseDurationMs(JSONObject("""{"seconds":2,"nanos":250000000}""")))
        assertEquals(16000, LiveTranslateSession.parseSampleRate("audio/pcm;rate=16000"))
        assertEquals(24000, LiveTranslateSession.parseSampleRate("audio/pcm"))
    }
}
