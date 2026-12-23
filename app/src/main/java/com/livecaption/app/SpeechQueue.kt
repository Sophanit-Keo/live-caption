package com.livecaption.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Learns how long a voice needs for a text from the sentences it has spoken. */
class SpeakingTime {
    private var msPerUnit = 70.0

    /** Expected milliseconds for [text] at normal speed. */
    fun of(text: String): Long = PAUSE_MS + (units(text) * msPerUnit).toLong()

    /** [text] took [ms] at normal speed. */
    fun learn(text: String, ms: Long) {
        val units = units(text)
        if (units < MIN_UNITS || ms <= PAUSE_MS) return // Too short to say anything about the speed.
        msPerUnit += ((ms - PAUSE_MS).toDouble() / units - msPerUnit) * WEIGHT
    }

    /** Letters; a Chinese character is a whole syllable and takes about three times as long. */
    private fun units(text: String): Int =
        text.sumOf { c -> (if (Character.isIdeographic(c.code)) 3 else if (c.isWhitespace() || c == '\u200B') 0 else 1).toInt() }

    private companion object {
        const val PAUSE_MS = 250L
        const val MIN_UNITS = 10
        const val WEIGHT = 0.3
    }
}

/**
 * Sentences waiting to be spoken. A translation often takes longer to say than the original, so
 * the voice falls behind fluent speakers. It then speaks faster, and when that isn't enough the
 * oldest waiting sentences are skipped: a voice far behind the video is worse than a gap.
 *
 * The limits were chosen by replaying 47 minutes of read English (12 LibriSpeech speakers) with
 * translations that take 1.25 times as long as the original: sentences started 5.4 seconds after
 * they were finished (median; 9.9 at the 90th percentile) and 5.6% were skipped. Keeping the two
 * newest sentences, however long, gave 8.8 seconds (14.8) and 10%.
 */
class SpeechQueue<T>(private val durationMs: (T) -> Long) {
    private val pending = ArrayDeque<T>()

    /** Number of sentences skipped to catch up. */
    var dropped = 0
        private set

    val size: Int get() = pending.size

    /** What is waiting, in milliseconds at normal speed. */
    val waitingMs: Long get() = pending.sumOf(durationMs)

    fun add(item: T) = pending.addLast(item)

    fun next(): T? = pending.removeFirstOrNull()

    fun clear() = pending.clear()

    /**
     * Skips the oldest sentences if speaking everything would take too long. [aheadMs] is how long
     * the sentences already handed to the voice still take.
     */
    fun trim(aheadMs: Long) {
        if (aheadMs + waitingMs / TOP_SPEED <= LIMIT_MS) return
        while (pending.size > 1 && aheadMs + (waitingMs - durationMs(pending.last())) / TOP_SPEED > KEEP_MS) {
            pending.removeFirst()
            dropped++
        }
    }

    /** Speed for the sentence just taken with [next]: faster the more comes before and after it. */
    fun speed(aheadMs: Long): Float =
        1f + (TOP_SPEED - 1f) * ((aheadMs + waitingMs).toFloat() / FULL_SPEED_AT_MS).coerceIn(0f, 1f)

    companion object {
        const val TOP_SPEED = 1.5f
        private const val FULL_SPEED_AT_MS = 4_000L
        private const val LIMIT_MS = 12_000L
        private const val KEEP_MS = 8_000L
    }
}

/**
 * Keeps two voices from talking at the same time: what one has to say waits until the other is
 * done. Everything is said in the order in which it came. Call from [scope]'s single thread.
 */
class TurnTaking(private val scope: CoroutineScope) {
    private class Turn(val isQuiet: () -> Boolean, val speak: () -> Unit)

    private val waiting = ArrayDeque<Turn>()
    private var job: Job? = null

    /** Runs [speak] as soon as the other voice [isQuiet]. */
    fun speak(isQuiet: () -> Boolean, speak: () -> Unit) {
        if (waiting.isEmpty() && isQuiet()) return speak()
        waiting.addLast(Turn(isQuiet, speak))
        if (job?.isActive == true) return
        job = scope.launch {
            while (waiting.isNotEmpty()) {
                if (waiting.first().isQuiet()) waiting.removeFirst().speak() else delay(POLL_MS)
            }
        }
    }

    fun clear() = waiting.clear()

    private companion object {
        const val POLL_MS = 50L
    }
}

/**
 * How fast to play Gemini Live's translated voice. Its speech arrives as a stream and can pile
 * up behind the video; playing a little faster catches up without dropping words. Each step
 * needs a clear margin before stepping back down, so the speed doesn't flutter.
 */
object PlaybackPacing {
    val SPEEDS = floatArrayOf(1.0f, 1.1f, 1.25f, 1.4f)

    /** Backlog (ms of unheard speech) above which each speed step starts. */
    private val STEP_UP_MS = longArrayOf(0, 1_500, 3_500, 6_000)
    private const val STEP_DOWN_MARGIN_MS = 700L

    /** Above this, old speech is skipped down to [CATCH_UP_TO_MS]. */
    const val SKIP_ABOVE_MS = 12_000L
    const val CATCH_UP_TO_MS = 3_000L

    fun step(backlogMs: Long, currentStep: Int): Int {
        var s = currentStep.coerceIn(0, SPEEDS.size - 1)
        while (s + 1 < SPEEDS.size && backlogMs > STEP_UP_MS[s + 1]) s++
        while (s > 0 && backlogMs < STEP_UP_MS[s] - STEP_DOWN_MARGIN_MS) s--
        return s
    }
}

/**
 * Skips speech that is hopelessly behind the video, from one pause to a later one so that no word
 * is cut in half. Ask [skip] for every short piece of audio before playing it.
 */
class PauseSkipper {
    private var skipping = false
    private var quietMs = 0L

    /** [backlogMs] is all unheard speech, this piece of [ms] included; [quiet] if nothing is said in it. */
    fun skip(backlogMs: Long, ms: Long, quiet: Boolean): Boolean {
        quietMs = if (quiet) quietMs + ms else 0
        val pause = quietMs >= PAUSE_MS
        skipping = if (skipping) {
            backlogMs > PlaybackPacing.CATCH_UP_TO_MS || (!pause && backlogMs > PlaybackPacing.CATCH_UP_TO_MS / 2)
        } else {
            backlogMs > PlaybackPacing.SKIP_ABOVE_MS && (pause || backlogMs > PlaybackPacing.SKIP_ABOVE_MS * 5 / 4)
        }
        return skipping
    }

    private companion object {
        /** Quiet for this long is a pause between words; shorter gaps are also found inside them. */
        const val PAUSE_MS = 100L
    }
}
