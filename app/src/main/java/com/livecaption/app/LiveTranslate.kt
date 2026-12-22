package com.livecaption.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.Base64

/**
 * One connection to Gemini Live Translate: streams 16 kHz speech in and receives translated
 * speech (24 kHz PCM) plus transcripts of both sides. Callbacks arrive on OkHttp's thread.
 */
class LiveTranslateSession(
    private val client: OkHttpClient,
    private val url: String,
    private val targetLanguage: String,
    private val listener: Listener,
    /** Optional guidance for the interpreter, e.g. what is being watched. */
    private val systemInstruction: String? = null,
    private val model: Model = MODELS.first(),
    /** One of Google's preset voices for everything, or null to imitate each speaker's voice. */
    private val voiceName: String? = null,
) : WebSocketListener() {

    /** A Live Translate model, and whether it can speak with [presetVoices]. */
    data class Model(val id: String, val presetVoices: Boolean)

    interface Listener {
        fun onReady(session: LiveTranslateSession)
        fun onInputTranscript(session: LiveTranslateSession, text: String, interim: Boolean)
        fun onOutputTranscript(session: LiveTranslateSession, text: String)
        fun onAudio(session: LiveTranslateSession, pcm: ByteArray, sampleRate: Int)
        fun onTurnComplete(session: LiveTranslateSession)
        fun onInterrupted(session: LiveTranslateSession)
        fun onGoAway(session: LiveTranslateSession, timeLeftMs: Long)

        /** [error] is null when we closed it ourselves. */
        fun onClosed(session: LiveTranslateSession, error: String?, wasReady: Boolean)
    }

    @Volatile var isReady = false
        private set

    /** The connection itself failed (no network, or it was cut off): Google didn't refuse anything. */
    @Volatile var unreachable = false
        private set

    @Volatile private var closedByUs = false
    @Volatile private var finished = false
    private var socket: WebSocket? = null
    private val early = ArrayDeque<String>()

    fun start() {
        socket = client.newWebSocket(Request.Builder().url(url).build(), this)
    }

    /** Sends 16-bit little-endian mono PCM at 16 kHz; audio sent before the session is ready is buffered briefly. */
    fun sendAudio(pcm: ByteArray) {
        val message = JSONObject().put(
            "realtimeInput",
            JSONObject().put("audio", JSONObject().put("data", Base64.getEncoder().encodeToString(pcm)).put("mimeType", INPUT_MIME)),
        ).toString()
        synchronized(early) {
            if (!isReady) {
                early.addLast(message)
                while (early.size > MAX_EARLY_CHUNKS) early.removeFirst()
                return
            }
        }
        socket?.send(message)
    }

    /**
     * The audio stops for a while (captions paused): lets Gemini translate what it still holds.
     * Sending audio again reopens the stream.
     */
    fun endAudioStream() {
        if (isReady) socket?.send(JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)).toString())
    }

    fun close() {
        closedByUs = true
        socket?.close(1000, null)
    }

    fun setupMessage(): String {
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "translationConfig",
                JSONObject().put("targetLanguageCode", targetLanguage).put("echoTargetLanguage", false),
            )
        if (voiceName != null && model.presetVoices) {
            val voice = JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName))
            generationConfig.put("speechConfig", JSONObject().put("voiceConfig", voice))
        }
        val setup = JSONObject()
            .put("model", "models/${model.id}")
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("generationConfig", generationConfig)
        if (!systemInstruction.isNullOrBlank()) {
            setup.put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
        }
        return JSONObject().put("setup", setup).toString()
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        webSocket.send(setupMessage())
    }

    // The service sends JSON in binary frames.
    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())

    override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

    private fun handle(text: String) {
        val message = try {
            JSONObject(text)
        } catch (e: Exception) {
            return
        }
        if (message.has("setupComplete")) {
            synchronized(early) {
                early.forEach { socket?.send(it) }
                early.clear()
                isReady = true // Only now, so that newer audio can't overtake it.
            }
            listener.onReady(this)
        }
        message.optJSONObject("serverContent")?.let(::handleContent)
        message.optJSONObject("goAway")?.let { listener.onGoAway(this, parseDurationMs(it.opt("timeLeft"))) }
    }

    private fun handleContent(content: JSONObject) {
        content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                val data = inline.optString("data")
                if (data.isEmpty()) continue
                listener.onAudio(this, Base64.getMimeDecoder().decode(data), parseSampleRate(inline.optString("mimeType")))
            }
        }
        content.optJSONObject("interimInputTranscription")?.optString("text")?.let {
            listener.onInputTranscript(this, it, interim = true)
        }
        content.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
            listener.onInputTranscript(this, it, interim = false)
        }
        content.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
            listener.onOutputTranscript(this, it)
        }
        if (content.optBoolean("interrupted")) listener.onInterrupted(this)
        if (content.optBoolean("turnComplete")) listener.onTurnComplete(this)
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        finish(if (closedByUs) null else closeReason(code, reason))
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        finish(if (closedByUs) null else closeReason(code, reason))
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        val error = when {
            closedByUs -> null
            response != null -> "Gemini Live refused the connection (HTTP ${response.code})" +
                (runCatching { response.body?.string() }.getOrNull()?.let { Gemini.parseError(it) }?.let { ": $it" } ?: "")
            else -> {
                unreachable = true
                t.message ?: "Connection to Gemini Live failed"
            }
        }
        finish(error)
    }

    private fun finish(error: String?) {
        if (finished) return
        finished = true
        listener.onClosed(this, error, isReady)
    }

    private fun closeReason(code: Int, reason: String) =
        reason.takeIf { it.isNotBlank() } ?: "Gemini Live closed the connection (code $code)"

    companion object {
        /** Tried in order. Gemini 4 starts speaking in about half the time of its predecessor. */
        val MODELS = listOf(
            Model("gemini-4-live-translate", presetVoices = true),
            Model("gemini-3.5-live-translate-preview", presetVoices = false),
        )
        const val ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val INPUT_MIME = "audio/pcm;rate=16000"
        const val OUTPUT_SAMPLE_RATE = 24_000

        /** Five seconds of 100 ms chunks: speech during a slow (re)connection is translated a little late. */
        private const val MAX_EARLY_CHUNKS = 50

        fun parseSampleRate(mimeType: String): Int =
            Regex("rate=(\\d+)").find(mimeType)?.groupValues?.get(1)?.toIntOrNull() ?: OUTPUT_SAMPLE_RATE

        /** Protobuf JSON durations look like "12.5s"; an object form {seconds, nanos} is accepted too. */
        fun parseDurationMs(value: Any?): Long = when (value) {
            is String -> value.removeSuffix("s").toDoubleOrNull()?.let { (it * 1000).toLong() } ?: 0L
            is JSONObject -> value.optLong("seconds") * 1000 + value.optLong("nanos") / 1_000_000
            is Number -> value.toLong() * 1000
            else -> 0L
        }
    }
}

/**
 * Keeps a Gemini Live Translate session running for as long as captions are on: Google ends
 * each connection after an hour (announced by a GoAway message), so a new session is opened in
 * advance and audio switches over once it is ready. Dropped connections are retried, and speech
 * heard meanwhile is kept for the new one. A model this key can't use is replaced by the next.
 * Every method and callback runs on [scope]'s thread, except [sendAudio].
 */
class LiveTranslator(
    private val scope: CoroutineScope,
    private val sessionFactory: (LiveTranslateSession.Listener, LiveTranslateSession.Model) -> LiveTranslateSession,
    private val events: Events,
    private val pauseClosesAfterMs: Long = PAUSE_CLOSES_AFTER_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    interface Events {
        fun onConnected()
        fun onReconnecting()
        fun onInputTranscript(text: String, interim: Boolean)
        fun onOutputTranscript(text: String)
        fun onAudio(pcm: ByteArray, sampleRate: Int)
        fun onTurnComplete()
        fun onInterrupted()

        /** The session cannot work (for example a wrong key or no quota); captions should stop. */
        fun onFatal(message: String)
    }

    @Volatile private var active: LiveTranslateSession? = null
    private var standby: LiveTranslateSession? = null
    private val retiring = mutableSetOf<LiveTranslateSession>()
    private var models = LiveTranslateSession.MODELS

    /** Why the best model can't be used, if it can't. */
    private var unavailable: String? = null
    private var everReady = false
    private var readyAt = 0L
    private var failures = 0
    private var stopped = false
    private var paused = false

    /** Settings changed while [active] was connecting. */
    private var outdated = false
    private var retryJob: Job? = null
    private var idleJob: Job? = null

    fun start() {
        active = open()
    }

    /** Audio thread. */
    fun sendAudio(pcm: ByteArray) {
        active?.sendAudio(pcm)
    }

    /**
     * No audio for a while. Google closes connections that are idle for two minutes, so a long
     * pause ends the connection, and [resume] opens a new one.
     */
    fun pause() {
        if (paused) return
        paused = true
        active?.endAudioStream()
        idleJob = scope.launch {
            delay(pauseClosesAfterMs)
            disconnect()
        }
    }

    fun resume() {
        if (!paused) return
        paused = false
        idleJob?.cancel()
        if (active == null && !stopped) {
            events.onReconnecting()
            active = open()
        }
    }

    /** Settings changed: opens a session with the new ones and switches over without a gap. */
    fun renew() {
        if (paused) return disconnect()
        if (active?.isReady != true) {
            outdated = true
            return
        }
        standby?.close()
        standby = open()
    }

    fun stop() {
        stopped = true
        idleJob?.cancel()
        disconnect()
        retiring.forEach { it.close() }
        retiring.clear()
    }

    private fun disconnect() {
        retryJob?.cancel()
        listOfNotNull(active, standby).forEach { it.close() }
        active = null
        standby = null
    }

    private fun create(): LiveTranslateSession = sessionFactory(listener, models.first())

    private fun open(): LiveTranslateSession = create().also { it.start() }

    private fun handleReady(session: LiveTranslateSession) {
        if (session === standby) {
            // Switch audio to the new session; let the old one finish speaking, then close it.
            val old = active
            active = session
            standby = null
            if (old != null) {
                old.endAudioStream()
                retiring += old
                scope.launch {
                    delay(RETIRE_AFTER_MS)
                    old.close()
                }
            }
        }
        if (session === active) {
            everReady = true
            readyAt = clock()
            events.onConnected()
            if (outdated) {
                outdated = false
                renew()
            }
        }
    }

    private fun handleClosed(session: LiveTranslateSession, error: String?, wasReady: Boolean) {
        if (retiring.remove(session) || stopped) return
        if (session === standby) {
            standby = null // The current session keeps working until its own end.
            return
        }
        if (session !== active) return
        active = null
        if (error == null || paused) return
        standby?.let {
            // A replacement is already connecting (after a GoAway): it takes over.
            active = it
            standby = null
            return
        }
        if (models.size > 1 && UNAVAILABLE.containsMatchIn(error)) {
            if (unavailable == null) unavailable = error
            models = models.drop(1)
            if (everReady) events.onReconnecting()
            active = open()
            return
        }
        if (!everReady && !session.unreachable) {
            // The very first connection was refused: a wrong key, an unsupported language, no quota…
            events.onFatal(unavailable ?: error)
            return
        }
        if (wasReady && clock() - readyAt >= STABLE_AFTER_MS) failures = 0
        failures++
        if (failures > if (everReady) MAX_RETRIES else MAX_FIRST_RETRIES) {
            events.onFatal(unavailable ?: error)
            return
        }
        events.onReconnecting()
        val next = create().also { active = it } // Keeps what is said until it is connected.
        retryJob = scope.launch {
            delay(minOf(MAX_RETRY_DELAY_MS, 1_000L shl (failures - 1)))
            next.start()
        }
    }

    private fun handleGoAway(session: LiveTranslateSession) {
        if (session === active && standby == null && !stopped && !paused) standby = open()
    }

    private val listener = object : LiveTranslateSession.Listener {
        override fun onReady(session: LiveTranslateSession) = post { handleReady(session) }
        override fun onInputTranscript(session: LiveTranslateSession, text: String, interim: Boolean) =
            post { if (isCurrent(session)) events.onInputTranscript(text, interim) }
        override fun onOutputTranscript(session: LiveTranslateSession, text: String) =
            post { if (isCurrent(session)) events.onOutputTranscript(text) }
        override fun onAudio(session: LiveTranslateSession, pcm: ByteArray, sampleRate: Int) =
            post { if (isCurrent(session)) events.onAudio(pcm, sampleRate) }
        override fun onTurnComplete(session: LiveTranslateSession) = post { if (isCurrent(session)) events.onTurnComplete() }
        override fun onInterrupted(session: LiveTranslateSession) = post { if (isCurrent(session)) events.onInterrupted() }
        override fun onGoAway(session: LiveTranslateSession, timeLeftMs: Long) = post { handleGoAway(session) }
        override fun onClosed(session: LiveTranslateSession, error: String?, wasReady: Boolean) =
            post { handleClosed(session, error, wasReady) }
    }

    /** The new session and the one being retired may both still deliver translations. */
    private fun isCurrent(session: LiveTranslateSession) = !stopped && (session === active || session in retiring)

    private fun post(block: () -> Unit) {
        scope.launch { block() }
    }

    companion object {
        private const val MAX_RETRIES = 5

        /** Without any connection so far, captions soon say what is wrong instead. */
        private const val MAX_FIRST_RETRIES = 2
        private const val MAX_RETRY_DELAY_MS = 15_000L
        private const val RETIRE_AFTER_MS = 4_000L

        /** A connection that lasted this long was fine: the next failure is a new problem. */
        private const val STABLE_AFTER_MS = 20_000L
        private const val PAUSE_CLOSES_AFTER_MS = 60_000L

        /** Refusals that concern only this model; quotas are counted per model too. */
        private val UNAVAILABLE = Regex("not found|not supported|not available|quota", RegexOption.IGNORE_CASE)

        fun url(apiKey: String) = "${LiveTranslateSession.ENDPOINT}?key=$apiKey"

        /**
         * Translation guidance from what the user is watching, their own words and the tone they
         * chose. Live Translate only accepts guidance about the translation itself.
         */
        fun instructionFor(style: TranslationStyle, targetName: String): String? {
            val topic = style.topic.trim()
            val rules = style.rules()
            if (topic.isEmpty() && rules.isEmpty()) return null
            return buildString {
                if (topic.isNotEmpty()) append("The audio is from: $topic. ")
                append("Translate it into natural spoken $targetName, keeping names and specialist terms accurate.")
                if (rules.isNotEmpty()) append(' ').append(rules)
            }
        }
    }
}
