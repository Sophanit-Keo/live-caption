package com.livecaption.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Decides what to translate and when. Finished sentences always win: a translation of the
 * sentence in progress (a draft) is cancelled for them. Sentences that had to wait are merged
 * into one request for engines that can handle it. The last few results are passed along as
 * context. Failed connections are tried again before a sentence is given up.
 *
 * Not thread-safe: create it, and call [submitPartial]/[submitFinal], on [scope]'s single thread.
 */
class TranslationPipeline(
    scope: CoroutineScope,
    private val translator: TextTranslator,
    private val clock: () -> Long,
    private val listener: Listener,
) {
    interface Listener {
        fun onPartialTranslation(text: String)
        fun onFinalTranslation(line: TranslatedLine)
        fun onRateLimited(retryAfterMs: Long) = Unit
        fun onError(e: Exception) = Unit

        /** A finished sentence that will never be translated (failed, or too stale to show). */
        fun onUntranslated(text: String) = Unit
    }

    private class Sentence(val text: String, val voice: VoiceType)

    private val finals = ArrayDeque<Sentence>()
    private var partial: Sentence? = null
    private var draft: Deferred<Result<String>>? = null
    private var lastDraftAt = LONG_AGO

    /** Nothing is sent before [blockedUntil], and no drafts before [savingUntil]. */
    private var blockedUntil = LONG_AGO
    private var savingUntil = LONG_AGO
    private var failures = 0
    private val history = ArrayDeque<TranslatedLine>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val job = scope.launch { coroutineScope { run() } }

    /** The sentence in progress now reads [text]. */
    fun submitPartial(text: String, voice: VoiceType = VoiceType.UNKNOWN) {
        partial = Sentence(text, voice)
        wake.trySend(Unit)
    }

    fun submitFinal(text: String, voice: VoiceType = VoiceType.UNKNOWN) {
        finals.addLast(Sentence(text, voice))
        partial = null
        wake.trySend(Unit)
    }

    fun close() = job.cancel()

    private suspend fun CoroutineScope.run() {
        while (true) {
            val now = clock()
            when {
                now < blockedUntil -> sleep(blockedUntil - now)
                finals.isNotEmpty() -> translateFinals()
                draft != null -> showDraft()
                else -> startDraft(now)
            }
        }
    }

    private suspend fun translateFinals() {
        draft?.cancel()
        draft = null
        // Stale sentences are not worth showing late: keep what is waiting short.
        while (finals.size > 1 && finals.sumOf { it.text.length + 1 } > MAX_WAITING_CHARS) {
            listener.onUntranslated(finals.removeFirst().text)
        }
        val batch = if (translator.mergesSentences) finals.toList() else listOf(finals.first())
        val text = batch.joinToString(" ") { it.text }
        val voice = batch.map { it.voice }.distinct().singleOrNull() ?: VoiceType.UNKNOWN
        try {
            val result = translator.translate(text, history.toList(), voice)
            failures = 0
            repeat(batch.size) { finals.removeFirst() }
            if (result.isBlank()) {
                batch.forEach { listener.onUntranslated(it.text) }
            } else {
                val line = TranslatedLine(text, result, batch.size)
                history.addLast(line)
                while (history.size > CONTEXT_LINES) history.removeFirst()
                listener.onFinalTranslation(line)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RateLimitedException) {
            // Keep the sentences: they are sent after the pause, together with newer ones.
            val wait = e.retryAfterMs.coerceIn(MIN_BACKOFF_MS, MAX_BACKOFF_MS)
            blockedUntil = clock() + wait
            savingUntil = blockedUntil + SAVING_MS
            listener.onRateLimited(wait)
        } catch (e: Exception) {
            if (isTransient(e) && failures < RETRY_AFTER_MS.size) {
                blockedUntil = clock() + RETRY_AFTER_MS[failures++]
                return
            }
            failures = 0
            repeat(batch.size) { listener.onUntranslated(finals.removeFirst().text) }
            listener.onError(e)
        }
    }

    /** Translates the sentence in progress, if it is long enough and time for it. */
    private suspend fun CoroutineScope.startDraft(now: Long) {
        val current = partial
        val interval = translator.partialIntervalMs
        if (current == null || interval == null || wordCount(current.text) < translator.minPartialWords) return wake.receive()
        val wait = maxOf(lastDraftAt + interval, savingUntil) - now
        if (wait > 0) return sleep(wait)
        partial = null
        lastDraftAt = now
        val context = history.toList()
        draft = async {
            try {
                Result.success(translator.translate(current.text, context, current.voice, draft = true))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }.also { it.invokeOnCompletion { wake.trySend(Unit) } }
    }

    /** Waits for the draft and shows it, unless a finished sentence comes in between. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun showDraft() {
        val current = draft ?: return
        if (!current.isCompleted) return wake.receive()
        draft = null
        val result = current.getCompleted()
        result.getOrNull()?.takeIf { it.isNotBlank() }?.let(listener::onPartialTranslation)
        // Other failures are harmless: the finished sentence follows.
        if (result.exceptionOrNull() is RateLimitedException) savingUntil = clock() + SAVING_MS
    }

    private suspend fun sleep(ms: Long) {
        withTimeoutOrNull(ms) { wake.receive() }
    }

    /** Words, or about as many for Chinese and Japanese, which are written without spaces between them. */
    private fun wordCount(text: String): Int =
        text.split(' ').count { it.isNotBlank() } +
            text.count { Character.isIdeographic(it.code) || it in '\u3040'..'\u30FF' } / 2

    companion object {
        const val CONTEXT_LINES = 3
        const val MAX_WAITING_CHARS = 600
        const val MIN_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 60_000L

        /** After hitting a rate limit, requests are kept for finished sentences this long. */
        const val SAVING_MS = 60_000L

        /** Pauses before trying again after a failed connection or an overloaded service. */
        private val RETRY_AFTER_MS = longArrayOf(500, 1_500, 4_000)
        private const val LONG_AGO = Long.MIN_VALUE / 2
    }
}
