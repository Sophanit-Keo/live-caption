package com.livecaption.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.vosk.SpeakerModel
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Foreground service that captures audio (device playback or microphone) and shows
 * translated captions in a floating overlay, optionally speaking the translation.
 *
 * - Offline / Gemini engines: Vosk transcribes on the phone, the text is translated (ML Kit,
 *   NLLB or Gemini), and the phone's text-to-speech voice or Gemini's reads finished sentences.
 * - Gemini Live engine: the audio itself goes to Gemini Live Translate, which returns
 *   translated speech plus transcripts of both sides.
 * - While Gemini can't be reached, both online engines leave the work to the phone, if it has
 *   the models for that ([BackupTranslator], [LiveBackup]).
 */
class CaptionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val clock = { SystemClock.elapsedRealtime() }
    private var started = false
    private var failed = false
    private lateinit var prefs: Prefs
    private var prefsWatcher: SharedPreferences.OnSharedPreferenceChangeListener? = null

    private var projection: MediaProjection? = null
    private var overlay: CaptionOverlay? = null
    private var showOriginal = true
    private var useMic = false
    private var engine = TranslationEngine.OFFLINE
    private var target: TargetLanguage? = null
    private var sourceTag = "en"

    /** Paused from the captions' toolbar or the notification: audio is ignored. */
    @Volatile private var paused = false
    private var locked = false
    private var connecting = true

    private val original = SentenceBuffer(clock = clock)
    private val translated = SentenceBuffer(clock = clock)
    private val captionTimer = CaptionScheduler(scope, clock)

    // Offline / Gemini text engines, and the phone's part of Gemini Live.
    private var translator: TextTranslator? = null
    private var pipeline: TranslationPipeline? = null

    // Gemini Live engine.
    private var live: LiveTranslator? = null

    /**
     * Sound on its way to Gemini. After an outage many seconds of it come at once: neither the
     * microphone nor the screen waits until it is sent.
     */
    private val toGemini = Channel<ShortArray>(Channel.UNLIMITED)

    /** The captions say that Gemini Live is being reconnected. */
    private var reconnecting = false

    // The phone translates while Gemini can't be reached.
    private val offlineModels by lazy { OfflineModels(this) }
    private var connectionWatch: ConnectionWatch? = null

    /** The phone translates instead of Gemini, and whether that is only because the key's limit is used up. */
    private var onPhone = false
    private var limited = false

    // The same for Gemini Live, where the phone also has to listen.
    private var backup: LiveBackup? = null
    private var phone: PhoneInterpreter? = null

    /** What the phone can translate by itself, and what is being spoken. */
    private var phoneLanguages by CaptionState::offlineLanguages
    private val spoken = SpokenLanguage()

    /** How long to wait for the connection before the phone takes over. */
    private var patienceMs = CONNECTING_MS

    // Spoken translation.
    private var headphones: HeadphoneMonitor? = null
    private var focus: VoiceFocus? = null
    /** The phone's own voice, and Gemini's (which uses the phone's when it can't speak). */
    private var tts: TtsVoice? = null
    private var ttsLookup: Job? = null
    private var natural: NaturalVoice? = null

    /** Plays Gemini's speech, from Gemini Live or for [natural]. */
    private var player: PcmPlayer? = null

    /** Gemini Live's voice, and the phone's when it takes over. */
    private val turns = TurnTaking(scope)
    private var voiceOn = false
    private var phoneSpeaking = false
    private var playerSpeaking = false
    private var voiceSpeaking = false

    // Transcript of this session. The writer is only used on [transcriptIo].
    private val transcriptIo = Executors.newSingleThreadExecutor()
    private var transcriptStore: TranscriptStore? = null
    private var transcriptWriter: TranscriptWriter? = null
    private var transcriptId: String? = null
    private var sessionStart = 0L
    private var sentenceStart: Long? = null

    /** Start/end times of finished sentences still being translated, oldest first. */
    private val sentenceTimes = ArrayDeque<PendingSentence>()

    /** The voice type heard so far in the sentence still being spoken. */
    private var partialSpeaker: SpeakerInfo? = null
    private val livePitch = PitchTracker()
    private val liveInput = StringBuilder()
    private val liveOutput = StringBuilder()
    private var liveSegmentStart: Long? = null

    /** Microphone + phone speaker: the microphone would hear the app's own voice, so it is muted meanwhile. */
    @Volatile private var muteInput = false
    private val shownNotices = mutableSetOf<Int>()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() = stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (intent == null || action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (action == ACTION_TOGGLE_PAUSE || action == ACTION_UNLOCK) {
            // Toolbar/notification commands for running captions; never start captions by themselves.
            if (!started) {
                stopSelf()
            } else if (action == ACTION_TOGGLE_PAUSE) {
                togglePause()
            } else {
                overlay?.setLocked(false)
            }
            return START_NOT_STICKY
        }
        if (started) return START_NOT_STICKY
        started = true

        prefs = Prefs(this)
        useMic = prefs.useMicrophone
        showOriginal = prefs.showOriginal
        engine = prefs.engine
        voiceOn = prefs.voiceEnabled

        // Must be in the foreground (with the right type) before touching MediaProjection.
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(),
                if (useMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } catch (e: Exception) {
            fail(e)
            return START_NOT_STICKY
        }

        val language = SpeechLanguage.byModelName(prefs.sourceModel)
        sourceTag = language.translateTag
        target = TargetLanguage.catalog(TranslateLanguage.getAllLanguages())
            .firstOrNull { it.tag == prefs.targetTag }
            // Translating into the spoken language is pointless (Gemini Live detects the language itself).
            ?.takeIf { engine == TranslationEngine.LIVE || it.tag != language.translateTag }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val projectionData = IntentCompat.getParcelableExtra(intent, EXTRA_PROJECTION_DATA, Intent::class.java)
        prefsWatcher = prefs.watch(::onSettingChanged)
        startTranscript(language)

        scope.launch {
            try {
                run(language, resultCode, projectionData)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                fail(e)
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun run(language: SpeechLanguage, resultCode: Int, projectionData: Intent?) {
        val t = target
        if (engine == TranslationEngine.LIVE && prefs.offlineBackup && t != null) {
            phoneLanguages = SpeechLanguage.ALL.filter { OfflineModels.areInstalled(offlineModels.forSpeech(it, t)) }
        }
        // Claim the capture session right away: the consent token expires if left unused.
        val record = if (useMic) {
            createMicRecord()
        } else {
            val data = projectionData ?: throw IllegalStateException(getString(R.string.capture_denied))
            val mp = getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
                ?: throw IllegalStateException(getString(R.string.capture_denied))
            projection = mp
            mp.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
            createPlaybackRecord(mp)
        }

        try {
            if (record.state != AudioRecord.STATE_INITIALIZED) throw IOException(getString(R.string.audio_open_failed))
            overlay = CaptionOverlay(this, prefs, overlayActions).also { it.show() }
            updateIndicator()
            startVoice()
            if (engine == TranslationEngine.LIVE) runLive(record, language) else runText(record, language)
        } finally {
            record.release()
        }
    }

    // region Offline / Gemini text engines

    private suspend fun runText(record: AudioRecord, language: SpeechLanguage) {
        val modelDir = ModelManager.ensure(this, language) { percent ->
            status(
                if (percent >= 0) getString(R.string.status_downloading_speech, percent)
                else getString(R.string.status_unpacking_speech),
            )
        }
        val speakerModel = if (prefs.identifySpeakers) loadSpeakerModel() else null
        status(getString(R.string.status_loading_speech))
        VoskSpeech.open(modelDir, speakerModel).use { speech ->
            val t = target
            if (t != null) {
                if (!t.supports(engine)) throw IllegalStateException(getString(R.string.engine_unsupported_language))
                val textTranslator =
                    if (engine == TranslationEngine.GEMINI) geminiTranslator(language, t) else offlineModels.translator(language, t)
                translator = textTranslator
                textTranslator.prepare(::status)
                pipeline = TranslationPipeline(scope, textTranslator, clock, pipelineListener)
                if (voiceOn) ensureVoice()
            }
            running()
            recognize(record, speech)
        }
    }

    /** Gemini, with the phone's own translator behind it if that is ready to use. */
    private suspend fun geminiTranslator(language: SpeechLanguage, t: TargetLanguage): TextTranslator {
        val gemini = GeminiTranslator(
            prefs.geminiApiKey, language.label, t,
            connectingMessage = getString(R.string.status_connecting_translation),
            style = prefs.translationStyle(),
            clock = clock,
        )
        val connection = watchConnection()
        if (!prefs.offlineBackup || !OfflineModels.areInstalled(offlineModels.forText(language, t))) {
            suggestDownload(connection)
            return gemini
        }
        phoneLanguages = listOf(language)
        val phone = PhoneTranslator(scope) { offlineModels.translator(language, t) }
        return BackupTranslator(scope, gemini, phone, connection, clock, backupEvents)
    }

    private val backupEvents = object : BackupTranslator.Listener {
        override fun onPhoneTakesOver(refusal: Exception?) = phoneTakesOver(refusal)

        override fun onPhoneIsDone() = phoneIsDone()

        override fun onProblem(e: Exception) = if (e is GeminiException) sayWhyOnPhone(e) else phoneCannot(e)
    }

    /** Vosk's speaker model, to tell speakers apart; captions work without it if it can't load. */
    private suspend fun loadSpeakerModel(): SpeakerModel? =
        try {
            val dir = ModelManager.ensureSpeakerModel(this) { percent ->
                status(
                    if (percent >= 0) getString(R.string.status_downloading_speakers, percent)
                    else getString(R.string.status_unpacking_speech),
                )
            }
            withContext(Dispatchers.IO) { SpeakerModel(dir.absolutePath) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Speaker model unavailable", e)
            toast(getString(R.string.speakers_unavailable))
            null
        }

    /** Blocking audio → text loop; runs until the service is cancelled. */
    private suspend fun recognize(record: AudioRecord, speech: SpeechToText) = withContext(Dispatchers.Default) {
        suspend fun show(heard: Heard?) {
            if (heard != null) withContext(Dispatchers.Main) { onHeard(heard, clock()) }
        }
        try {
            record.startRecording()
            val buffer = ShortArray(SAMPLE_RATE / 5) // 200 ms
            val silence = ShortArray(buffer.size)
            var wasPaused = false
            while (isActive) {
                val n = record.read(buffer, 0, buffer.size)
                if (n < 0) throw IOException("Audio capture stopped (error $n)")
                if (n == 0) continue
                if (paused) {
                    // Finish the sentence in progress, so it is translated rather than lost.
                    if (!wasPaused) show(speech.finish())
                    wasPaused = true
                    continue
                }
                wasPaused = false
                show(speech.accept(if (muteInput) silence else buffer, n))
            }
        } finally {
            runCatching { record.stop() }
        }
    }

    /** The phone recognized speech that was heard [at] this time. */
    private fun onHeard(heard: Heard, at: Long) = when (heard) {
        is Heard.Partial -> onPartial(heard.text, heard.voice, at)
        is Heard.Finished -> onFinal(heard.text, heard.speaker, at)
    }

    private fun onPartial(raw: String, voice: VoiceType, at: Long) {
        if (sentenceStart == null) sentenceStart = at
        val text = TextTidy.transcript(raw, sourceTag).capitalizeFirst()
        partialSpeaker = SpeakerInfo(null, voice).takeIf { voice != VoiceType.UNKNOWN }
        original.setPending(text, partialSpeaker)
        pipeline?.submitPartial(text, voice)
        render()
    }

    private fun onFinal(raw: String, speaker: SpeakerInfo, end: Long) {
        val sentence = TextTidy.sentence(raw, sourceTag)
        val start = sentenceStart ?: (end - 1_000)
        sentenceStart = null
        partialSpeaker = null
        original.commit(sentence, speaker)
        val p = pipeline
        if (p == null) {
            recordLine(sentence, null, start, end, speaker)
        } else {
            sentenceTimes.addLast(PendingSentence(start, end, speaker))
            p.submitFinal(sentence, speaker.voice)
        }
        render()
    }

    /** A finished sentence waiting for its translation. */
    private class PendingSentence(val start: Long, val end: Long, val speaker: SpeakerInfo)

    /** Times (and speaker) of the next [count] translated sentences (merged translations cover several). */
    private fun takeSentenceTimes(count: Int): PendingSentence {
        val now = clock()
        val first = sentenceTimes.removeFirstOrNull() ?: return PendingSentence(now, now, SpeakerInfo.UNKNOWN)
        var last = first
        repeat(count - 1) { sentenceTimes.removeFirstOrNull()?.let { last = it } }
        return PendingSentence(first.start, last.end, last.speaker)
    }

    private val pipelineListener = object : TranslationPipeline.Listener {
        override fun onPartialTranslation(text: String) {
            // In-progress translations are of the sentence still being spoken.
            val speaker = partialSpeaker
            showTranslation { setPending(text, speaker) }
        }

        override fun onFinalTranslation(line: TranslatedLine) {
            val sentence = takeSentenceTimes(line.parts)
            showTranslation { commit(line.translation, sentence.speaker) }
            recordLine(line.source, line.translation, sentence.start, sentence.end, sentence.speaker)
            if (voiceAllowed() && !paused) speak(line.translation, sentence.speaker.voice)
        }

        override fun onUntranslated(text: String) {
            val sentence = takeSentenceTimes(1)
            recordLine(text, null, sentence.start, sentence.end, sentence.speaker)
        }

        override fun onRateLimited(retryAfterMs: Long) {
            Log.i(TAG, "Rate limited for $retryAfterMs ms")
            notice(R.string.rate_limited)
        }

        override fun onError(e: Exception) {
            Log.w(TAG, "Translation failed", e)
            notice(R.string.translation_failed, e.message ?: e.javaClass.simpleName)
        }
    }

    // endregion

    // region Gemini Live engine

    /** Gemini recognizes the language by itself; [language] is what the phone listens for if it doesn't know better. */
    private suspend fun runLive(record: AudioRecord, language: SpeechLanguage) {
        val t = target ?: throw IllegalStateException(getString(R.string.live_needs_target))
        val code = t.live ?: throw IllegalStateException(getString(R.string.engine_unsupported_language))
        status(getString(R.string.status_connecting_live))
        val connection = watchConnection()
        val hasBackup = phoneLanguages.isNotEmpty()
        // Notice dead connections quickly and reconnect.
        val client = Gemini.http.newBuilder()
            .pingInterval(if (hasBackup) LiveBackup.PING_SECONDS else 10, TimeUnit.SECONDS).build()
        val url = LiveTranslator.url(prefs.geminiApiKey)
        val instruction = LiveTranslator.instructionFor(prefs.translationStyle(), t.englishName)
        val translator = LiveTranslator(
            scope,
            { listener, model ->
                LiveTranslateSession(client, url, code, listener, instruction, model, prefs.voiceChoice.livePreset)
            },
            liveEvents,
            canWait = hasBackup,
        )
        live = translator
        if (hasBackup) {
            val b = LiveBackup(scope, clock, { toGemini.trySend(it) }, { interpreterFor(language, t)?.speech }, liveBackupEvents)
            backup = b
            b.geminiLost(if (connection.value.exists) CONNECTING_MS else 0)
        } else {
            suggestDownload(connection)
        }
        translator.start()
        scope.launch {
            var network = connection.value.network
            connection.collect { now ->
                if (!now.exists || now.network != network) translator.networkLost()
                if (!now.exists) return@collect
                network = now.network
                translator.networkBack()
            }
        }
        scope.launch { sendToGemini() }
        streamAudio(record)
    }

    /** Passes on the captured audio in 100 ms pieces until the service is cancelled. */
    private suspend fun streamAudio(record: AudioRecord) = withContext(Dispatchers.Default) {
        try {
            record.startRecording()
            while (isActive) {
                val samples = ShortArray(SAMPLE_RATE / 10)
                val n = record.read(samples, 0, samples.size)
                if (n < 0) throw IOException("Audio capture stopped (error $n)")
                if (n == 0 || paused) continue
                if (muteInput) samples.fill(0) else livePitch.feed(samples, n)
                val sound = if (n == samples.size) samples else samples.copyOf(n)
                backup?.feed(sound) ?: toGemini.trySend(sound)
            }
        } finally {
            runCatching { record.stop() }
        }
    }

    private suspend fun sendToGemini() = withContext(Dispatchers.Default) {
        for (samples in toGemini) {
            val bytes = ByteArray(samples.size * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
            live?.sendAudio(bytes)
        }
    }

    /** Somebody listens: Gemini, or the phone instead of it. */
    private fun liveGoesOn() {
        connecting = false
        if (CaptionState.status.value != CaptionStatus.Running) running()
        else if (reconnecting) showListening()
        reconnecting = false
        updateIndicator()
    }

    private fun showReconnecting() {
        connecting = true
        reconnecting = true
        updateIndicator()
        overlay?.setStatus(getString(R.string.status_reconnecting_live))
    }

    private val liveEvents = object : LiveTranslator.Events {
        override fun onConnected() {
            patienceMs = LiveBackup.PATIENCE_MS
            backup?.geminiReady()
            if (!onPhone) liveGoesOn() // Otherwise Gemini waits until the phone is done with its sentence.
        }

        override fun onReconnecting() {
            val b = backup ?: return showReconnecting()
            b.geminiLost(patienceMs)
            while (toGemini.tryReceive().isSuccess) Unit // Not for the next connection: the backup has kept it.
            if (onPhone) return
            connecting = true
            updateIndicator()
        }

        override fun onInputTranscript(text: String, interim: Boolean, language: String?) {
            val speaker = liveSpeaker()
            if (interim) {
                original.setPending(text, speaker)
            } else {
                if (language != null) spoken.heard(language, text)
                original.append(text, speaker)
                if (liveSegmentStart == null) liveSegmentStart = clock()
                liveInput.append(text)
                if (liveInput.length > MAX_LIVE_SEGMENT_CHARS) flushLiveSegment()
            }
            render()
        }

        override fun onOutputTranscript(text: String) {
            backup?.geminiTranslated()
            liveOutput.append(text)
            val speaker = liveSpeaker()
            // Show the words when the voice says them, not seconds earlier.
            val p = player
            val delayMs = if (p != null && voiceAllowed() && prefs.syncCaptions) {
                (p.backlogMs() / p.speed).toLong().coerceAtMost(MAX_CAPTION_DELAY_MS)
            } else {
                0L
            }
            showTranslation(delayMs) { append(text, speaker) }
        }

        override fun onAudio(pcm: ByteArray, sampleRate: Int) {
            if (!voiceAllowed() || paused) return
            turns.speak(isQuiet = { !phoneSpeaking }) { playerFor(sampleRate).enqueue(pcm) }
        }

        override fun onTurnComplete() = endLiveTurn()

        override fun onInterrupted() {
            player?.flush()
        }

        override fun onFatal(message: String) {
            val refusal = IOException(message)
            if (onPhone) {
                sayWhyOnPhone(refusal)
            } else if (CaptionState.status.value == CaptionStatus.Running) {
                backup?.geminiLost(refusal = refusal) // Captions that work go on, if the phone can.
            }
            if (onPhone) live?.retryLater() else fail(refusal)
        }
    }

    private fun playerFor(sampleRate: Int): PcmPlayer {
        player?.takeIf { it.sampleRate == sampleRate }?.let { return it }
        player?.release()
        return PcmPlayer(sampleRate, prefs.voiceBoost, onSpeaking = ::onPlayerSpeaking).also { player = it }
    }

    private fun endLiveTurn() {
        flushLiveSegment()
        original.endSegment()
        showTranslation { endSegment() }
    }

    // endregion

    // region The phone translates while Gemini can't be reached

    private fun watchConnection(): StateFlow<Connection> =
        ConnectionWatch(this, onSwitch = Gemini::reconnect).also {
            connectionWatch = it
            it.start()
        }.connection

    /** The phone could go on without internet if it had the models: says so when that would help. */
    private fun suggestDownload(connection: StateFlow<Connection>) {
        if (!prefs.offlineBackup || target?.offline != true) return
        scope.launch {
            connection.first { !it.exists }
            notice(R.string.backup_not_downloaded)
        }
    }

    /** Gemini Live's stand-in for speech in [language]. The models are loaded when they are needed. */
    private inner class PhoneInterpreter(val language: SpeechLanguage, target: TargetLanguage) : AutoCloseable {
        val speech = Standby<SpeechToText>(scope) { VoskSpeech.open(ModelManager.ensure(this@CaptionService, language) {}) }
        val translator = PhoneTranslator(scope) { offlineModels.translator(language, target) }
        val pipeline = TranslationPipeline(scope, translator, clock, pipelineListener)

        /** Saves the first sentence the wait. If it fails, that sentence says so. */
        fun prepare() {
            scope.launch {
                try {
                    translator.prepare {}
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "The phone can't translate", e)
                }
            }
        }

        override fun close() {
            pipeline.close()
            translator.close()
            speech.close()
        }
    }

    /** The phone's stand-in for what is being spoken now, or null if it has no models for that. */
    private fun interpreterFor(chosen: SpeechLanguage, target: TargetLanguage): PhoneInterpreter? {
        val tag = spoken.tag ?: chosen.translateTag
        val language = (listOf(chosen) + phoneLanguages).firstOrNull { it.translateTag == tag && it in phoneLanguages } ?: return null
        phone?.takeIf { it.language == language }?.let { return it }
        phone?.close()
        sentenceTimes.clear()
        return PhoneInterpreter(language, target).also { phone = it }
    }

    private val liveBackupEvents = object : LiveBackup.Listener {
        override fun onPhoneTakesOver(refusal: Exception?) {
            val interpreter = phone ?: return
            endLiveTurn()
            interpreter.prepare()
            pipeline = interpreter.pipeline
            sourceTag = interpreter.language.translateTag
            phoneTakesOver(refusal)
            if (voiceOn) ensureTts()
            liveGoesOn()
        }

        override fun onHeard(heard: Heard, at: Long) = this@CaptionService.onHeard(heard, at)

        override fun onPhoneIsDone() {
            phone?.translator?.release()
            livePitch.clear() // It is from the sentences that the phone has translated.
            phoneIsDone()
            liveGoesOn()
        }

        override fun onNobodyListens(problem: Exception?) {
            if (onPhone) phoneIsDone()
            showReconnecting()
            val language = spoken.tag ?: sourceTag
            if (problem != null) {
                phoneLanguages = phoneLanguages - phone!!.language
                phoneCannot(problem)
            } else if (language != target?.tag) {
                notice(R.string.backup_unknown_language, Locale.forLanguageTag(language).displayLanguage)
            }
        }
    }

    /** From now on the phone translates, because Gemini refuses to ([refusal]) or can't be reached (null). */
    private fun phoneTakesOver(refusal: Exception?) {
        onPhone = true
        limited = refusal is RateLimitedException
        sayWhyOnPhone(refusal)
        updateIndicator()
        updateNotification()
    }

    private fun phoneIsDone() {
        Log.i(TAG, "The phone is done")
        onPhone = false
        updateIndicator()
        updateNotification()
    }

    private fun sayWhyOnPhone(refusal: Exception?) {
        Log.i(TAG, "The phone translates", refusal)
        when (refusal) {
            null -> notice(R.string.backup_no_connection)
            is RateLimitedException -> notice(R.string.backup_limit_reached)
            else -> notice(R.string.backup_gemini_refuses, refusal.message.orEmpty())
        }
    }

    private fun phoneCannot(e: Exception) {
        Log.w(TAG, "The phone can't translate by itself", e)
        notice(R.string.backup_unavailable, e.message ?: e.javaClass.simpleName)
    }

    // endregion

    // region Controls on the captions

    private val overlayActions = object : CaptionOverlay.Actions {
        override fun onClose() = stopSelf()

        override fun onVoiceToggle() = toggleVoice()

        override fun onPauseToggle() = togglePause()

        override fun onLockChanged(locked: Boolean) {
            this@CaptionService.locked = locked
            CaptionState.locked.value = locked
            updateNotification()
        }

        override fun onOpenSettings() {
            startActivity(
                Intent(this@CaptionService, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }

        override fun onOpenTranscript() {
            val id = transcriptId
            val intent = if (id != null) TranscriptActivity.intent(this@CaptionService, id)
            else Intent(this@CaptionService, TranscriptsActivity::class.java)
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            if (id == null) toast(getString(R.string.transcripts_off))
        }
    }

    private fun togglePause() {
        paused = !paused
        if (paused) {
            stopSpeaking()
            live?.pause()
            backup?.pause()
            flushLiveSegment()
        }
        patienceMs = CONNECTING_MS
        showListening()
        if (!paused) live?.resume()
        overlay?.setPaused(paused)
        updateIndicator()
        updateNotification()
    }

    /** Settings changed (on the captions' toolbar, or in the app while captions run). */
    private fun onSettingChanged(key: String?) {
        when (key) {
            in Prefs.APPEARANCE_KEYS -> {
                showOriginal = prefs.showOriginal
                overlay?.applyAppearance()
                render()
            }
            "voiceRate" -> {
                tts?.baseRate = prefs.voiceRate
                natural?.baseSpeed = prefs.voiceRate
            }
            "voiceChoice" -> {
                natural?.choice = prefs.voiceChoice
                live?.renew()
            }
            "naturalVoice" -> if (engine == TranslationEngine.GEMINI) {
                stopSpeaking()
                closeNaturalVoice()
                if (voiceOn && pipeline != null) ensureVoice()
            }
            "matchVoice" -> tts?.matchVoice = prefs.matchVoice
            "duckOthers" -> focus?.duckOthers = prefs.duckOthers
            "voiceBoost" -> player?.setBoost(prefs.voiceBoost)
            "allowSpeaker" -> {
                if (!voiceAllowed()) stopSpeaking()
                updateInputMute()
                updateVoiceButton()
            }
            "voiceEnabled" -> if (prefs.voiceEnabled != voiceOn) toggleVoice()
        }
    }

    private fun updateIndicator() {
        overlay?.setIndicator(
            when {
                paused -> CaptionIndicator.PAUSED
                connecting -> CaptionIndicator.CONNECTING
                voiceSpeaking -> CaptionIndicator.SPEAKING
                else -> CaptionIndicator.LISTENING
            },
            offline = onPhone,
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onConfigurationChanged()
    }

    // endregion

    // region Spoken translation

    private fun startVoice() {
        focus = VoiceFocus(this, prefs.duckOthers) { stopSpeaking() }
        val monitor = HeadphoneMonitor(this).also { headphones = it }
        monitor.start()
        scope.launch {
            monitor.connected.combine(CaptionState.readingAloud) { _, _ -> }.collect {
                if (!voiceAllowed()) stopSpeaking()
                updateInputMute()
                updateVoiceButton()
            }
        }
    }

    private val headphonesConnected get() = headphones?.connected?.value == true

    private fun voiceAllowed() =
        voiceOn && target != null && (headphonesConnected || prefs.allowSpeaker) && !CaptionState.readingAloud.value

    private fun toggleVoice() {
        voiceOn = !voiceOn
        if (prefs.voiceEnabled != voiceOn) prefs.voiceEnabled = voiceOn
        if (!voiceOn) {
            stopSpeaking()
        } else {
            if (engine != TranslationEngine.LIVE && pipeline != null) ensureVoice()
            if (engine == TranslationEngine.LIVE && onPhone) ensureTts()
            if (!headphonesConnected && !prefs.allowSpeaker) toast(getString(R.string.voice_connect_headphones))
        }
        updateVoiceButton()
    }

    private fun updateVoiceButton() {
        overlay?.setVoiceButton(
            when {
                target == null -> VoiceButton.HIDDEN
                !voiceOn -> VoiceButton.OFF
                !headphonesConnected && !prefs.allowSpeaker -> VoiceButton.WAITING_FOR_HEADPHONES
                else -> VoiceButton.ON
            },
        )
    }

    /** Gets the voice ready that reads finished sentences (Offline / Gemini engines). */
    private fun ensureVoice() {
        if (engine == TranslationEngine.GEMINI && prefs.naturalVoice && natural == null) {
            val output = PcmPlayer(GeminiSpeech.SAMPLE_RATE, prefs.voiceBoost, catchesUp = false, ::onPlayerSpeaking)
            player = output
            val online = { connectionWatch?.connection?.value?.exists != false && (!onPhone || limited) }
            natural = NaturalVoice(
                scope, GeminiSpeech(prefs.geminiApiKey), output, clock, { tts }, online, ::onNaturalVoiceUnavailable,
            ).also {
                it.choice = prefs.voiceChoice
                it.baseSpeed = prefs.voiceRate
            }
        }
        ensureTts()
    }

    private fun onNaturalVoiceUnavailable(e: Exception) {
        Log.w(TAG, "Gemini's voice is unavailable", e)
        toast(getString(R.string.natural_voice_unavailable, e.message ?: e.javaClass.simpleName))
    }

    private fun closeNaturalVoice() {
        val voice = natural ?: return
        voice.close()
        natural = null
        player?.release()
        player = null
    }

    /** Finds a text-to-speech voice for the target language. */
    private fun ensureTts() {
        val t = target ?: return
        if (tts != null || ttsLookup?.isActive == true) return
        ttsLookup = scope.launch {
            when (val result = PhoneVoices.find(this@CaptionService, t.voiceLocale)) {
                is VoiceLookup.Ready -> tts = TtsVoice(result.tts, prefs.voiceRate, clock, ::onPhoneSpeaking)
                    .also { it.matchVoice = prefs.matchVoice }
                is VoiceLookup.NeedsDownload ->
                    if (natural == null) toast(getString(R.string.voice_needs_download, t.displayName()))
                VoiceLookup.Unsupported ->
                    if (natural == null) toast(getString(R.string.voice_unsupported, t.displayName()))
            }
        }
    }

    /** Reads a translation aloud (all but Gemini Live's own). */
    private fun speak(text: String, voice: VoiceType) {
        val speaker = natural ?: tts ?: return
        val geminiIsDone = { engine != TranslationEngine.LIVE || (player?.backlogMs() ?: 0) == 0L }
        turns.speak(geminiIsDone) { speaker.speak(text, voice) }
    }

    private fun stopSpeaking() {
        turns.clear()
        (natural ?: tts)?.stop()
        player?.flush()
    }

    private fun onPhoneSpeaking(speaking: Boolean) {
        phoneSpeaking = speaking
        updateSpeaking()
    }

    private fun onPlayerSpeaking(speaking: Boolean) {
        playerSpeaking = speaking
        updateSpeaking()
    }

    private fun updateSpeaking() {
        val speaking = phoneSpeaking || playerSpeaking
        if (voiceSpeaking == speaking) return
        voiceSpeaking = speaking
        focus?.setSpeaking(speaking)
        updateInputMute()
        updateIndicator()
    }

    private fun updateInputMute() {
        muteInput = useMic && (voiceSpeaking || CaptionState.readingAloud.value) && !headphonesConnected
    }

    // endregion

    // region Transcript

    private fun startTranscript(language: SpeechLanguage) {
        sessionStart = clock()
        if (!prefs.saveTranscripts) return
        val store = TranscriptStore(TranscriptActivity.storeDir(this)).also { transcriptStore = it }
        val now = System.currentTimeMillis()
        val id = store.newId(now)
        val info = TranscriptInfo(
            id = id,
            startedAt = now,
            engine = engine,
            sourceTag = if (engine == TranslationEngine.LIVE) TranscriptInfo.AUTO else language.translateTag,
            targetTag = target?.tag.orEmpty(),
            topic = if (engine.needsApiKey) prefs.topic.trim() else "",
        )
        transcriptId = id
        CaptionState.currentTranscript.value = id
        transcriptIo.execute {
            try {
                transcriptWriter = store.create(info)
            } catch (e: Exception) {
                Log.w(TAG, "Could not start the transcript", e)
            }
        }
    }

    /** Saves one finished line; times are [clock] values. */
    private fun recordLine(original: String, translation: String?, start: Long, end: Long, speaker: SpeakerInfo?) {
        if (transcriptId == null) return
        val line = TranscriptLine(
            startMs = (start - sessionStart).coerceAtLeast(0),
            endMs = (end - sessionStart).coerceAtLeast(0),
            original = original.trim(),
            translation = translation?.trim()?.takeIf { it.isNotEmpty() },
            speaker = speaker?.id,
            voice = speaker?.voice ?: VoiceType.UNKNOWN,
        )
        if (line.original.isEmpty() && line.translation == null) return
        transcriptIo.execute {
            try {
                transcriptWriter?.append(line)
                CaptionState.transcriptVersion.value++
            } catch (e: Exception) {
                Log.w(TAG, "Could not save a transcript line", e)
            }
        }
    }

    /**
     * Gemini Live: the voice type heard in the current speech turn. Gemini doesn't say who is
     * speaking, so there are no speaker numbers here, only man / woman / child.
     */
    private fun liveSpeaker(): SpeakerInfo? =
        VoiceType.fromPitch(livePitch.median()).takeIf { it != VoiceType.UNKNOWN }?.let { SpeakerInfo(null, it) }

    /** Gemini Live: what was said (and its translation) since the last pause becomes one line. */
    private fun flushLiveSegment() {
        val voice = VoiceType.fromPitch(livePitch.take())
        if (liveInput.isBlank() && liveOutput.isBlank()) return
        val now = clock()
        recordLine(liveInput.toString(), liveOutput.toString(), liveSegmentStart ?: now, now, SpeakerInfo(null, voice))
        liveInput.setLength(0)
        liveOutput.setLength(0)
        liveSegmentStart = null
    }

    private fun finishTranscript() {
        val id = transcriptId ?: run {
            transcriptIo.shutdown()
            return
        }
        val store = transcriptStore
        val endedAt = System.currentTimeMillis()
        transcriptIo.execute {
            try {
                val writer = transcriptWriter
                if (writer != null) {
                    val empty = writer.lineCount == 0
                    writer.finish(endedAt)
                    if (empty) store?.delete(id) // Nothing was said: don't keep an empty transcript.
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not finish the transcript", e)
            }
            transcriptWriter = null
            CaptionState.transcriptVersion.value++
        }
        transcriptIo.shutdown()
        transcriptId = null // Nothing more is written after this.
        CaptionState.currentTranscript.value = null
    }

    // endregion

    /** Changes the translation shown, in order with those that wait for their turn in the voice. */
    private fun showTranslation(delayMs: Long = 0, change: SentenceBuffer.() -> Unit) = captionTimer.post(delayMs) {
        translated.change()
        render()
    }

    private fun render() {
        val overlay = overlay ?: return
        val source = original.snapshot()
        val translation = translated.snapshot()
        when {
            target == null -> overlay.setCaption(source, null)
            // What Gemini Live hears comes seconds before its translation.
            engine == TranslationEngine.LIVE && translation.isEmpty -> overlay.setCaption(source, null)
            else -> overlay.setCaption(translation, source.takeIf { showOriginal })
        }
    }

    private fun running() {
        connecting = false
        CaptionState.status.value = CaptionStatus.Running
        showListening()
        updateVoiceButton()
        updateIndicator()
    }

    private fun showListening() {
        overlay?.setStatus(getString(if (paused) R.string.overlay_paused else R.string.listening))
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is granted before the service is started.
    private fun createPlaybackRecord(projection: MediaProjection): AudioRecord {
        val builder = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
        // Our own spoken translation must never be captioned again. Text-to-speech engines play
        // in their own app, so exclude those too when the phone's voice may be used.
        builder.excludeUid(Process.myUid())
        if (target != null && (engine != TranslationEngine.LIVE || phoneLanguages.isNotEmpty())) {
            VoiceAudio.ttsEngineUids(this).filter { it != Process.myUid() }.forEach { builder.excludeUid(it) }
        }
        return AudioRecord.Builder()
            .setAudioFormat(audioFormat())
            .setBufferSizeInBytes(bufferBytes())
            .setAudioPlaybackCaptureConfig(builder.build())
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun createMicRecord(): AudioRecord =
        AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(audioFormat())
            .setBufferSizeInBytes(bufferBytes())
            .build()

    private fun audioFormat() = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(SAMPLE_RATE)
        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
        .build()

    private fun bufferBytes(): Int {
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return maxOf(min, SAMPLE_RATE * 2 * BUFFER_SECONDS)
    }

    private fun status(message: String) {
        CaptionState.status.value = CaptionStatus.Preparing(message)
        overlay?.setStatus(message)
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    /** Says something that is worth knowing only once. */
    private fun notice(message: Int, vararg args: Any) {
        if (shownNotices.add(message)) toast(getString(message, *args))
    }

    private fun fail(e: Throwable) {
        Log.e(TAG, "Caption service failed", e)
        failed = true
        CaptionState.status.value = CaptionStatus.Error(e.message ?: e.javaClass.simpleName)
        stopSelf()
    }

    override fun onDestroy() {
        flushLiveSegment()
        finishTranscript()
        scope.cancel()
        prefsWatcher?.let { prefs.unwatch(it) }
        connectionWatch?.stop()
        backup?.close()
        phone?.close()
        live?.stop()
        pipeline?.close()
        overlay?.hide()
        translator?.close()
        natural?.close()
        tts?.close()
        player?.release()
        focus?.abandon()
        headphones?.stop()
        projection?.let {
            it.unregisterCallback(projectionCallback)
            it.stop()
        }
        CaptionState.locked.value = false
        phoneLanguages = emptyList()
        if (!failed) CaptionState.status.value = CaptionStatus.Idle
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_caption)
            .setContentTitle(getString(if (paused) R.string.notification_paused else R.string.notification_title))
            .setContentText(
                getString(
                    when {
                        locked -> R.string.notification_locked
                        onPhone -> R.string.notification_offline
                        else -> R.string.notification_text
                    },
                ),
            )
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (locked) builder.addAction(0, getString(R.string.control_unlock), serviceIntent(ACTION_UNLOCK, 3))
        builder.addAction(
            0, getString(if (paused) R.string.control_resume else R.string.control_pause), serviceIntent(ACTION_TOGGLE_PAUSE, 2),
        )
        builder.addAction(0, getString(R.string.stop), serviceIntent(ACTION_STOP, 1))
        return builder.build()
    }

    private fun serviceIntent(action: String, requestCode: Int): PendingIntent = PendingIntent.getService(
        this, requestCode, Intent(this, CaptionService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun updateNotification() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    companion object {
        private const val TAG = "CaptionService"
        private const val SAMPLE_RATE = SpeechToText.SAMPLE_RATE

        /**
         * Room for sound that waits while the phone is busy; what doesn't fit is lost. The end of a
         * sentence took 0.7 s to recognize at worst while Khmer was being translated next to it on
         * two PC cores, and phones are slower.
         */
        private const val BUFFER_SECONDS = 5
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "captions"
        private const val ACTION_STOP = "com.livecaption.app.STOP"
        private const val ACTION_TOGGLE_PAUSE = "com.livecaption.app.TOGGLE_PAUSE"
        private const val ACTION_UNLOCK = "com.livecaption.app.UNLOCK"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_PROJECTION_DATA = "projectionData"

        /** A Gemini Live transcript line is cut here if the speaker never pauses. */
        private const val MAX_LIVE_SEGMENT_CHARS = 600

        /** A new connection to Gemini Live takes a second or two. */
        private const val CONNECTING_MS = 5_000L

        /** Translated text appears at most this much later than it arrives (to match the voice). */
        private const val MAX_CAPTION_DELAY_MS = 4_000L

        /** [projectionData] is the screen-capture consent result; null for microphone mode. */
        fun start(context: Context, resultCode: Int = Activity.RESULT_CANCELED, projectionData: Intent? = null) {
            CaptionState.status.value = CaptionStatus.Preparing("")
            val intent = Intent(context, CaptionService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_PROJECTION_DATA, projectionData)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CaptionService::class.java))
        }

        /** Makes locked captions touchable again. */
        fun unlock(context: Context) {
            context.startService(Intent(context, CaptionService::class.java).setAction(ACTION_UNLOCK))
        }
    }
}
