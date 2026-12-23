package com.livecaption.app

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioRecord
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.core.view.children
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.shadows.ShadowTextToSpeech
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.vosk.SpeakerModel
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Running captions change to other languages: the real service on a simulated Android, with
 * stand-ins for the sound, the models and Gemini. Only runs with
 * `./gradlew testDebugUnitTest -Pscreenshots`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-xxhdpi")
class CaptionServiceTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = Prefs(app)

    // region Stand-ins

    /** Endless sound: each sample is one more than the last, so that a gap would show. */
    private class Sound : ShadowAudioRecord.AudioRecordSource {
        private var next = 0

        override fun readInShortArray(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, isBlocking: Boolean): Int {
            if (!isBlocking) return 0
            Thread.sleep(2)
            for (i in 0 until sizeInShorts) audioData[offsetInShorts + i] = (next++).toShort()
            return sizeInShorts
        }
    }

    private val records = ConcurrentHashMap<AudioRecord, Sound>()

    /** Hears what the test lets somebody [say]. */
    private inner class Ear(val language: SpeechLanguage) : SpeechToText {
        private val said = ConcurrentLinkedQueue<Heard>()
        @Volatile var isClosed = false

        fun say(text: String) = said.add(Heard.Finished(text, SpeakerInfo.UNKNOWN))
        fun begin(text: String) = said.add(Heard.Partial(text, VoiceType.UNKNOWN))

        override fun accept(samples: ShortArray, count: Int): Heard? {
            check(!isClosed) { "The model was freed" }
            if (lastSample != null && samples[0] != (lastSample!! + 1).toShort()) gaps++
            lastSample = samples[count - 1]
            return said.poll()
        }

        override fun finish(): Heard.Finished? = null

        override fun close() {
            isClosed = true
        }
    }

    @Volatile private var lastSample: Short? = null
    @Volatile private var gaps = 0

    /** Translates "Hello." into "th: Hello.", as soon as the test lets it. */
    private class Interpreter(
        val source: SpeechLanguage,
        val target: TargetLanguage,
        private val ready: CompletableDeferred<Unit>?,
        private val free: CompletableDeferred<Unit>?,
        private val done: CountDownLatch?,
    ) : TextTranslator {
        val asked = CopyOnWriteArrayList<String>()
        @Volatile var isClosed = false
        override val partialIntervalMs: Long? = null

        override suspend fun prepare(onStatus: (String) -> Unit) {
            onStatus("Getting ${target.tag} ready")
            ready?.await()
        }

        override suspend fun translate(text: String, context: List<TranslatedLine>, voice: VoiceType, draft: Boolean): String {
            check(!isClosed) { "The model was freed" }
            asked += text
            free?.await()
            done?.let { withContext(Dispatchers.IO) { it.await() } }
            return "${target.tag}: $text"
        }

        override fun close() {
            isClosed = true
        }
    }

    private val ears = CopyOnWriteArrayList<Ear>()
    private val interpreters = CopyOnWriteArrayList<Interpreter>()

    /** What takes until the test completes it: a download for speech in this language, a translator, a translation. */
    private val downloads = HashMap<String, CompletableDeferred<Unit>>()
    private val preparations = HashMap<String, CompletableDeferred<Unit>>()
    private val translations = HashMap<String, CompletableDeferred<Unit>>()

    /** Like [translations], but once they have begun, nothing can interrupt them. */
    private val hardWork = HashMap<String, CountDownLatch>()

    private inner class Models(context: Context) : OfflineModels(context) {
        override fun forText(source: SpeechLanguage, target: TargetLanguage): List<Model>? =
            super.forText(source, target)?.let { emptyList() } // All there.

        override suspend fun fetchSpeech(language: SpeechLanguage, onProgress: (Int) -> Unit) {
            val download = downloads[language.translateTag] ?: return
            onProgress(37)
            download.await()
        }

        override suspend fun speech(language: SpeechLanguage, speakers: SpeakerModel?): SpeechToText {
            assertTrue("two recognizers don't fit into the memory", ears.all { it.isClosed })
            return Ear(language).also { ears += it }
        }

        override fun translator(source: SpeechLanguage, target: TargetLanguage): TextTranslator =
            Interpreter(source, target, preparations[target.tag], translations[target.tag], hardWork[target.tag]).also { interpreters += it }
    }

    /** The phone's text-to-speech app has only just been started, and doesn't answer yet. */
    @Implements(TextToSpeech::class)
    class SlowVoice : ShadowTextToSpeech() {
        @Implementation
        override fun setLanguage(locale: Locale?): Int {
            answer.await()
            return super.setLanguage(locale)
        }

        companion object {
            @Volatile var answer = CountDownLatch(0)
        }
    }

    /** Gemini Live and Gemini's text models: each request waits until the test has an answer for it. */
    private class Google : Dispatcher() {
        val live = LinkedBlockingQueue<MockResponse>()
        val text = LinkedBlockingQueue<MockResponse>()
        private val gone = MockResponse().setResponseCode(503)

        override fun dispatch(request: RecordedRequest): MockResponse {
            val answers = if (request.path!!.startsWith("/live")) live else text
            return answers.take().also { if (it === gone) answers.add(gone) }
        }

        override fun shutdown() {
            live.add(gone)
            text.add(gone)
        }
    }

    // endregion

    private lateinit var service: ServiceController<CaptionService>
    private val google = Google()
    private val server = MockWebServer().apply { dispatcher = google }
    private val realUrl = CaptionSession.liveUrl
    private val realTextUrl = CaptionSession.textUrl

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        ShadowAudioRecord.setSourceProvider { records.getOrPut(it) { Sound() } }
        CaptionService.openModels = ::Models
        CaptionSession.liveUrl = { server.url("/live").toString().replaceFirst("http", "ws") }
        CaptionSession.textUrl = { server.url("/text").toString() }
        CaptionState.status.value = CaptionStatus.Idle
        prefs.useMicrophone = true
        prefs.identifySpeakers = false
        prefs.geminiApiKey = "not-a-real-key"
        prefs.voiceEnabled = false
        prefs.sourceModel = english.modelName
        prefs.targetTag = "km"
    }

    /** Whatever happened: at the end, nothing is left behind. */
    @After
    fun tearDown() {
        service.destroy()
        waitFor("everything is closed") {
            ears.all { it.isClosed } && interpreters.all { it.isClosed } &&
                records.keys.all { it.state == AudioRecord.STATE_UNINITIALIZED }
        }
        assertTrue(windows.isEmpty())
        assertNull(CaptionState.currentTranscript.value)
        ShadowAudioRecord.clearSource()
        CaptionService.openModels = ::OfflineModels
        CaptionSession.liveUrl = realUrl
        CaptionSession.textUrl = realTextUrl
        server.shutdown()
    }

    private val english = SpeechLanguage.ALL.first { it.translateTag == "en" }
    private val french = SpeechLanguage.ALL.first { it.translateTag == "fr" }

    private fun open(engine: TranslationEngine = TranslationEngine.OFFLINE) {
        prefs.engine = engine
        service = Robolectric.buildService(CaptionService::class.java, Intent(app, CaptionService::class.java))
            .create().startCommand(0, 1)
    }

    private fun waitForCaptions() = waitFor("captions") { CaptionState.status.value == CaptionStatus.Running }

    /** Time passes, a little faster than usual, until [condition] is true. */
    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue("Didn't happen: $what. On screen: $texts, status ${CaptionState.status.value}", System.nanoTime() < end)
            pass(4)
        }
    }

    /** Must be true for everything that can be read on the screen, at any moment. */
    private var isAllowed: (String) -> Boolean = { true }

    private fun pass(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        assertEquals(emptyList<String>(), texts.filterNot(isAllowed))
        startVoices()
        Thread.sleep(2)
    }

    private val voices = mutableListOf<TextToSpeech>()

    /** The phone's text-to-speech needs a moment until it is ready. */
    private fun startVoices() {
        val voice = ShadowTextToSpeech.getLastTextToSpeechInstance() ?: return
        if (voice in voices) return
        voices += voice
        shadowOf(voice).onInitListener.onInit(TextToSpeech.SUCCESS)
    }

    private val windows: List<View>
        get() = (shadowOf(app.getSystemService(WindowManager::class.java)) as ShadowWindowManagerImpl).views

    private fun View.all(): Sequence<View> =
        if (visibility != View.VISIBLE) emptySequence()
        else sequenceOf(this) + ((this as? ViewGroup)?.children?.flatMap { it.all() } ?: emptySequence())

    /** Everything that can be read on the screen. */
    private val texts: List<String>
        get() = windows.flatMap { it.all() }.filterIsInstance<TextView>().map { it.text.toString() }.filter { it.isNotEmpty() }

    private fun waitForText(text: String) = waitFor("\"$text\"") { texts.any { text in it } }

    private fun transcripts() = TranscriptStore(TranscriptActivity.storeDir(app)).list().sortedBy { it.info.id }

    // region Offline

    @Test
    fun theTranslationChangesAtOnce() {
        open()
        waitForCaptions()
        val window = windows.single()
        ears.single().say("good morning")
        waitForText("km: Good morning.")

        prefs.targetTag = "th"
        waitForText("th: Good morning.") // What is still on the screen is translated again.
        assertFalse(texts.any { "km:" in it })
        assertEquals(CaptionStatus.Running, CaptionState.status.value)
        assertTrue(interpreters[0].isClosed)

        ears.single().say("let's go")
        waitForText("th: Let's go.")
        assertEquals(listOf("Good morning."), interpreters[0].asked)
        assertEquals(listOf("Good morning.", "Let's go."), interpreters[1].asked)
        assertSame("the window stays", window, windows.single())
        assertEquals("the sound goes on, so Android doesn't ask again", 1, records.size)
        assertEquals("not a word is lost", 0, gaps)
    }

    @Test
    fun anotherSpokenLanguageGetsItsOwnRecognizer() {
        open()
        waitForCaptions()
        ears.single().say("good morning")
        waitForText("km: Good morning.")

        prefs.sourceModel = french.modelName
        waitFor("French is recognized") { ears.size == 2 }
        ears[1].say("bonjour")
        waitForText("km: Bonjour.")
        assertEquals(french, ears[1].language)
        assertEquals(french, interpreters[1].source)
        assertEquals("English isn't translated as if it were French", listOf("Bonjour."), interpreters[1].asked)
        assertEquals(1, records.size)
        assertEquals(0, gaps)
    }

    @Test
    fun captionsGoOnDuringADownload() {
        val download = CompletableDeferred<Unit>().also { downloads["fr"] = it }
        open()
        waitForCaptions()
        prefs.sourceModel = french.modelName
        waitForText("Downloading speech model… 37%")
        ears.single().say("good morning")
        waitForText("km: Good morning.")
        waitForText("37%")
        assertEquals(CaptionStatus.Preparing("Downloading speech model… 37%"), CaptionState.status.value)

        download.complete(Unit)
        waitFor("French is recognized") { ears.size == 2 }
        ears[1].say("bonjour")
        waitForText("km: Bonjour.")
        assertFalse(texts.any { "37%" in it })
        assertEquals(CaptionStatus.Running, CaptionState.status.value)
    }

    @Test
    fun aMessageTakesThePlaceOfTheProgressForAMoment() {
        downloads["fr"] = CompletableDeferred()
        open()
        waitForCaptions()
        prefs.sourceModel = french.modelName
        waitForText("37%")
        prefs.voiceEnabled = true
        val message = app.getString(R.string.voice_connect_headphones)
        waitForText(message)
        assertFalse(texts.any { "37%" in it })
        pass(5_000)
        waitForText("37%")
        assertFalse(texts.any { message in it })
    }

    @Test
    fun aLanguageThatDoesNotWorkLeavesTheOldOne() {
        preparations["th"] = CompletableDeferred<Unit>().apply { completeExceptionally(IOException("It broke")) }
        open()
        waitForCaptions()
        prefs.targetTag = "th"
        waitFor("the settings go back") { prefs.targetTag == "km" }
        waitForText("Couldn't change to Thai: No internet connection")
        waitForCaptions()
        ears.single().say("good morning")
        waitForText("km: Good morning.")
        assertFalse(texts.any { "Getting" in it })
        assertFalse(interpreters[0].isClosed)
        assertTrue(interpreters[1].isClosed)
    }

    @Test
    fun onlyTheLastOfSeveralChoicesCounts() {
        preparations["th"] = CompletableDeferred()
        open()
        waitForCaptions()
        prefs.targetTag = "th"
        waitForText("Getting th ready")
        prefs.targetTag = "vi"
        waitFor("Vietnamese") { interpreters.size == 3 }
        ears.single().say("good morning")
        waitForText("vi: Good morning.")
        assertFalse(texts.any { "Getting" in it })
        assertEquals(listOf("km", "th", "vi"), interpreters.map { it.target.tag })
        assertEquals(listOf(true, true, false), interpreters.map { it.isClosed })
    }

    @Test
    fun theOldLanguageCanBeChosenAgainBeforeTheNewOneIsReady() {
        preparations["th"] = CompletableDeferred()
        open()
        waitForCaptions()
        prefs.targetTag = "th"
        waitForText("Getting th ready")
        prefs.targetTag = "km"
        waitFor("the message goes") { texts.none { "Getting" in it } }
        waitForCaptions()
        ears.single().say("good morning")
        waitForText("km: Good morning.")
        assertEquals(listOf(false, true), interpreters.map { it.isClosed })
    }

    @Test
    fun theLanguagesCanChangeBeforeTheFirstCaptions() {
        downloads["en"] = CompletableDeferred()
        open()
        waitForText("Downloading speech model… 37%")
        prefs.chooseLanguages(french.modelName, "th")
        waitForCaptions()
        assertEquals(french, ears.single().language)
        ears.single().say("bonjour")
        waitForText("th: Bonjour.")
        assertEquals(1, windows.size)
    }

    @Test
    fun translationCanBeSwitchedOnAndOff() {
        prefs.targetTag = ""
        open()
        waitForCaptions()
        ears.single().say("good morning")
        waitForText("Good morning.")
        assertTrue(interpreters.isEmpty())

        prefs.targetTag = "km"
        waitForText("km: Good morning.")
        prefs.targetTag = ""
        waitFor("nobody translates") { interpreters.single().isClosed }
        ears.single().say("let's go")
        waitForText("Let's go.")
        assertFalse(texts.any { "km:" in it })
    }

    @Test
    fun sentencesThatStillWaitAreTranslatedIntoTheNewLanguage() {
        translations["km"] = CompletableDeferred() // It takes forever.
        open()
        waitForCaptions()
        ears.single().say("good morning")
        ears.single().say("let's go")
        waitFor("they are being translated") { interpreters.single().asked.isNotEmpty() && texts.any { "Let's go." in it } }
        prefs.targetTag = "th"
        waitFor("both") { interpreters.size == 2 && interpreters[1].asked == listOf("Good morning.", "Let's go.") }
        waitForText("th: Let's go.")
    }

    @Test
    fun eachLanguageHasItsOwnTranscript() {
        open()
        waitForCaptions()
        ears.single().say("good morning")
        waitForText("km: Good morning.")
        val first = CaptionState.currentTranscript.value
        prefs.targetTag = "th"
        waitForText("th: Good morning.")
        val second = CaptionState.currentTranscript.value
        translations["vi"] = CompletableDeferred()
        prefs.targetTag = "vi"
        waitFor("it is being translated") { interpreters.size == 3 && interpreters[2].asked.isNotEmpty() }
        service.get().stopSelf()
        service.destroy()
        waitFor("three transcripts") { transcripts().size == 3 && transcripts().all { it.endedAt != null } }

        val saved = transcripts()
        assertEquals(listOf(first, second), saved.take(2).map { it.info.id })
        assertEquals(listOf("km", "th", "vi"), saved.map { it.info.targetTag })
        assertEquals(listOf("km: Good morning.", "th: Good morning.", null), saved.map { it.lines.single().translation })
        assertEquals(List(3) { "Good morning." }, saved.map { it.lines.single().original })
    }

    @Test
    fun nothingSaidMeansNoTranscript() {
        open()
        waitForCaptions()
        prefs.targetTag = "th"
        waitFor("Thai") { interpreters[0].isClosed && CaptionState.status.value == CaptionStatus.Running }
        ears.single().say("good morning")
        waitForText("th: Good morning.")
        waitFor("only the second one is kept") { transcripts().map { it.info.targetTag } == listOf("th") }
    }

    @Test
    fun theVoiceSpeaksTheNewLanguage() {
        prefs.voiceEnabled = true
        prefs.allowSpeaker = true
        for (tag in listOf("km", "th")) ShadowTextToSpeech.addLanguageAvailability(Locale.forLanguageTag(tag))
        open()
        waitForCaptions()
        ears.single().say("good morning")
        waitFor("the Khmer voice") { voices.size == 1 && "km: Good morning." in shadowOf(voices[0]).spokenTextList }

        prefs.targetTag = "th"
        waitFor("the Thai voice") { voices.size == 2 && "th: Good morning." in shadowOf(voices[1]).spokenTextList }
        assertEquals("th", shadowOf(voices[1]).currentLanguage.language)
        assertTrue(shadowOf(voices[0]).isShutdown)
        assertEquals(1, shadowOf(voices[0]).spokenTextList.size)
    }

    /** Finding the voice for the old language can take seconds, but captions in the new one don't wait for that. */
    @Test
    @Config(shadows = [SlowVoice::class])
    fun aVoiceThatNobodyNeedsAnyMoreHoldsNothingUp() {
        SlowVoice.answer = CountDownLatch(1)
        prefs.voiceEnabled = true
        prefs.allowSpeaker = true
        for (tag in listOf("km", "th")) ShadowTextToSpeech.addLanguageAvailability(Locale.forLanguageTag(tag))
        try {
            open()
            waitForCaptions()
            waitFor("the Khmer voice is asked") { voices.size == 1 }
            pass(50)
            prefs.targetTag = "th"
            waitFor("Thai") { interpreters[0].isClosed && CaptionState.status.value == CaptionStatus.Running }
            ears.single().say("let's go")
            waitForText("th: Let's go.")
        } finally {
            SlowVoice.answer.countDown()
        }
        waitFor("the Thai voice") { voices.size == 2 && "th: Let's go." in shadowOf(voices[1]).spokenTextList }
        waitFor("the Khmer one goes") { shadowOf(voices[0]).isShutdown }
        assertFalse(shadowOf(voices[1]).isShutdown)
    }

    @Test
    fun aTranslationThatCannotBeInterruptedHoldsNothingUp() {
        val done = CountDownLatch(1).also { hardWork["km"] = it }
        try {
            open()
            waitForCaptions()
            ears.single().say("good morning")
            waitFor("it is being translated") { interpreters.single().asked.isNotEmpty() }
            prefs.targetTag = "th"
            waitForText("th: Good morning.")
        } finally {
            done.countDown()
        }
        ears.single().say("let's go")
        waitForText("th: Let's go.")
        assertFalse(texts.any { "km:" in it })
    }

    private fun togglePause() {
        service.get().onStartCommand(Intent("com.livecaption.app.TOGGLE_PAUSE"), 0, 2)
    }

    @Test
    fun pausedCaptionsStayPaused() {
        open()
        waitForCaptions()
        togglePause()
        prefs.targetTag = "th"
        waitFor("Thai") { interpreters[0].isClosed && CaptionState.status.value == CaptionStatus.Running }
        waitForText("Paused.")
        ears.single().say("nobody hears this")
        repeat(20) { pass(4) }
        assertTrue(interpreters[1].asked.isEmpty())
        togglePause()
        waitForText("th: Nobody hears this.") // The stand-in says it as soon as somebody listens.
    }

    @Test
    fun captionsCanBeClosedAtAnyMomentOfAChange() {
        for (moment in 0..12) {
            prefs.targetTag = "km"
            open()
            waitForCaptions()
            ears.last().say("good morning")
            if (moment % 2 == 0) prefs.targetTag = "th" else prefs.sourceModel = if (moment % 4 == 1) french.modelName else english.modelName
            repeat(moment / 2) { pass(4) }
            service.destroy()
            waitFor("everything is closed") {
                ears.all { it.isClosed } && interpreters.all { it.isClosed } &&
                    records.keys.all { it.state == AudioRecord.STATE_UNINITIALIZED }
            }
            assertEquals(CaptionStatus.Idle, CaptionState.status.value)
            assertTrue(windows.isEmpty())
        }
    }

    @Test
    fun theLanguageIsChosenOnTheCaptions() {
        fun tap(text: String) {
            val found = windows.last().all().filterIsInstance<TextView>().first { it.text.toString() == text }
            generateSequence<View>(found) { it.parent as? View }.first { it.isClickable }.performClick()
        }
        open()
        waitForCaptions()
        assertFalse(texts.any { "▾" in it })
        windows.single().all().first { it is SubtitleView }.performClick()
        tap("Khmer ▾")
        assertEquals(2, windows.size)
        assertEquals(listOf("Translate to", "No translation (captions only)", "Afrikaans"), windows.last().all().filterIsInstance<TextView>().map { it.text.toString() }.take(3).toList())
        tap("Thai")
        assertEquals(1, windows.size)
        assertEquals("th", prefs.targetTag)
        waitForText("Thai ▾")
        waitFor("Thai") { interpreters.size == 2 }

        tap("English (US) ▾")
        tap("French")
        waitForText("French ▾")
        waitFor("French is recognized") { ears.size == 2 }
        ears[1].say("bonjour")
        waitForText("th: Bonjour.")

        // The languages used before come first.
        tap("Thai ▾")
        assertEquals(listOf("Translate to", "Thai", "✓", "Khmer"), windows.last().all().filterIsInstance<TextView>().map { it.text.toString() }.take(4).toList())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        assertEquals("a forgotten list closes", 1, windows.size)
    }

    // endregion

    // region Gemini Live

    private fun online() {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val wifi = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, NetworkInfo.State.CONNECTED)
        shadowOf(manager).setActiveNetworkInfo(wifi)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        for (it in listOf(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED, NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            shadowOf(capabilities).addCapability(it)
        }
        shadowOf(manager).setNetworkCapabilities(manager.activeNetwork, capabilities)
    }

    /** The next connection to Gemini. */
    private fun gemini() = FakeGemini().also { google.live.add(MockResponse().withWebSocketUpgrade(it)) }

    private fun FakeGemini.target() =
        next().getJSONObject("setup").getJSONObject("generationConfig").getJSONObject("translationConfig").getString("targetLanguageCode")

    private fun openLive(): FakeGemini {
        online()
        val first = gemini()
        open(TranslationEngine.LIVE)
        waitFor("a connection") { first.opened.isNotEmpty() }
        assertEquals("km", first.target())
        first.ready()
        waitForCaptions()
        return first
    }

    @Test
    fun geminiLiveGoesOnUntilTheNewLanguageIsConnected() {
        val first = openLive()
        first.hears("Good morning.", "en")
        first.says("km: Good morning.")
        waitForText("km: Good morning.")

        val second = gemini()
        prefs.targetTag = "th"
        waitFor("a second connection") { second.opened.isNotEmpty() }
        assertEquals("th", second.target())
        waitForText("Connecting to Gemini Live…")
        first.says(" km: Let's go.")
        waitForText("km: Let's go.")
        assertTrue(first.closed.isEmpty())

        second.ready()
        waitFor("the first one is closed") { first.closed.isNotEmpty() }
        waitFor("sound for the second") { second.received.isNotEmpty() }
        waitForCaptions()
        second.hears("Let's go home.", "en")
        second.says("th: Let's go home.")
        waitForText("th: Let's go home.")
        assertFalse(texts.any { "km:" in it || "Connecting" in it })
        assertEquals(1, records.size)
    }

    @Test
    fun geminiRefusesTheNewLanguage() {
        val first = openLive()
        val second = gemini()
        prefs.targetTag = "th"
        waitFor("a second connection") { second.opened.isNotEmpty() }
        second.target()
        second.socket!!.close(1008, "Too many connections at once.")
        waitFor("the settings go back") { prefs.targetTag == "km" }
        waitForText("Couldn't change to Thai: Too many connections at once.")
        waitForCaptions()
        first.says("km: Good morning.")
        waitForText("km: Good morning.")
        assertTrue(first.closed.isEmpty())
    }

    @Test
    fun speechInTheLanguageOfTheCaptionsIsShownAsItIs() {
        val gemini = openLive()
        gemini.hears("Good morning.", "en")
        gemini.says("km: Good morning.")
        waitForText("km: Good morning.")
        gemini.hears("សួស្តី", "km") // Gemini doesn't translate that, and says nothing.
        waitForText("សួស្តី")
        assertEquals("not once more as the original", 1, texts.count { "សួស្តី" in it })
        gemini.hears("Let's go.", "en")
        gemini.says("km: Let's go.")
        waitForText("km: Let's go.")
        assertFalse("each has its own line", texts.any { "សួស្តីkm" in it || "សួស្តី km" in it })
    }

    /** The next answer of Gemini's text model. */
    private fun textModelAnswers(text: String) =
        google.text.add(MockResponse().setBody("""{"candidates":[{"content":{"parts":[{"text":"$text"}]}}]}"""))

    /** Everything that is saved of the translation. */
    private fun saved() = transcripts().flatMap { it.lines }.map { it.translation }

    @Test
    fun khmerIsFreeOfThaiLetters() {
        isAllowed = { !KhmerLetters.foreignIn(it) }
        prefs.saveTranscripts = true
        online()
        val gemini = gemini()
        open(TranslationEngine.LIVE)
        waitFor("a connection") { gemini.opened.isNotEmpty() }
        val setup = gemini.next().getJSONObject("setup")
        assertEquals("""{"languageCodes":["km-KH"]}""", setup.getJSONObject("outputAudioTranscription").toString())
        gemini.ready()
        waitForCaptions()

        gemini.hears("I want to go to the market.", "en")
        for (piece in listOf("ខ្ញុំចង់", "ទៅ ตลา", "ด", " ព្រឹកនេះ។")) gemini.says(piece)
        gemini.send("""{"serverContent":{"turnComplete":true}}""")
        waitForText("ខ្ញុំចង់ទៅ តលាត ព្រឹកនេះ។") // By its sound, at once.
        waitFor("the transcript") { saved() == listOf("ខ្ញុំចង់ទៅ តលាត ព្រឹកនេះ។") }
        waitFor("a question to the text model") { server.requestCount == 2 }
        textModelAnswers("ខ្ញុំចង់ទៅ ផ្សារ ព្រឹកនេះ។")
        waitForText("ខ្ញុំចង់ទៅ ផ្សារ ព្រឹកនេះ។")
        waitFor("the transcript is corrected") { saved() == listOf("ខ្ញុំចង់ទៅ ផ្សារ ព្រឹកនេះ។") }
        server.takeRequest()
        val question = server.takeRequest().body.readUtf8()
        assertTrue(question, "ខ្ញុំចង់ទៅ ตลาด ព្រឹកនេះ។" in question && "I want to go to the market." in question)

        // The next sentence is right, and the last one doesn't come back after it has gone.
        gemini.hears("Yes.", "en")
        gemini.says("បាទ។")
        waitForText("បាទ។")
        repeat(50) { pass(200) }
        assertFalse(texts.any { "បាទ" in it })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aLateCorrectionDoesNotBringOldCaptionsBack() {
        isAllowed = { !KhmerLetters.foreignIn(it) }
        prefs.saveTranscripts = true
        val gemini = openLive()
        gemini.hears("At the market.", "en")
        gemini.says("នៅ ตลาด។")
        waitForText("នៅ តលាត។")
        repeat(50) { pass(200) }
        assertFalse("nobody has said anything for 10 seconds", texts.any { "នៅ" in it })
        gemini.send("""{"serverContent":{"turnComplete":true}}""")
        textModelAnswers("នៅផ្សារ។")
        waitFor("the transcript is corrected") { saved() == listOf("នៅផ្សារ។") }
        repeat(20) {
            pass(10)
            assertFalse(texts.any { "នៅ" in it })
        }
    }

    /** After a pause, somebody speaks again: that isn't translated yet. */
    @Test
    fun whatHasGoneDoesNotComeBack() {
        val gemini = openLive()
        gemini.hears("At the market.", "en")
        gemini.says("នៅផ្សារ។")
        waitForText("នៅផ្សារ។")
        repeat(50) { pass(200) }
        assertFalse(texts.any { "នៅ" in it })
        gemini.hears("Yes.", "en")
        waitForText("Yes.")
        assertFalse(texts.any { "នៅ" in it })
        gemini.says("បាទ។")
        waitForText("បាទ។")
        assertFalse(texts.any { "នៅ" in it })
    }

    /** What is still there may be read until its successor comes, even if that takes long. */
    @Test
    fun aTranslationStaysWhileSomebodySpeaks() {
        val gemini = openLive()
        gemini.hears("At the market.", "en")
        gemini.says("នៅផ្សារ។")
        waitForText("នៅផ្សារ។")
        for (second in 1..12) {
            gemini.hears(" word$second", "en")
            waitFor("word$second") { texts.any { "word$second" in it } }
            repeat(5) { pass(200) }
            assertTrue("after $second seconds", texts.any { "នៅផ្សារ។" in it })
        }
    }

    @Test
    fun whatThePhoneTranslatedDoesNotComeBackEither() {
        open()
        waitForCaptions()
        ears.single().say("good morning")
        waitForText("km: Good morning.")
        repeat(50) { pass(200) }
        assertFalse(texts.any { "Good morning" in it })
        ears.single().begin("how are")
        repeat(5) { pass(100) }
        assertEquals(emptyList<String>(), texts.filter { "Good morning" in it })
    }

    @Test
    fun captionsCanEndDuringACorrection() {
        isAllowed = { !KhmerLetters.foreignIn(it) }
        prefs.saveTranscripts = true
        val gemini = openLive()
        gemini.hears("Yes.", "en")
        gemini.says("บาท។ ")
        gemini.says("เพล")
        waitForText("ពេល")
        waitFor("a question to the text model") { server.requestCount == 2 }

        prefs.targetTag = "th"
        val second = gemini()
        waitFor("a second connection") { second.opened.isNotEmpty() }
        isAllowed = { true }
        second.target()
        second.ready()
        waitFor("the first one is closed") { gemini.closed.isNotEmpty() }
        waitForCaptions()
        second.says("ใช่ครับ")
        waitForText("ใช่ครับ") // Thai captions have Thai letters.
        waitFor("the transcript") { "បាទ។ ពេល" in saved() }
    }

    @Test
    fun geminiLiveFindsOutByItselfWhatIsSpoken() {
        val first = openLive()
        prefs.sourceModel = french.modelName
        repeat(50) { pass(4) }
        assertEquals("no other connection", 1, server.requestCount)
        first.says("km: Good morning.")
        waitForText("km: Good morning.")
    }

    private fun install(language: SpeechLanguage) = File(app.filesDir, "models/${language.modelName}").mkdirs()

    @Test
    fun withoutInternetThePhoneChangesTheLanguage() {
        install(english)
        open(TranslationEngine.LIVE)
        waitForCaptions()
        waitFor("the phone listens") { ears.size == 1 }
        ears[0].say("good morning")
        waitForText("km: Good morning.")

        prefs.targetTag = "th"
        waitFor("the phone listens again") { ears.size == 2 }
        ears[1].say("let's go")
        waitForText("th: Let's go.")

        prefs.targetTag = "my" // Only Gemini knows Burmese.
        waitFor("the settings go back") { prefs.targetTag == "th" }
        waitForText("Couldn't change to Burmese: No internet connection")
        ears[1].say("good night")
        waitForText("th: Good night.")
    }

    // endregion
}
