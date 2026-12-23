package com.livecaption.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.coroutines.coroutineContext

/**
 * A big model that is only needed now and then: loaded when it is first needed, and freed [keepMs]
 * after [release]. Call from [scope]'s single thread.
 */
class Standby<T : AutoCloseable>(
    private val scope: CoroutineScope,
    private val keepMs: Long = KEEP_MS,
    private val load: suspend () -> T,
) : AutoCloseable {
    /** The model, while it is loaded. */
    var loaded: T? = null
        private set
    private var loading: Deferred<Result<T>>? = null // A failure is for who waits, not for the whole scope.
    private var freeing: Job? = null

    /** Loads the model if necessary; once, however many are waiting for it. */
    suspend fun get(): T {
        freeing?.cancel()
        loaded?.let { return it }
        val job = loading ?: scope.async(start = CoroutineStart.LAZY) {
            val result = runCatching { load() }
            if (!isActive) result.getOrNull()?.close() // Not wanted any more, and [close] couldn't do it yet.
            ensureActive()
            loaded = result.getOrNull()
            result
        }.also { new ->
            loading = new
            new.invokeOnCompletion { if (loading === new) loading = null }
        }
        try {
            return job.await().getOrThrow()
        } catch (e: CancellationException) {
            coroutineContext.ensureActive()
            throw IOException("The model was closed", e) // Its loading was cancelled, not the one who waits for it.
        }
    }

    /** It isn't needed any more, at least for now. */
    fun release() {
        freeing?.cancel()
        freeing = scope.launch {
            delay(keepMs)
            close()
        }
    }

    override fun close() {
        loading?.cancel()
        loading = null
        loaded?.close()
        loaded = null
    }

    private companion object {
        /** A connection that dropped once often drops again soon. */
        const val KEEP_MS = 5 * 60_000L
    }
}

/**
 * The phone's own translator, for while Gemini can't be reached. It isn't kept loaded all the
 * time, because the Khmer model takes 0.6 GB of memory. Call from [scope]'s single thread.
 */
class PhoneTranslator(scope: CoroutineScope, private val create: () -> TextTranslator) : TextTranslator {
    private var report: (String) -> Unit = {}
    private val model = Standby(scope) {
        val translator = create()
        try {
            translator.prepare { report(it) }
        } catch (e: Throwable) {
            translator.close()
            throw e
        }
        translator
    }

    val isLoaded get() = model.loaded != null

    override val partialIntervalMs: Long? get() = model.loaded?.partialIntervalMs
    override val minPartialWords: Int get() = model.loaded?.minPartialWords ?: 1

    override suspend fun prepare(onStatus: (String) -> Unit) {
        report = onStatus
        try {
            model.get()
        } finally {
            report = {}
        }
    }

    override suspend fun translate(text: String, context: List<TranslatedLine>, voice: VoiceType, draft: Boolean): String {
        val translator = model.get()
        // Gemini gets waiting sentences together, but these models lose words that way.
        return Sentences.split(text).map { translator.translate(it, draft = draft) }.filter { it.isNotBlank() }.joinToString(" ")
    }

    /** It isn't needed any more, at least for now. */
    fun release() = model.release()

    override fun close() = model.close()
}

/**
 * Translates with Gemini, and on the phone while Gemini can't: when there is no internet, when
 * its answers take too long, or when the key's limit is reached. Gemini is then asked again from
 * time to time, and at once when Android finds a working connection. No sentence waits for these
 * tries: the phone translates it too, and the first good answer counts.
 * Call from [scope]'s single thread.
 */
class BackupTranslator(
    private val scope: CoroutineScope,
    private val gemini: TextTranslator,
    private val phone: PhoneTranslator,
    private val connection: StateFlow<Connection>,
    private val clock: () -> Long,
    private val listener: Listener,
    /** Gemini has already translated something with this key, and its model is chosen. */
    private var prepared: Boolean = false,
) : TextTranslator {

    interface Listener {
        /**
         * From now on the phone translates, because Gemini refuses to ([refusal]; with a
         * [RateLimitedException] only for a while) or can't be reached (null).
         */
        fun onPhoneTakesOver(refusal: Exception?)

        /** Gemini translates again. */
        fun onPhoneIsDone()

        /** Meanwhile there is another problem: Gemini refuses the key, or the phone's models don't load. */
        fun onProblem(e: Exception)
    }

    /** The phone translates. */
    private var offline = false

    /** The phone's models can't be used: this is just Gemini from now on. */
    private var alone = false

    /** The latest request to Gemini. */
    private var asking: Deferred<Result<String>>? = null
    private var failures = 0

    /** While the phone translates, Gemini isn't asked before both. */
    private var retryAt = LONG_AGO
    private var limitedUntil = LONG_AGO

    /** After reaching the key's limit, requests are kept for finished sentences until then. */
    private var savingUntil = LONG_AGO
    private var following: Job? = null

    override val partialIntervalMs: Long?
        get() = if (offline) phone.partialIntervalMs else gemini.partialIntervalMs.takeIf { clock() >= savingUntil }
    override val minPartialWords: Int get() = if (offline) phone.minPartialWords else gemini.minPartialWords
    override val mergesSentences: Boolean get() = !offline && gemini.mergesSentences

    /** Without a connection captions start all the same, on the phone. A key that Gemini refuses still fails here. */
    override suspend fun prepare(onStatus: (String) -> Unit) {
        following = scope.launch { connection.collectLatest(::follow) }
        val problem = try {
            if (!connection.value.exists) throw NoConnectionException()
            if (!prepared) withTimeoutOrNull(START_PATIENCE_MS) { gemini.prepare(onStatus) } ?: throw SocketTimeoutException(NO_ANSWER)
            prepared = true
            return
        } catch (e: IOException) {
            if (!isTransient(e)) throw e
            e
        }
        rest()
        takeOver()
        try {
            phone.prepare(onStatus)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw problem.apply { addSuppressed(e) }
        }
    }

    private suspend fun follow(now: Connection) {
        if (!now.exists) {
            delay(GRACE_MS) // It may only be changing from Wi-Fi to mobile data.
            takeOver()
            // Loads the models already, so that the next sentence doesn't have to wait for them.
            if (!alone) onPhone { phone.prepare {} }
            return
        }
        retryAt = LONG_AGO
        if (now.state == Connection.State.WORKING) {
            failures = 0
            delay(CHECK_MS * 2) // A sentence that is waiting asks by itself.
            if (offline && mayAsk()) {
                prepared = false
                request { "" }
            }
        }
    }

    override suspend fun translate(text: String, context: List<TranslatedLine>, voice: VoiceType, draft: Boolean): String {
        val ask = { request(draft) { gemini.translate(text, context, voice, draft) } }
        if (alone) return answerTo(ask())
        if (draft) return if (offline) phone.translate(text, draft = true) else answerTo(ask())
        while (true) {
            // The connection may be back in a moment; [follow] decides when that takes too long.
            while (!connection.value.exists && !offline) delay(CHECK_MS)
            if (offline) return race(text, ask)
            val request = ask()
            val answer = withTimeoutOrNull(PATIENCE_MS) { request.await() }
            if (answer == null) {
                takeOver()
                return race(text, ask, running = request)
            }
            val problem = answer.exceptionOrNull() ?: return answer.getOrThrow()
            when {
                problem is NoConnectionException -> continue
                // It works again in a moment: worth waiting for.
                problem is RateLimitedException && problem.retryAfterMs <= PATIENCE_MS -> throw problem
                else -> return race(text, ask, refused = isRefusal(problem))
            }
        }
    }

    /** Gemini's answer, for somebody who may stop waiting for it. */
    private suspend fun answerTo(request: Deferred<Result<String>>): String =
        try {
            request.await().getOrThrow()
        } finally {
            request.cancel()
        }

    /**
     * The phone's translation of a sentence, or Gemini's if that comes first: from the request
     * that is still [running], or from a new one as soon as Gemini may be asked again, unless it
     * [refused] this one.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun race(
        text: String,
        ask: () -> Deferred<Result<String>>,
        running: Deferred<Result<String>>? = null,
        refused: Boolean = false,
    ): String = coroutineScope {
        var request = running
        var useless = refused
        val own = async { onPhone { phone.translate(text) } }
        try {
            while (own.isActive) {
                if (request == null && !useless && mayAsk()) request = ask()
                val current = request
                select<Unit> {
                    own.onJoin {}
                    current?.onJoin?.invoke {}
                    onTimeout(CHECK_MS) {}
                }
                if (current?.isCompleted != true) continue
                val answer = current.await()
                answer.onSuccess { return@coroutineScope it }
                useless = isRefusal(answer.exceptionOrNull())
                request = null
            }
            own.await() ?: (request ?: ask()).await().getOrThrow()
        } finally {
            own.cancel()
            if (!offline) phone.release()
        }
    }

    /** Whether Gemini would answer the same again: it blocks the text, or refuses the key. */
    private fun isRefusal(e: Throwable?) = e is GeminiException && !isTransient(e)

    /** What [work] on the phone gives, or null if it fails. A phone that can't load its models isn't asked again. */
    private suspend fun <T : Any> onPhone(work: suspend () -> T): T? =
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!phone.isLoaded && !alone) {
                alone = true
                giveBack()
                listener.onProblem(e)
            }
            null
        }

    private fun mayAsk() =
        connection.value.exists && clock() >= maxOf(retryAt, limitedUntil) && asking?.isActive != true

    /**
     * Asks Gemini. What comes of it also decides who translates the next sentence, even if nobody
     * is waiting for the answer any more.
     */
    private fun request(draft: Boolean = false, send: suspend () -> String): Deferred<Result<String>> = scope.async {
        val start = clock()
        try {
            val answer = whileConnected {
                if (!prepared) {
                    gemini.prepare {}
                    prepared = true
                }
                try {
                    send()
                } catch (e: IOException) {
                    // A connection that was just cut often works again at once: ask once more if it failed quickly.
                    if (offline || !isTransient(e) || e is RateLimitedException || clock() - start > QUICK_MS) throw e
                    delay(CHECK_MS)
                    send()
                }
            }
            // A slow answer is better than none, but not worth waiting for every time.
            if (clock() - start <= PATIENCE_MS) reached() else rest()
            Result.success(answer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(e, draft)
            // The pipeline would also keep the phone from translating drafts.
            Result.failure(if (draft && e is RateLimitedException) IOException(e.message, e) else e)
        }
    }.also { asking = it }

    /** Fails as soon as the connection is lost or replaced by another one: an answer would never come. */
    private suspend fun <T> whileConnected(block: suspend () -> T): T = coroutineScope {
        val network = connection.value.network
        val lost = launch {
            connection.first { !it.exists || it.network != network }
            throw NoConnectionException()
        }
        try {
            block()
        } finally {
            lost.cancel()
        }
    }

    private fun reached() {
        retryAt = LONG_AGO
        failures = 0
        giveBack()
    }

    private fun failed(e: Exception, draft: Boolean) {
        when {
            e is RateLimitedException -> {
                savingUntil = clock() + TranslationPipeline.SAVING_MS
                // A draft only asks the first of Gemini's models; a finished sentence can still get the second.
                if (draft) return
                val wait = e.retryAfterMs.coerceIn(TranslationPipeline.MIN_BACKOFF_MS, LONGEST_LIMIT_MS)
                limitedUntil = clock() + wait
                savingUntil += wait
                if (wait > PATIENCE_MS) takeOver(e)
            }
            e is GeminiException && e.code == 200 -> Unit // Gemini just doesn't translate this sentence.
            isTransient(e) -> {
                rest()
                // Without any network, it may be back in a moment: [follow] decides.
                if (e !is NoConnectionException) takeOver()
            }
            else -> {
                retryAt = clock() + REFUSED_MS
                if (offline && failures == 0) listener.onProblem(e)
                failures++
                takeOver(e)
            }
        }
    }

    /** Leaves Gemini alone for a while, longer each time. */
    private fun rest() {
        retryAt = clock() + (FIRST_REST_MS shl failures.coerceAtMost(MAX_DOUBLINGS))
        failures++
    }

    private fun takeOver(refusal: Exception? = null) {
        if (offline || alone) return
        offline = true
        listener.onPhoneTakesOver(refusal)
    }

    private fun giveBack() {
        if (!offline) return
        offline = false
        phone.release()
        listener.onPhoneIsDone()
    }

    override fun close() {
        following?.cancel()
        asking?.cancel()
        gemini.close()
        phone.close()
    }

    private class NoConnectionException : IOException("No internet connection")

    private companion object {
        const val NO_ANSWER = "Gemini doesn't answer"

        /** Usually Gemini needs less than a second; the phone doesn't wait longer than this. */
        const val PATIENCE_MS = 4_000L
        const val START_PATIENCE_MS = 8_000L

        /** The phone's models are not loaded for a connection that is gone for less than this. */
        const val GRACE_MS = 2_000L

        /** A request that fails sooner didn't time out: its connection was cut. */
        const val QUICK_MS = 1_000L
        const val CHECK_MS = 250L

        /** 5, 10, 20, then 40 seconds between tries. */
        const val FIRST_REST_MS = 5_000L
        const val MAX_DOUBLINGS = 3
        const val REFUSED_MS = 60_000L
        const val LONGEST_LIMIT_MS = 10 * 60_000L
        const val LONG_AGO = Long.MIN_VALUE / 2
    }
}
