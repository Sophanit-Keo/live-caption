package com.livecaption.app

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Reads the translation aloud in one [language]: with the phone's voice, or with Gemini's natural
 * one, which leaves sentences that it can't speak to the phone's. It also plays what Gemini Live
 * says, and never lets both talk at the same time. Call from [scope]'s single thread.
 */
class Narrator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: Prefs,
    private val language: TargetLanguage,
    private val clock: () -> Long,
    /** Tells the user about a problem with the voice. */
    private val tell: (String) -> Unit,
    /** [isSpeaking] has changed. */
    private val onChange: () -> Unit,
) : AutoCloseable {

    /** The phone's own voice, and Gemini's natural one. */
    private var phone: TtsVoice? = null
    private var lookup: Job? = null
    private var natural: NaturalVoice? = null

    /** Plays Gemini's speech, from Gemini Live or for [natural]. */
    private var player: PcmPlayer? = null

    /** Gemini Live's voice, and the phone's when it takes over. */
    private val turns = TurnTaking(scope)
    private var phoneSpeaking = false
    private var playerSpeaking = false
    private var closed = false

    var isSpeaking = false
        private set

    /** Finds a text-to-speech voice for the language. */
    fun preparePhone() {
        if (closed || phone != null || lookup?.isActive == true) return
        lookup = scope.launch {
            when (val result = PhoneVoices.find(context, language.voiceLocale)) {
                is VoiceLookup.Ready -> phone = TtsVoice(result.tts, prefs.voiceRate, clock, ::onPhoneSpeaking)
                    .also { it.matchVoice = prefs.matchVoice }
                is VoiceLookup.NeedsDownload ->
                    if (natural == null) tell(context.getString(R.string.voice_needs_download, language.displayName()))
                VoiceLookup.Unsupported ->
                    if (natural == null) tell(context.getString(R.string.voice_unsupported, language.displayName()))
            }
        }
    }

    /** Gets Gemini's natural voice ready. While it isn't [online], the phone's voice reads. */
    fun prepareNatural(online: () -> Boolean) {
        if (closed || natural != null) return
        val output = PcmPlayer(GeminiSpeech.SAMPLE_RATE, prefs.voiceBoost, catchesUp = false, ::onPlayerSpeaking)
        player = output
        natural = NaturalVoice(
            scope, GeminiSpeech(prefs.geminiApiKey), output, clock, { phone }, online, ::onNaturalVoiceUnavailable,
        ).also {
            it.choice = prefs.voiceChoice
            it.baseSpeed = prefs.voiceRate
        }
    }

    private fun onNaturalVoiceUnavailable(e: Exception) {
        Log.w(TAG, "Gemini's voice is unavailable", e)
        tell(context.getString(R.string.natural_voice_unavailable, e.message ?: e.javaClass.simpleName))
    }

    /** From now on the phone's voice reads everything. */
    fun closeNatural() {
        val voice = natural ?: return
        stop()
        voice.close()
        natural = null
        player?.release()
        player = null
    }

    /** Reads a translated sentence, spoken by a [voice] like that. */
    fun read(text: String, voice: VoiceType) {
        // The phone's voice may still be on its way, and what Gemini Live has said comes first.
        val canBegin = { natural != null || (lookup?.isActive != true && (player?.backlogMs() ?: 0) == 0L) }
        turns.speak(canBegin) { (natural ?: phone)?.speak(text, voice) }
    }

    /** Plays the next piece of what Gemini Live says. */
    fun play(pcm: ByteArray, sampleRate: Int) {
        if (!closed) turns.speak(isQuiet = { !phoneSpeaking }) { playerFor(sampleRate).enqueue(pcm) }
    }

    private fun playerFor(sampleRate: Int): PcmPlayer {
        player?.takeIf { it.sampleRate == sampleRate }?.let { return it }
        player?.release()
        return PcmPlayer(sampleRate, prefs.voiceBoost, onSpeaking = ::onPlayerSpeaking).also { player = it }
    }

    /** How long it takes until Gemini Live's voice says what arrives now. */
    val lagMs: Long get() = player?.let { (it.backlogMs() / it.speed).toLong() } ?: 0

    /** Gemini Live takes back what it was about to say. */
    fun interrupt() {
        player?.flush()
    }

    fun stop() {
        turns.clear()
        (natural ?: phone)?.stop()
        player?.flush()
    }

    /** A setting for the voice has changed. */
    fun onSettingChanged(key: String?) {
        when (key) {
            "voiceRate" -> {
                phone?.baseRate = prefs.voiceRate
                natural?.baseSpeed = prefs.voiceRate
            }
            "voiceChoice" -> natural?.choice = prefs.voiceChoice
            "matchVoice" -> phone?.matchVoice = prefs.matchVoice
            "voiceBoost" -> player?.setBoost(prefs.voiceBoost)
        }
    }

    private fun onPhoneSpeaking(speaking: Boolean) {
        phoneSpeaking = speaking
        update()
    }

    private fun onPlayerSpeaking(speaking: Boolean) {
        playerSpeaking = speaking
        update()
    }

    private fun update() {
        val speaking = !closed && (phoneSpeaking || playerSpeaking)
        if (speaking == isSpeaking) return
        isSpeaking = speaking
        onChange()
    }

    override fun close() {
        if (closed) return
        closed = true
        lookup?.cancel()
        turns.clear()
        natural?.close()
        phone?.close()
        player?.release() // It reports the end of its speech some time later.
        update()
    }

    private companion object {
        const val TAG = "Narrator"
    }
}
