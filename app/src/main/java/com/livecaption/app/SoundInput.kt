package com.livecaption.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Process
import java.io.IOException

/**
 * The sound to caption: what other apps play, or the microphone. Once somebody has listened to it, it
 * goes on recording while nobody does (the captions are changing to another language), so that
 * they can catch up. One thread at a time may listen.
 */
class SoundInput private constructor(
    private val record: AudioRecord,
    /** What text-to-speech apps say isn't in it: the phone's voice must not be captioned again. */
    val leavesOutVoices: Boolean,
    private val clock: () -> Long,
) : AutoCloseable {
    private var listenedAt = 0L

    /** Somebody listens from now on. */
    fun start() {
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            record.startRecording()
        } else if (clock() - listenedAt > BUFFER_SECONDS * 1_000) {
            // More was said than there is room for. What is left of it is old, and in pieces.
            val old = ShortArray(SAMPLE_RATE)
            while (record.read(old, 0, old.size, AudioRecord.READ_NON_BLOCKING) > 0) Unit
        }
        listenedAt = clock()
    }

    /** Waits for the next samples, and returns how many of them are in [samples]. */
    fun read(samples: ShortArray): Int {
        val n = record.read(samples, 0, samples.size)
        if (n < 0) throw IOException("Audio capture stopped (error $n)")
        listenedAt = clock()
        return n
    }

    override fun close() {
        runCatching { record.stop() }
        record.release()
    }

    companion object {
        private const val SAMPLE_RATE = SpeechToText.SAMPLE_RATE

        /**
         * Room for sound that waits while the phone is busy; what doesn't fit is lost. The end of a
         * sentence took 0.7 s to recognize at worst while Khmer was being translated next to it on
         * two PC cores, and phones are slower. Changing the language takes a second or two.
         */
        private const val BUFFER_SECONDS = 5

        @SuppressLint("MissingPermission") // RECORD_AUDIO is granted before captions start.
        fun fromMicrophone(context: Context, clock: () -> Long): SoundInput {
            val record = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(format())
                .setBufferSizeInBytes(bufferBytes())
                .build()
            return checked(context, record, leavesOutVoices = false, clock)
        }

        /**
         * What the other apps play. Our own spoken translation must never be captioned again.
         * Text-to-speech engines play in their own app: with [leaveOutVoices], those are left out too.
         */
        @SuppressLint("MissingPermission")
        fun fromApps(context: Context, projection: MediaProjection, leaveOutVoices: Boolean, clock: () -> Long): SoundInput {
            val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(Process.myUid())
            if (leaveOutVoices) {
                VoiceAudio.ttsEngineUids(context).filter { it != Process.myUid() }.forEach { capture.excludeUid(it) }
            }
            val record = AudioRecord.Builder()
                .setAudioFormat(format())
                .setBufferSizeInBytes(bufferBytes())
                .setAudioPlaybackCaptureConfig(capture.build())
                .build()
            return checked(context, record, leaveOutVoices, clock)
        }

        private fun checked(context: Context, record: AudioRecord, leavesOutVoices: Boolean, clock: () -> Long): SoundInput {
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                throw IOException(context.getString(R.string.audio_open_failed))
            }
            return SoundInput(record, leavesOutVoices, clock)
        }

        private fun format() = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        private fun bufferBytes(): Int {
            val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            return maxOf(min, SAMPLE_RATE * 2 * BUFFER_SECONDS)
        }
    }
}
