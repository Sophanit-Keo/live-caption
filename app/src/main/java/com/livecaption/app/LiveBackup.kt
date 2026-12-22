package com.livecaption.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Keeps captions going while Gemini Live can't be reached: the phone listens itself. All sound
 * passes through here on its way to Gemini. The last seconds of it are kept, so that the phone
 * can also translate what was said while the connection was dying. When Gemini is back, it gets
 * the sound again from the next end of a sentence on, together with all that the phone hasn't
 * listened to yet.
 *
 * [feed] may run on any thread, everything else runs on [scope]'s.
 */
class LiveBackup(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** Sends sound to Gemini. */
    private val toGemini: (ShortArray) -> Unit,
    /** The speech recognition for the language being spoken, or null if this phone can't translate it. */
    private val speechToText: () -> Standby<SpeechToText>?,
    private val listener: Listener,
    private val worker: CoroutineContext = Dispatchers.Default,
) : AutoCloseable {

    interface Listener {
        /** The phone listens from now on, because Gemini refuses to ([refusal]) or can't be reached (null). */
        fun onPhoneTakesOver(refusal: Exception?)

        /** The phone heard something that was said [at] this time. */
        fun onHeard(heard: Heard, at: Long)

        /** Gemini gets the sound again. */
        fun onPhoneIsDone()

        /**
         * Nobody listens until Gemini is back, because the phone can't: [problem] is why its
         * speech recognition doesn't work, or null if there is none for this language.
         */
        fun onNobodyListens(problem: Exception?)
    }

    private enum class Ear { GEMINI, PHONE, NOBODY }

    /** A piece of sound that was heard [at] this time. An empty one stands for a pause of the captions. */
    private class Sound(val samples: ShortArray, val at: Long)

    private val lock = Any()

    /** Who gets the sound. [ear], [sound], [keepMs] and [overflowed] change under [lock]. */
    private var ear = Ear.NOBODY

    /** The last seconds of what Gemini got, or else all that nobody has listened to yet. */
    private val sound = ArrayDeque<Sound>()
    private var keepMs = KEEP_MS

    /** Some of [sound] had to go because it was older than [keepMs]. */
    private var overflowed = false

    /** Gemini has translated what was said before. */
    private var translatedUntil = Long.MIN_VALUE / 2

    /** When Gemini has caught up with the sound that it got late. */
    private var caughtUpAt = Long.MIN_VALUE / 2

    /** Since when Gemini could have the sound back. */
    private var readySince: Long? = null
    private var phone: Standby<SpeechToText>? = null
    private var waiting: Job? = null
    private var listening: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** The next piece of sound, 200 ms at most. */
    fun feed(samples: ShortArray) {
        synchronized(lock) {
            if (ear == Ear.GEMINI) toGemini(samples)
            keep(Sound(samples, clock()))
        }
        wake.trySend(Unit)
    }

    private fun keep(piece: Sound) {
        sound.addLast(piece)
        while (sound.first().at < piece.at - keepMs) {
            sound.removeFirst()
            overflowed = true
        }
    }

    /** Captions are paused: the sentence in progress is over, and no sound comes for a while. */
    fun pause() {
        synchronized(lock) {
            // Gemini is told as well, and translates all that it has.
            if (ear == Ear.GEMINI) sound.clear() else keep(Sound(ShortArray(0), clock()))
        }
        wake.trySend(Unit)
    }

    /** Gemini has just sent a piece of its translation. */
    fun geminiTranslated() {
        val late = maxOf(0, caughtUpAt - clock())
        translatedUntil = maxOf(translatedUntil, clock() - BEHIND_MS - late)
    }

    /**
     * Gemini isn't connected, or not any more: the phone takes over if that doesn't change within
     * [patienceMs]. With a [refusal], waiting makes no sense.
     */
    fun geminiLost(patienceMs: Long = PATIENCE_MS, refusal: Exception? = null) {
        readySince = null
        val atOnce = patienceMs <= 0 || refusal != null
        if (ear == Ear.PHONE || (waiting?.isActive == true && !atOnce)) return
        waiting?.cancel()
        synchronized(lock) {
            if (ear == Ear.GEMINI) {
                ear = Ear.NOBODY
                while (sound.isNotEmpty() && sound.first().at < translatedUntil) sound.removeFirst()
            }
        }
        if (atOnce) return takeOver(refusal)
        waiting = scope.launch {
            delay(patienceMs)
            takeOver()
        }
    }

    /** Gemini is connected. */
    fun geminiReady() {
        waiting?.cancel()
        when (ear) {
            Ear.GEMINI -> Unit // It has only changed to a new connection.
            Ear.NOBODY -> handBack()
            Ear.PHONE -> {
                readySince = clock()
                // While its models are loading, the phone hasn't listened to anything yet.
                if (phone?.loaded == null) handBack() else wake.trySend(Unit)
            }
        }
    }

    private fun takeOver(refusal: Exception? = null) {
        val standby = speechToText() ?: return nobodyListens(null)
        phone = standby
        synchronized(lock) {
            ear = Ear.PHONE
            keepMs = PHONE_KEEPS_MS
        }
        listener.onPhoneTakesOver(refusal)
        listening = scope.launch {
            try {
                listen(standby.get())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (readySince == null) return@launch nobodyListens(e)
            }
            handBack()
        }
    }

    /** Returns when Gemini can have the sound back. */
    private suspend fun listen(speech: SpeechToText) {
        var inSentence = false
        synchronized(lock) {
            keepMs = PHONE_LAGS_MS
            overflowed = false
        }
        while (true) {
            val ready = readySince
            if (ready != null && (clock() - ready >= LONGEST_WAIT_MS || (!inSentence && geminiCanHaveTheRest()))) break
            val next = synchronized(lock) {
                if (overflowed) skipAhead()
                sound.removeFirstOrNull()
            }
            if (next == null) {
                wake.receive()
                continue
            }
            val pause = next.samples.isEmpty()
            val heard = withContext(worker) { if (pause) speech.finish() else speech.accept(next.samples) }
            if (heard != null) listener.onHeard(heard, next.at)
            if (heard != null || pause) inSentence = heard is Heard.Partial
        }
        withContext(worker) { speech.finish() }?.let { listener.onHeard(it, clock()) }
    }

    /** Nothing that the phone still has to listen to is too old for [handBack]. */
    private fun geminiCanHaveTheRest() = synchronized(lock) { sound.isEmpty() || sound.first().at >= clock() - KEEP_MS }

    /** The phone is too slow for all of the sound. One long gap is better than a short one in every word. */
    private fun skipAhead() {
        val gap = Sound(ShortArray(0), sound.first().at) // The sentence in progress ends there.
        while (sound.first().at < sound.last().at - PHONE_SKIPS_TO_MS) sound.removeFirst()
        sound.addFirst(gap)
        overflowed = false
    }

    private fun handBack() {
        val phoneWasOn = ear == Ear.PHONE
        synchronized(lock) {
            ear = Ear.GEMINI
            keepMs = KEEP_MS
            sound.removeAll { it.samples.isEmpty() || it.at < clock() - KEEP_MS }
            // It may well be faster than twice the speed of speech, but nobody promises that.
            sound.firstOrNull()?.let { caughtUpAt = clock() + (clock() - it.at) }
            sound.forEach { toGemini(it.samples) }
        }
        listening?.cancel()
        phone?.release()
        if (phoneWasOn) listener.onPhoneIsDone()
    }

    private fun nobodyListens(problem: Exception?) {
        synchronized(lock) {
            ear = Ear.NOBODY
            keepMs = GEMINI_CATCHES_UP_MS
        }
        listener.onNobodyListens(problem)
    }

    /** The speech recognition belongs to whoever gave it. */
    override fun close() {
        waiting?.cancel()
        listening?.cancel()
    }

    companion object {
        /** How long to wait for a connection that broke; most are back after a second or two. */
        const val PATIENCE_MS = 2_000L

        /** How far Gemini's translation is behind the speaker. Rather repeat a few words than lose them. */
        private const val BEHIND_MS = 3_000L

        /** It can take ten seconds until a dead connection is noticed (see [PING_SECONDS]). */
        private const val KEEP_MS = 15_000L

        /** While the phone's models are loading. */
        private const val PHONE_KEEPS_MS = 30_000L

        /**
         * Recognizing speech is faster than speaking, so the phone catches up soon. One that falls
         * behind instead skips to the last few seconds when it is as late as this.
         */
        private const val PHONE_LAGS_MS = 45_000L
        private const val PHONE_SKIPS_TO_MS = 5_000L

        /** What Gemini gets after an outage if the phone couldn't help; more would keep it behind for long. */
        private const val GEMINI_CATCHES_UP_MS = 5_000L

        /** Gemini doesn't wait longer than this until the phone has finished its sentence. */
        private const val LONGEST_WAIT_MS = 5_000L

        /** A connection counts as dead when an answer to a ping is missing at the time of the next one. */
        const val PING_SECONDS = 5L
    }
}

/** The language being spoken, going by what Gemini Live recognized most lately. */
class SpokenLanguage {
    private val weights = HashMap<String, Double>()

    /** Gemini recognized [text] as this language ([code] as in "en" or "pt-BR"). */
    fun heard(code: String, text: String) {
        val language = code.substringBefore('-').lowercase()
        weights.replaceAll { _, weight -> weight * FADE }
        weights.merge(ALIASES[language] ?: language, text.trim().length.toDouble(), Double::plus)
    }

    /** As in [SpeechLanguage.translateTag]; null if Gemini hasn't said. */
    val tag: String? get() = weights.maxByOrNull { it.value }?.key

    private companion object {
        /** A few words that sound like another language change nothing; the tenth piece of text does. */
        const val FADE = 0.9
        val ALIASES = mapOf("cmn" to "zh")
    }
}
