package com.livecaption.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.SpeakerModel
import java.io.File
import kotlin.math.sqrt

/** What the phone heard. */
sealed interface Heard {
    /** The sentence so far, and what the voice sounds like so far. */
    data class Partial(val text: String, val voice: VoiceType) : Heard

    /** All of the sentence. */
    data class Finished(val text: String, val speaker: SpeakerInfo) : Heard
}

/** Writes down speech, sentence by sentence. For one thread at a time, but any thread may close it. */
interface SpeechToText : AutoCloseable {
    /** The next [count] samples, 200 ms at most. Returns what is new, if anything. */
    fun accept(samples: ShortArray, count: Int = samples.size): Heard?

    /** Nothing follows for now: ends the sentence in progress, if there is one. */
    fun finish(): Heard.Finished?

    companion object {
        /** Samples per second. */
        const val SAMPLE_RATE = 16_000
    }
}

/** Speech recognition on the phone, with Vosk. It owns its models. */
class VoskSpeech private constructor(private val model: Model, private val speakerModel: SpeakerModel?) : SpeechToText {
    private val recognizer = if (speakerModel != null) Recognizer(model, SAMPLE_RATE.toFloat(), speakerModel)
    else Recognizer(model, SAMPLE_RATE.toFloat())
    private val speakers = SpeakerTracker()
    private val pitch = PitchTracker()
    private val cutter = SentenceCutter()
    private var lastPartial = ""
    private var closed = false

    /** The recognizer gets 200 ms at a time: that is what [cutter] counts in. */
    private val frame = ShortArray(FRAME)
    private var filled = 0

    @Synchronized
    override fun accept(samples: ShortArray, count: Int): Heard? {
        require(count <= FRAME)
        if (closed) return null
        val n = minOf(count, FRAME - filled)
        samples.copyInto(frame, filled, 0, n)
        filled += n
        if (filled < FRAME) return null
        val heard = hear()
        samples.copyInto(frame, 0, n, count)
        filled = count - n
        return heard
    }

    private fun hear(): Heard? {
        pitch.feed(frame, FRAME)
        if (recognizer.acceptWaveForm(frame, FRAME)) return finished(recognizer.result)
        val partial = parseVoskResult(recognizer.partialResult, "partial")
        if (cutter.shouldEnd(partial, loudness(frame, FRAME))) return finished(recognizer.finalResult)
        if (partial.isEmpty() || partial == lastPartial) return null
        lastPartial = partial
        // The voice type so far; the speaker number comes with the finished sentence.
        return Heard.Partial(partial, VoiceType.fromPitch(pitch.median()))
    }

    @Synchronized
    override fun finish(): Heard.Finished? {
        if (closed) return null
        val ended = filled > 0 && recognizer.acceptWaveForm(frame, filled)
        filled = 0
        return finished(if (ended) recognizer.result else recognizer.finalResult)
    }

    /**
     * A finished result's text and who said it, from its voiceprint (if any) and the pitch heard
     * since the last result. Null for a result without words (noise), whose voiceprint isn't
     * worth learning from.
     */
    private fun finished(json: String): Heard.Finished? {
        cutter.reset()
        lastPartial = ""
        val median = pitch.take()
        val text = parseVoskResult(json, "text")
        if (text.isEmpty()) return null
        if (speakerModel == null) return Heard.Finished(text, SpeakerInfo(null, VoiceType.fromPitch(median)))
        val (vector, frames) = parseVoiceprint(json)
        return Heard.Finished(text, speakers.assign(vector, frames, median))
    }

    /** Waits for the sound being listened to: the app would crash if its model were freed under it. */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        recognizer.close()
        speakerModel?.close()
        model.close()
    }

    companion object {
        private const val SAMPLE_RATE = SpeechToText.SAMPLE_RATE
        private const val FRAME = SAMPLE_RATE / 5

        /** Loads the speech model in [modelDir]. [speakers] tells speakers apart, if given; it becomes part of the result. */
        suspend fun open(modelDir: File, speakers: SpeakerModel? = null): VoskSpeech {
            var speech: VoskSpeech? = null
            try {
                withContext(Dispatchers.IO) {
                    LibVosk.setLogLevel(LogLevel.WARNINGS)
                    speech = VoskSpeech(Model(modelDir.absolutePath), speakers)
                }
                return speech!!
            } catch (e: Throwable) {
                // Loading can't be interrupted: it may be done although nobody wants it any more.
                speech?.close() ?: speakers?.close()
                throw e
            }
        }
    }
}

/** Root mean square of [n] samples: how loud they are, on a linear scale. */
fun loudness(samples: ShortArray, n: Int): Double {
    var sum = 0.0
    for (i in 0 until n) sum += samples[i].toDouble() * samples[i]
    return if (n == 0) 0.0 else sqrt(sum / n)
}

/** The voiceprint ("spk") and how many frames it covers ("spk_frames") in a Vosk result. */
fun parseVoiceprint(json: String): Pair<FloatArray?, Int> =
    try {
        val o = JSONObject(json)
        val arr = o.optJSONArray("spk")
        (arr?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }) to o.optInt("spk_frames")
    } catch (e: Exception) {
        null to 0
    }
