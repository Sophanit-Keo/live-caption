package com.livecaption.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.InterruptedIOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class GeminiTranslatorTest {

    private lateinit var server: MockWebServer
    private val khmer = TargetLanguage("km", null, "km")

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() = server.shutdown()

    private var now = 0L

    private fun translator(target: TargetLanguage = khmer, style: TranslationStyle = TranslationStyle()) =
        GeminiTranslator("my-key", "English (US)", target, server.url("/").toString().trimEnd('/'), style = style) { now }

    private fun reply(text: String) = MockResponse().setBody(
        """{"candidates":[{"content":{"role":"model","parts":[{"text":"$text\n"}]}}]}""",
    )

    private fun error(code: Int, message: String) =
        MockResponse().setResponseCode(code).setBody("""{"error":{"code":$code,"message":"$message"}}""")

    private fun takeJson(): Pair<String, JSONObject> {
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("my-key", request.getHeader("x-goog-api-key"))
        return request.path!! to JSONObject(request.body.readUtf8())
    }

    @Test
    fun sendsContextAndReturnsTheTranslation() = runBlocking {
        server.enqueue(reply("ខ្ញុំសុខសប្បាយ។"))
        val context = listOf(TranslatedLine("Hello there.", "សួស្តី។"))
        val result = translator().translate("I am fine", context)
        assertEquals("ខ្ញុំសុខសប្បាយ។", result)

        val (path, body) = takeJson()
        assertEquals("/v1beta/models/gemini-3.5-flash-lite:generateContent", path)
        val userText = body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(userText, userText.contains("Hello there. => សួស្តី។"))
        assertTrue(userText, userText.endsWith("Translate this caption:\nI am fine"))
        val instruction = body.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(instruction.contains("from English (US) into Khmer"))
        assertTrue(instruction.contains("Do not put spaces between Khmer words"))
        // Deprecated sampling parameters must not be sent (newer models reject them).
        val config = body.getJSONObject("generationConfig")
        assertFalse(config.has("temperature"))
        assertFalse(config.has("thinkingConfig")) // Flash-Lite already thinks minimally.
    }

    /** Carries everything to the server at [port], until it is [cut]: from then on open connections swallow everything. */
    private class Cable(private val port: Int) {
        private val socket = ServerSocket(0)
        private val cuts = AtomicInteger()
        val address = "http://127.0.0.1:${socket.localPort}"

        fun cut() = cuts.incrementAndGet()

        fun lay() = thread(isDaemon = true) {
            while (true) {
                val app = socket.accept()
                val server = Socket("127.0.0.1", port)
                carry(app, server)
                carry(server, app)
            }
        }

        private fun carry(from: Socket, to: Socket) {
            val cutsBefore = cuts.get()
            thread(isDaemon = true) {
                val buffer = ByteArray(8192)
                runCatching {
                    while (true) {
                        val n = from.getInputStream().read(buffer)
                        if (n < 0) break
                        if (cuts.get() == cutsBefore) to.getOutputStream().write(buffer, 0, n)
                    }
                }
            }
        }
    }

    @Test
    fun deadConnectionIsReplacedAfterTheFirstTimeout() = runBlocking {
        val normal = Gemini.http
        try {
            // Like Google's servers, with one connection for everything.
            Gemini.http = normal.newBuilder().protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE)).build()
            server.shutdown()
            server = MockWebServer().apply {
                protocols = listOf(Protocol.H2_PRIOR_KNOWLEDGE)
                start()
            }
            repeat(4) { server.enqueue(reply("ok")) }
            val cable = Cable(server.port).apply { lay() }
            suspend fun ask() = Gemini.generate(cable.address, "my-key", GeminiTranslator.MODELS[0], "{}", timeoutMs = 700)

            assertEquals("ok", ask())
            cable.cut()
            try {
                ask()
                fail("the connection is dead")
            } catch (e: InterruptedIOException) {
                // Nobody told the app that it is.
            }
            assertEquals("ok", ask())
            assertEquals("ok", ask())
        } finally {
            Gemini.http = normal
        }
    }

    @Test
    fun prepareFallsBackWhenAModelIsUnavailable() = runBlocking {
        server.enqueue(error(404, "models/gemini-3.5-flash-lite is not found"))
        server.enqueue(reply("សួស្តី"))
        val t = translator()
        t.prepare {}
        assertEquals("gemini-flash-latest", t.modelId)
        takeJson()
        val (path, body) = takeJson()
        assertEquals("/v1beta/models/gemini-flash-latest:generateContent", path)
        assertEquals("low", body.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel"))
    }

    @Test
    fun prepareDropsTheThinkingLevelWhenTheModelRejectsIt() = runBlocking {
        server.enqueue(error(404, "not found"))
        server.enqueue(error(400, "Thinking level is not supported for this model."))
        server.enqueue(reply("សួស្តី"))
        translator().prepare {}
        takeJson()
        takeJson()
        val (_, body) = takeJson()
        assertFalse(body.getJSONObject("generationConfig").has("thinkingConfig"))
    }

    @Test
    fun wrongKeyFailsWithGooglesMessage() {
        server.enqueue(error(400, "API key not valid. Please pass a valid API key."))
        val e = assertThrows(GeminiException::class.java) { runBlocking { translator().prepare {} } }
        assertEquals("API key not valid. Please pass a valid API key.", e.message)
    }

    @Test
    fun rateLimitReportsTheRetryDelay() {
        server.enqueue(
            MockResponse().setResponseCode(429).setBody(
                """{"error":{"code":429,"message":"Quota exceeded","status":"RESOURCE_EXHAUSTED","details":[
                {"@type":"type.googleapis.com/google.rpc.QuotaFailure"},
                {"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"17.5s"}]}}""",
            ),
        )
        val e = assertThrows(RateLimitedException::class.java) { runBlocking { translator().translate("hi") } }
        assertEquals(17_500L, e.retryAfterMs)
    }

    private fun prepared(): GeminiTranslator {
        server.enqueue(reply("សួស្តី"))
        return translator().also { runBlocking { it.prepare {} } }.also { takeJson() }
    }

    @Test
    fun theSecondModelStepsInWhileTheFirstIsOutOfQuota() = runBlocking {
        val t = prepared()
        server.enqueue(error(429, "Quota exceeded").setHeader("Retry-After", "20"))
        server.enqueue(reply("ពីរ"))
        assertEquals("ពីរ", t.translate("two"))
        assertTrue(takeJson().first.contains("gemini-3.5-flash-lite"))
        assertTrue(takeJson().first.contains("gemini-flash-latest"))

        now = 10_000 // The first model still rests: it isn't asked in vain.
        server.enqueue(reply("បី"))
        assertEquals("បី", t.translate("three"))
        assertTrue(takeJson().first.contains("gemini-flash-latest"))

        now = 20_001
        server.enqueue(reply("បួន"))
        assertEquals("បួន", t.translate("four"))
        assertTrue(takeJson().first.contains("gemini-3.5-flash-lite"))
    }

    @Test
    fun theSecondModelStepsInWhenTheFirstIsOverloaded() = runBlocking {
        val t = prepared()
        server.enqueue(error(503, "The model is overloaded."))
        server.enqueue(reply("ពីរ"))
        assertEquals("ពីរ", t.translate("two"))
    }

    @Test
    fun whenBothAreOutOfQuotaTheShorterWaitCounts() {
        val t = prepared()
        server.enqueue(error(429, "Quota").setHeader("Retry-After", "40"))
        server.enqueue(error(429, "Quota").setHeader("Retry-After", "15"))
        val e = assertThrows(RateLimitedException::class.java) { runBlocking { t.translate("two") } }
        assertEquals(15_000L, e.retryAfterMs)
    }

    @Test
    fun draftsDoNotUseTheSecondModel() {
        val t = prepared()
        server.enqueue(error(429, "Quota").setHeader("Retry-After", "40"))
        assertThrows(RateLimitedException::class.java) { runBlocking { t.translate("two", draft = true) } }
        takeJson()
        now = 5_000
        val e = assertThrows(RateLimitedException::class.java) { runBlocking { t.translate("two more", draft = true) } }
        assertEquals(35_000L, e.retryAfterMs)
        assertEquals(2, server.requestCount) // The second draft wasn't even sent.
    }

    @Test
    fun captionsShareOneConnection() = runBlocking {
        val t = prepared()
        repeat(3) {
            server.enqueue(reply("ok"))
            t.translate("sentence $it")
        }
        assertEquals(listOf(1, 2, 3), List(3) { server.takeRequest().sequenceNumber })
    }

    @Test
    fun cancellingStopsTheRequest() = runBlocking {
        val t = prepared()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch(Dispatchers.Default) { t.translate("never mind") }
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS) != null)
        withTimeout(2_000) { job.cancelAndJoin() }
    }

    private fun userText(body: JSONObject) =
        body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text")

    @Test
    fun thaiLettersInKhmerAreCorrected() = runBlocking {
        val t = prepared()
        server.enqueue(reply("ខ្ញុំចង់ទៅ ตลาด។"))
        server.enqueue(reply("ខ្ញុំចង់ទៅផ្សារ។"))
        assertEquals("ខ្ញុំចង់ទៅផ្សារ។", t.translate("I want to go to the market."))
        takeJson()
        val (path, body) = takeJson()
        assertTrue(path, "gemini-3.5-flash-lite" in path)
        val question = userText(body)
        assertTrue(question, "I want to go to the market.\n\n" in question)
        assertTrue(question, question.endsWith("Correct this caption:\nខ្ញុំចង់ទៅ ตลาด។"))
        assertTrue(body.getJSONObject("systemInstruction").toString().contains("all in Khmer script"))

        // Without an answer, and in drafts, which are soon replaced, the letters are.
        server.enqueue(reply("ខ្ញុំចង់ទៅ ตลาด។"))
        server.enqueue(error(500, "Internal error"))
        server.enqueue(reply("I can't do that."))
        assertEquals("ខ្ញុំចង់ទៅ តលាត។", t.translate("I want to go to the market."))
        repeat(3) { takeJson() }
        server.enqueue(reply("ខ្ញុំចង់ទៅ ตลาด"))
        assertEquals("ខ្ញុំចង់ទៅ តលាត", t.translate("I want to go to the", draft = true))
        takeJson()
        assertEquals(7, server.requestCount)

        // A slow answer isn't worth the wait.
        server.enqueue(reply("ខ្ញុំចង់ទៅ ตลาด។"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val start = System.nanoTime()
        assertEquals("ខ្ញុំចង់ទៅ តលាត។", t.translate("I want to go to the market."))
        assertTrue(System.nanoTime() - start < 5_000_000_000)
    }

    @Test
    fun otherLettersStayWhereTheyBelong() = runBlocking {
        val thai = TargetLanguage("th", "th", "th")
        server.enqueue(reply("ฉันอยากไปตลาด"))
        assertEquals("ฉันอยากไปตลาด", translator(thai).translate("I want to go to the market"))
        val ownWords = TranslationStyle(terms = TranslationStyle.parseTerms("Thai Rath = ไทยรัฐ"))
        server.enqueue(reply("សារព័ត៌មាន ไทยรัฐ"))
        assertEquals("the user wants them", "សារព័ត៌មាន ไทยรัฐ", translator(style = ownWords).translate("The Thai Rath newspaper"))
        assertEquals(2, server.requestCount)
    }

    /** Gemini Live has only shown that the key works for its own model. */
    @Test
    fun theFirstCorrectionFindsOutWhichModelTheKeyCanUse() = runBlocking {
        val key = GeminiTranslator.Key()
        val corrector = KhmerCorrector("my-key", key, server.url("/").toString().trimEnd('/')) { now }
        server.enqueue(error(404, "models/gemini-3.5-flash-lite is not found"))
        server.enqueue(reply("បាទ។"))
        assertEquals("បាទ។", corrector.correct("บาท។", ""))
        repeat(2) { takeJson() }
        assertTrue(key.isChecked)
        server.enqueue(reply("ពេល។"))
        assertEquals("ពេល។", corrector.correct("เพล។", "Time."))
        val (path, body) = takeJson()
        assertTrue(path, "gemini-flash-latest" in path)
        assertTrue(userText(body).startsWith("What the voice was translating"))

        val unknown = GeminiTranslator.Key()
        server.enqueue(error(429, "Quota").setHeader("Retry-After", "20"))
        val e = assertThrows(RateLimitedException::class.java) {
            runBlocking { KhmerCorrector("my-key", unknown, server.url("/").toString().trimEnd('/')) { now }.correct("บาท។", "") }
        }
        assertEquals(20_000L, e.retryAfterMs)
        takeJson()
        server.enqueue(reply("បាទ។")) // The other model has limits of its own.
        KhmerCorrector("my-key", unknown, server.url("/").toString().trimEnd('/')) { now }.correct("บาท។", "")
        assertTrue(takeJson().first.contains("gemini-flash-latest"))
    }

    @Test
    fun theUsersWishesReachTheModel() {
        val style = TranslationStyle(
            topic = "a cooking show", tone = Tone.POLITE,
            terms = TranslationStyle.parseTerms("Phnom Penh = ភ្នំពេញ\n\n  Kubernetes \nphnom penh = other\nfish sauce=> ទឹកត្រី"),
        )
        val body = JSONObject(translator(style = style).buildRequest(GeminiTranslator.MODELS[0], "yes", emptyList(), VoiceType.WOMAN))
        val instruction = body.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(instruction, instruction.contains("The speech comes from: a cooking show."))
        assertTrue(instruction, instruction.contains("polite, formal language"))
        assertTrue(instruction, instruction.contains("Always translate \"Phnom Penh\" as \"ភ្នំពេញ\", \"fish sauce\" as \"ទឹកត្រី\"."))
        assertTrue(instruction, instruction.contains("Keep these untranslated and spelled like this: \"Kubernetes\"."))
        val user = body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text")
        assertEquals("The speaker sounds like a woman.\nTranslate this caption:\nyes", user)
        assertEquals("", TranslationStyle().rules("Khmer"))
    }

    /** They stay the same when the user changes the language, so they may be in the one from before. */
    @Test
    fun theUsersWordsFitAnyLanguage() {
        val style = TranslationStyle(terms = TranslationStyle.parseTerms("boss = លោកនាយក\nVercel = Vercel\nAngkor Wat"))
        val khmer = style.rules("Khmer")
        assertTrue(khmer, khmer.startsWith("Always translate \"boss\" as \"លោកនាយក\". "))
        assertTrue(khmer, khmer.contains("a word of another language, use the Khmer word for it instead."))
        assertTrue(khmer, khmer.endsWith("Keep these untranslated and spelled like this: \"Vercel\", \"Angkor Wat\"."))
        assertTrue(style.rules("Thai").contains("use the Thai word for it instead."))
        val names = TranslationStyle(terms = TranslationStyle.parseTerms("Angkor Wat"))
        assertEquals("Keep these untranslated and spelled like this: \"Angkor Wat\".", names.rules("Thai"))
    }

    @Test
    fun theNextLanguageKnowsAllAboutTheKey() = runBlocking {
        val key = GeminiTranslator.Key()
        fun into(tag: String) = GeminiTranslator(
            "my-key", "English (US)", TargetLanguage(tag, tag, tag), server.url("/").toString().trimEnd('/'), key = key,
        ) { now }
        val khmer = into("km")
        assertFalse(key.isChecked)
        server.enqueue(reply("សួស្តី"))
        khmer.prepare {}
        assertTrue(key.isChecked)
        server.enqueue(error(429, "Quota exceeded").setHeader("Retry-After", "20"))
        server.enqueue(reply("ពីរ"))
        khmer.translate("two")
        repeat(3) { takeJson() }

        now = 10_000 // The first model still rests, whatever the language.
        server.enqueue(reply("สาม"))
        assertEquals("สาม", into("th").translate("three"))
        assertTrue(takeJson().first.contains("gemini-flash-latest"))
    }

    @Test
    fun rateLimitDuringPrepareStillAcceptsTheKey() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"code":429,"message":"Quota"}}"""))
        val t = translator()
        t.prepare {}
        assertEquals("gemini-3.5-flash-lite", t.modelId)
    }

    @Test
    fun parsesRepliesAndErrors() {
        val withThoughts = """{"candidates":[{"content":{"parts":[{"text":"plan","thought":true},{"text":" Bonjour "}]}}]}"""
        assertEquals("Bonjour", Gemini.parseText(withThoughts))
        val blocked = assertThrows(java.io.IOException::class.java) {
            Gemini.parseText("""{"promptFeedback":{"blockReason":"SAFETY"}}""")
        }
        assertTrue(blocked.message!!.contains("SAFETY"))
        assertNull(Gemini.parseRetryDelayMs("""{"error":{"code":429}}"""))
        assertNull(Gemini.parseError("not json"))
    }

    @Test
    fun onlyKhmerGetsTheSpacingRule() {
        val french = TargetLanguage("fr", "fr", "fr")
        val body = JSONObject(translator(french).buildRequest(GeminiTranslator.MODELS[0], "hello", emptyList()))
        val instruction = body.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(instruction.contains("into French"))
        assertFalse(instruction.contains("Khmer"))
    }
}
