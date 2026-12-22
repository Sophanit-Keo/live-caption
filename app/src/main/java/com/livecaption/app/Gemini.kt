package com.livecaption.app

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Error reply from the Gemini API, or (with code 200) a reply without a usable answer. */
class GeminiException(val code: Int, message: String) : IOException(message)

/** The Gemini text API (generateContent), shared by translation and summaries. */
object Gemini {
    const val BASE_URL = "https://generativelanguage.googleapis.com"
    private const val DEFAULT_RETRY_MS = 10_000L
    private val JSON = "application/json; charset=utf-8".toMediaType()

    /** A model to use, with the thinking level that keeps it fast enough (null = model default). */
    data class Model(val id: String, val thinkingLevel: String?)

    fun requestBody(model: Model, systemInstruction: String, userText: String): String {
        val generationConfig = JSONObject()
        model.thinkingLevel?.let { generationConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", it)) }
        return JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userText))),
                ),
            )
            .put("generationConfig", generationConfig)
            .toString()
    }

    /**
     * Shared by everything that talks to Gemini, so that requests reuse one open connection:
     * opening one takes several round trips to Google, which every caption used to wait for.
     */
    @Volatile var http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS) // Each request sets its own time limit.
        .build()
        internal set

    /**
     * The next request opens a new connection. The old one can be dead after an outage, or when
     * the phone has switched to another network, without anybody noticing: OkHttp then goes on
     * using it, and one request after the other times out.
     */
    fun reconnect() {
        http = http.newBuilder().connectionPool(ConnectionPool()).build() // The old ones close after a while.
    }

    /**
     * Sends [body] to [model] and returns the reply text. Throws [RateLimitedException] or
     * [GeminiException], or another [IOException] if there is no reply within [timeoutMs].
     */
    suspend fun generate(baseUrl: String, apiKey: String, model: Model, body: String, timeoutMs: Long): String =
        parseText(post("$baseUrl/v1beta/models/${model.id}:generateContent", apiKey, body, timeoutMs))

    private suspend fun post(url: String, apiKey: String, body: String, timeoutMs: Long): String {
        val call = http.newCall(request(url, apiKey, body))
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        return call.await { response ->
            check(response)
            response.body?.string().orEmpty()
        }
    }

    fun request(url: String, apiKey: String, body: String): Request =
        Request.Builder().url(url).header("x-goog-api-key", apiKey).post(body.toRequestBody(JSON)).build()

    /** Throws the matching exception if [response] is an error. */
    fun check(response: Response) {
        if (response.isSuccessful) return
        val text = response.body?.string().orEmpty()
        if (response.code != 429) throw GeminiException(response.code, parseError(text) ?: "Gemini error (HTTP ${response.code})")
        val retry = parseRetryDelayMs(text) ?: response.header("Retry-After")?.toLongOrNull()?.times(1000) ?: DEFAULT_RETRY_MS
        throw RateLimitedException(retry, parseError(text) ?: "Gemini rate limit reached")
    }

    /**
     * Runs [call] with the first of [models] this key can use: a model that is not available
     * (404) is skipped, and a model that rejects the thinking level is retried without it.
     */
    suspend fun <T> withFallback(models: List<Model>, call: suspend (Model) -> T): Pair<Model, T> {
        var lastError: Exception? = null
        for (candidate in models) {
            var model = candidate
            while (true) {
                try {
                    return model to call(model)
                } catch (e: GeminiException) {
                    lastError = e
                    when {
                        e.code == 404 -> break
                        e.code == 400 && model.thinkingLevel != null && e.message.orEmpty().contains("thinking", true) ->
                            model = model.copy(thinkingLevel = null)
                        else -> throw e
                    }
                }
            }
        }
        throw lastError ?: IOException("No Gemini model available")
    }

    fun parseText(response: String): String {
        val json = JSONObject(response)
        val parts = json.optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
            ?: throw GeminiException(
                200,
                json.optJSONObject("promptFeedback")?.optString("blockReason")
                    ?.takeIf { it.isNotEmpty() }?.let { "Gemini blocked this text ($it)" }
                    ?: "Gemini returned no text",
            )
        return (0 until parts.length())
            .map { parts.getJSONObject(it) }
            .filterNot { it.optBoolean("thought") }
            .joinToString("") { it.optString("text") }
            .trim()
    }

    fun parseError(response: String): String? =
        try {
            JSONObject(response).getJSONObject("error").getString("message").takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }

    /** Reads `google.rpc.RetryInfo.retryDelay` (for example "17s" or "1.5s") from an error reply. */
    fun parseRetryDelayMs(response: String): Long? =
        try {
            val details = JSONObject(response).getJSONObject("error").optJSONArray("details")
            (0 until (details?.length() ?: 0))
                .mapNotNull { details!!.optJSONObject(it)?.optString("retryDelay")?.takeIf { d -> d.endsWith("s") } }
                .firstNotNullOfOrNull { it.dropLast(1).toDoubleOrNull() }
                ?.let { (it * 1000).toLong() }
        } catch (e: Exception) {
            null
        }
}

/**
 * Runs the call on OkHttp's threads, where [read] turns the response into a result.
 * Cancelling the coroutine cancels the request.
 */
suspend fun <T> Call.await(read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    fun fail(e: Throwable) {
        val answered = e is GeminiException || e is RateLimitedException
        if (e is IOException && !answered && !continuation.isCancelled) Gemini.reconnect()
        continuation.resumeWithException(e)
    }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = fail(e)

        override fun onResponse(call: Call, response: Response) =
            runCatching { response.use(read) }.fold({ continuation.resume(it) }, ::fail)
    })
}

/** Writes a summary of a transcript with Gemini. */
class Summarizer(private val apiKey: String, private val baseUrl: String = Gemini.BASE_URL) {

    /** [languageName] is the English name of the language to write in, e.g. "Khmer". */
    suspend fun summarize(transcript: Transcript, languageName: String, now: Long = System.currentTimeMillis()): TranscriptSummary {
        val body = { model: Gemini.Model -> Gemini.requestBody(model, instruction(languageName), userText(transcript)) }
        val (_, text) = Gemini.withFallback(MODELS) { model ->
            Gemini.generate(baseUrl, apiKey, model, body(model), timeoutMs = 120_000)
        }
        return TranscriptSummary(now, languageName, clean(text))
    }

    companion object {
        /** Quality matters more than speed here; Flash-Lite is the fallback. */
        val MODELS = listOf(Gemini.Model("gemini-flash-latest", "low"), Gemini.Model("gemini-3.5-flash-lite", null))

        /** Very long sessions keep their most recent part. */
        const val MAX_TRANSCRIPT_CHARS = 400_000

        fun instruction(languageName: String) = buildString {
            append("You summarize transcripts of speech captured as live captions, from videos, talks, lessons, ")
            append("meetings or conversations. The transcript was made by automatic speech recognition, so expect ")
            append("missing punctuation and misheard words; work out what was meant. ")
            append("Write everything in $languageName. ")
            append("Use exactly this layout, as plain text without Markdown (no # and no **):\n")
            append("1. A short title of at most 8 words, on the first line.\n")
            append("2. An empty line, then an overview of 2 to 4 sentences.\n")
            append("3. An empty line, then the heading \"Key points\" written in $languageName, then 3 to 8 lines ")
            append("that each start with \"• \".\n")
            append("4. Only if the speech contains decisions, tasks, deadlines or open questions: an empty line, ")
            append("the heading \"Action items\" written in $languageName, then lines that start with \"• \".\n")
            append("Speaker labels such as \"Speaker 2 (woman)\" come from automatic voice analysis and may be ")
            append("wrong; mention who said what only when it helps. ")
            append("Use only what is in the transcript. Do not invent facts, names or numbers.")
        }

        fun userText(t: Transcript): String {
            val lines = StringBuilder()
            t.lines.forEachIndexed { i, line ->
                val text = line.original.ifBlank { line.translation.orEmpty() }
                if (text.isBlank()) return@forEachIndexed
                lines.append('[').append(TranscriptFormat.formatClock(line.startMs)).append("] ")
                TranscriptFormat.speakerChange(line, t.lines.getOrNull(i - 1), TranscriptFormat::englishSpeaker)
                    ?.let { lines.append(it).append(": ") }
                lines.append(text).append('\n')
            }
            val transcript = if (lines.length > MAX_TRANSCRIPT_CHARS) lines.substring(lines.length - MAX_TRANSCRIPT_CHARS) else lines
            return buildString {
                if (t.info.topic.isNotBlank()) append("What was being watched: ").append(t.info.topic.trim()).append("\n\n")
                append("Transcript:\n").append(transcript)
            }
        }

        /** Removes Markdown the model may add anyway. */
        fun clean(text: String): String =
            text.lineSequence()
                .map { it.trimEnd().replace("**", "").replace(Regex("^#+\\s*"), "").replace(Regex("^[*-] "), "• ") }
                .joinToString("\n")
                .trim()
    }
}
