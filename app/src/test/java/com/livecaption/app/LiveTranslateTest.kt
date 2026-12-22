package com.livecaption.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.asCompletableFuture
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString.Companion.encodeUtf8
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

    /** Server side of one WebSocket connection. */
    private class FakeGemini : WebSocketListener() {
        val received = LinkedBlockingQueue<JSONObject>()
        @Volatile var socket: WebSocket? = null
        val opened = LinkedBlockingQueue<Unit>()
        val closed = LinkedBlockingQueue<Int>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
            opened.add(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            received.add(JSONObject(text))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closed.add(code)
            webSocket.close(1000, null)
        }

        fun next(): JSONObject = received.poll(5, TimeUnit.SECONDS) ?: error("No message from the app")

        /** Gemini sends JSON in binary frames. */
        fun send(json: String) {
            socket!!.send(json.encodeUtf8())
        }
    }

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

        override fun onInputTranscript(session: LiveTranslateSession, text: String, interim: Boolean) {
            log.add(if (interim) "interim:$text" else "input:$text")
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
        assertTrue(setup.has("outputAudioTranscription"))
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
        assertEquals("input:Hello world", events.next())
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

        override fun onInputTranscript(text: String, interim: Boolean) {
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

    /** The voice asked for by sessions of [manager]. */
    @Volatile private var voiceName: String? = null

    private fun manager(events: ManagerEvents, pauseClosesAfterMs: Long = 60_000) = LiveTranslator(
        scope,
        { listener, model -> LiveTranslateSession(client, url, "km", listener, null, model, voiceName) },
        events,
        pauseClosesAfterMs,
    )

    /** The model and voice in a setup message. */
    private fun FakeGemini.setup(): Pair<String, String?> {
        val setup = next().getJSONObject("setup")
        val voice = setup.getJSONObject("generationConfig").optJSONObject("speechConfig")
            ?.getJSONObject("voiceConfig")?.getJSONObject("prebuiltVoiceConfig")?.getString("voiceName")
        return setup.getString("model").removePrefix("models/") to voice
    }

    private fun FakeGemini.ready() = send("""{"setupComplete":{}}""")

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
        val live = manager(events, pauseClosesAfterMs = 300)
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
        val live = manager(events, pauseClosesAfterMs = 60_000)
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
    fun parsesDurationsAndSampleRates() {
        assertEquals(1500L, LiveTranslateSession.parseDurationMs("1.5s"))
        assertEquals(2250L, LiveTranslateSession.parseDurationMs(JSONObject("""{"seconds":2,"nanos":250000000}""")))
        assertEquals(16000, LiveTranslateSession.parseSampleRate("audio/pcm;rate=16000"))
        assertEquals(24000, LiveTranslateSession.parseSampleRate("audio/pcm"))
    }
}
