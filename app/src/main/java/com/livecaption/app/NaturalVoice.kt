package com.livecaption.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Which of Gemini's voices speaks the translation. */
enum class VoiceChoice {
    /** Like the person speaking. */
    AUTO,
    WOMAN,
    MAN,
    ;

    /** Gemini Live imitates every speaker by itself, unless it is given one of Google's preset voices. */
    val livePreset: String? get() = if (this == AUTO) null else presetFor(VoiceType.UNKNOWN)

    /** The preset voice for a sentence said by someone who sounds like [speaker]. */
    fun presetFor(speaker: VoiceType): String = when {
        this == MAN || (this == AUTO && speaker == VoiceType.MAN) -> "Charon"
        this == AUTO && speaker == VoiceType.CHILD -> "Leda"
        else -> "Kore"
    }

    companion object {
        fun fromName(name: String?): VoiceChoice = entries.firstOrNull { it.name == name } ?: AUTO
    }
}

/** Turns text into speech. */
fun interface SpeechSource {
    /** Passes [text], spoken by [voice], to [onAudio] piece by piece (any thread) and returns when it is complete. */
    suspend fun speak(text: String, voice: String, onAudio: (ByteArray) -> Unit)
}

/** Gemini's text-to-speech model, using the user's own API key. */
class GeminiSpeech(private val apiKey: String, private val baseUrl: String = Gemini.BASE_URL) : SpeechSource {

    /** The audio is 16-bit mono PCM at [SAMPLE_RATE]. */
    override suspend fun speak(text: String, voice: String, onAudio: (ByteArray) -> Unit) {
        val url = "$baseUrl/v1beta/models/$MODEL:streamGenerateContent?alt=sse"
        val call = Gemini.http.newCall(Gemini.request(url, apiKey, requestBody(text, voice)))
        call.timeout().timeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        call.await { response ->
            Gemini.check(response)
            val lines = response.body!!.source()
            var received = false
            while (true) {
                val line = lines.readUtf8Line() ?: break
                if (!line.startsWith(EVENT)) continue // Events are separated by empty lines.
                for (audio in parseAudio(line.substring(EVENT.length))) {
                    received = true
                    onAudio(audio)
                }
            }
            if (!received) throw GeminiException(200, "Gemini returned no speech")
        }
    }

    companion object {
        const val MODEL = "gemini-3.8-flash-lite-tts"
        const val SAMPLE_RATE = 24_000
        private const val TIMEOUT_MS = 30_000L
        private const val EVENT = "data:"

        fun requestBody(text: String, voice: String): String {
            val speech = JSONObject().put("voiceConfig", JSONObject().put("voice", voice))
            return JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text))),
                    ),
                )
                .put(
                    "generationConfig",
                    JSONObject().put("responseModalities", JSONArray().put("AUDIO")).put("speechConfig", speech),
                )
                .toString()
        }

        private fun parseAudio(event: String): List<ByteArray> {
            val parts = JSONObject(event).optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts") ?: return emptyList()
            return (0 until parts.length()).mapNotNull { i ->
                parts.optJSONObject(i)?.optJSONObject("inlineData")?.optString("data")
                    ?.takeIf { it.isNotEmpty() }?.let { Base64.getMimeDecoder().decode(it) }
            }
        }
    }
}

/**
 * Speaks translated sentences with Gemini's natural voices. The next sentence is prepared while
 * the current one plays, so there is no gap between them. When Gemini can't speak (no connection,
 * or the key's limit for speech is reached), the phone's own voice takes over for a while.
 */
class NaturalVoice(
    private val scope: CoroutineScope,
    private val source: SpeechSource,
    private val player: AudioSink,
    private val clock: () -> Long,
    /** The phone's own voice, if there is one. */
    private val phone: () -> TranslationVoice?,
    /** Whether there is any point in asking Gemini. */
    private val online: () -> Boolean = { true },
    /** Gemini doesn't speak for now; called the first time. */
    private val onUnavailable: (Exception) -> Unit = {},
) : TranslationVoice {
    var choice = VoiceChoice.AUTO

    /** Speed chosen by the user (1 = normal). */
    var baseSpeed = 1f

    private class Sentence(val text: String, val voice: VoiceType)

    /** A sentence on its way: [audio] is closed when it is complete, with a cause if it failed. */
    private class Prepared(val sentence: Sentence, val audio: Channel<ByteArray>, val request: Job?)

    private val time = SpeakingTime()
    private val queue = SpeechQueue<Sentence> { time.of(it.text) }
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Being prepared while another one plays. */
    private var upNext: Sentence? = null
    private var restingUntil = Long.MIN_VALUE
    private var failures = 0

    /** When the phone's voice will be done with the sentence it took over. */
    private var phoneBusyUntil = 0L
    private var job = start()

    override var isSpeaking = false
        private set

    override fun speak(text: String, voice: VoiceType, hurry: Float) {
        if (text.isBlank()) return
        queue.add(Sentence(text, voice))
        wake.trySend(Unit)
        val playing = maxOf(player.backlogMs(), phoneBusyUntil - clock())
        queue.trim(playing + (upNext?.let { time.of(it.text) } ?: 0))
    }

    override fun stop() {
        job.cancel()
        queue.clear()
        upNext = null
        isSpeaking = false
        player.flush()
        phone()?.stop()
        job = start()
    }

    override fun close() = job.cancel()

    private fun start(): Job = scope.launch {
        val ready = Channel<Prepared>(Channel.RENDEZVOUS)
        launch {
            while (true) {
                val next = queue.next()
                if (next == null) {
                    wake.receive()
                    continue
                }
                upNext = next
                ready.send(prepare(next)) // Returns when it is this sentence's turn.
                if (upNext === next) upNext = null
            }
        }
        for (next in ready) {
            isSpeaking = true
            play(next)
            isSpeaking = false
        }
    }

    private fun CoroutineScope.prepare(sentence: Sentence): Prepared {
        val audio = Channel<ByteArray>(Channel.UNLIMITED)
        if (clock() < restingUntil || !online()) {
            audio.close()
            return Prepared(sentence, audio, null)
        }
        val request = launch {
            try {
                source.speak(sentence.text, choice.presetFor(sentence.voice)) { audio.trySend(it) }
                audio.close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                rest(e)
                audio.close(e)
            }
        }
        return Prepared(sentence, audio, request)
    }

    private suspend fun play(next: Prepared) {
        val text = next.sentence.text
        var piece = receive(next)
        val others = upNext?.takeIf { it !== next.sentence }?.let { time.of(it.text) } ?: 0
        val hurry = queue.speed(others)
        if (piece == null) return speakWithPhone(next.sentence, hurry)
        player.setSpeed((baseSpeed * hurry).coerceAtMost(MAX_SPEED))
        var bytes = 0L
        while (piece != null) {
            player.enqueue(piece)
            bytes += piece.size
            piece = receive(next)
        }
        time.learn(text, bytes / 2 * 1000 / GeminiSpeech.SAMPLE_RATE)
        // The next sentence follows as soon as this one is almost over.
        while (player.backlogMs() > LEAD_MS) delay(POLL_MS)
    }

    /** The next piece of speech; null at the end, or when it doesn't come in time. */
    private suspend fun receive(from: Prepared): ByteArray? {
        withTimeoutOrNull(MAX_WAIT_MS) { from.audio.receiveCatching() }?.let { return it.getOrNull() }
        from.request?.cancel()
        rest(SocketTimeoutException("Gemini's voice takes too long"))
        return null
    }

    private suspend fun speakWithPhone(sentence: Sentence, hurry: Float) {
        val voice = phone() ?: return
        while (player.backlogMs() > 0) delay(POLL_MS)
        val expectedMs = (time.of(sentence.text) / hurry).toLong()
        phoneBusyUntil = clock() + expectedMs
        voice.speak(sentence.text, sentence.voice, hurry)
        // A phone voice that never reports its end must not silence everything after it.
        withTimeoutOrNull(expectedMs * 3 + MAX_WAIT_MS) { while (voice.isSpeaking) delay(POLL_MS) }
        phoneBusyUntil = 0
    }

    /** Leaves Gemini alone for a while after a failure; longer each time it refuses. */
    private fun rest(e: Exception) {
        if (e is GeminiException && e.code == 200) return // Only this sentence can't be spoken.
        if (e !is RateLimitedException && isTransient(e)) {
            restingUntil = clock() + AFTER_HICCUP_MS
            return
        }
        val pause = AFTER_REFUSAL_MS shl failures.coerceAtMost(5)
        restingUntil = clock() + maxOf(pause, (e as? RateLimitedException)?.retryAfterMs ?: 0)
        if (failures++ == 0) onUnavailable(e)
    }

    private companion object {
        /** A sentence whose speech takes longer to come is left to the phone's voice. */
        const val MAX_WAIT_MS = 4_000L
        const val LEAD_MS = 150L
        const val POLL_MS = 40L
        const val MAX_SPEED = 2f
        const val AFTER_HICCUP_MS = 5_000L

        /** Doubles with every refusal, up to half an hour. */
        const val AFTER_REFUSAL_MS = 60_000L
    }
}
