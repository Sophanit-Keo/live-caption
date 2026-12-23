package com.livecaption.app

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit

/** A finished sentence: what was said, by whom, and when. */
class Said(val text: String, val speaker: SpeakerInfo, val start: Long, val end: Long)

/**
 * Captions in one pair of [languages]: listening, translating, reading the translation aloud, and the
 * transcript. Other languages mean another session, so that nothing is left of the old ones. It gets
 * ready while the old one still runs ([prepare]), and then takes its place ([stop], [start]).
 *
 * - Offline / Gemini engines: Vosk transcribes on the phone, the text is translated (ML Kit,
 *   NLLB or Gemini), and the phone's text-to-speech voice or Gemini's reads finished sentences.
 * - Gemini Live engine: the audio itself goes to Gemini Live Translate, which returns
 *   translated speech plus transcripts of both sides.
 * - While Gemini can't be reached, both online engines leave the work to the phone, if it has
 *   the models for that ([BackupTranslator], [LiveBackup]).
 *
 * Everything runs on the main thread, except listening. A problem that ends it also ends [parent].
 */
class CaptionSession(private val host: Host, parent: CoroutineScope, languages: LanguagePair) : AutoCloseable {

    /** What stays the same when the languages change. */
    interface Host {
        val context: Context
        val prefs: Prefs
        val engine: TranslationEngine
        val clock: () -> Long
        val models: OfflineModels
        val geminiKey: GeminiTranslator.Key
        val connection: StateFlow<Connection>
        val overlay: CaptionOverlay?
        val sound: SoundInput

        /** Captions ignore the sound for now. */
        val isPaused: Boolean

        /** The microphone would hear the app's own voice. */
        val isMuted: Boolean

        /** The user wants to hear translations, and whether that is possible at the moment. */
        val isVoiceOn: Boolean
        val isVoiceAllowed: Boolean

        /** The speech recognition for [language], which belongs to the host: the next session may want the same. */
        suspend fun speechIn(language: SpeechLanguage): SpeechToText

        /** What a session does that isn't [isRunning] yet. */
        fun onStatus(message: String)

        /** Somebody listens and translates. */
        fun onRunning()

        /** Says so in place of the captions. */
        fun showListening()

        /** [isConnecting], [onPhone] or [isSpeaking] is different now. */
        fun onChange()

        /** Shows a message to the user. */
        fun tell(message: String)
    }

    var languages = languages
        private set
    private val target = languages.target
    private val context = host.context
    private val prefs = host.prefs
    private val engine = host.engine
    private val clock = host.clock
    private val job = Job(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + job)
    private var started = false
    private var closed = false

    /** Listens to the sound, from [start] on. */
    private var listening: Job? = null

    /** There were captions in other languages before: Gemini accepts the key. */
    private var isChange = false

    /** It has begun to listen and translate; that can still be interrupted ([isConnecting]). */
    var isRunning = false
        private set
    var isConnecting = true
        private set

    /** The phone translates instead of Gemini, and whether that is only because the key's limit is used up. */
    var onPhone = false
        private set
    private var limited = false
    val isSpeaking: Boolean get() = narrator?.isSpeaking == true

    /** Gemini Live writes some Khmer words down in Thai letters: they are replaced. */
    private val spelling =
        if (engine != TranslationEngine.LIVE) null
        else KhmerCorrector.of(target, prefs.translationStyle(), prefs.geminiApiKey, host.geminiKey, textUrl(), clock)
            ?.let { KhmerSpelling(scope, clock, it::correct, ::showCorrected) { e -> Log.w(TAG, "Not corrected", e) } }

    // What is on screen.
    private val original = SentenceBuffer(clock = clock)
    private val translated = SentenceBuffer(clock = clock, spelled = ::spelled)
    private var renderedAt = Long.MIN_VALUE / 2
    private val captionTimer = CaptionScheduler(scope, clock)

    /** The newest piece of [translated] was said like that: it needed no translation. */
    private var untranslated = false
    private val shownNotices = mutableSetOf<Int>()

    private val narrator = target?.let { Narrator(context, scope, prefs, it, clock, host::tell, host::onChange) }
    private var transcript: TranscriptRecorder? = null

    // Offline / Gemini text engines, and the phone's part of Gemini Live.
    private var translator: TextTranslator? = null
    private var pipeline: TranslationPipeline? = null

    /** The language that the phone is listening to. */
    private var heardTag = languages.spoken.translateTag

    /** The sentence being said: since when, and what the voice sounds like. */
    private var sentenceStart: Long? = null
    private var partialSpeaker: SpeakerInfo? = null

    /** Finished sentences that are still being translated, oldest first, and the newest of all. */
    private val waiting = ArrayDeque<Said>()
    private var newest: Said? = null

    // Gemini Live engine.
    private var live: LiveTranslator? = null

    /** Fails if Gemini refuses before captions have [started]. */
    private val connected = CompletableDeferred<Unit>()

    /**
     * Sound on its way to Gemini. After an outage many seconds of it come at once: neither the
     * microphone nor the screen waits until it is sent.
     */
    private val toGemini = Channel<ShortArray>(Channel.UNLIMITED)

    /** The captions that are about to take over hear the same, so that they miss nothing. */
    @Volatile private var successor: CaptionSession? = null

    /** The captions say that Gemini Live is being reconnected. */
    private var reconnecting = false
    private val livePitch = PitchTracker()
    private val liveInput = StringBuilder()
    private val liveOutput = StringBuilder()
    private var liveSegmentStart: Long? = null

    // The phone listens and translates while Gemini Live can't be reached.
    private var backup: LiveBackup? = null
    private var phone: PhoneInterpreter? = null

    /** What the phone can translate by itself, and what is being spoken. */
    private var phoneLanguages = emptyList<SpeechLanguage>()
        set(value) {
            field = value
            if (started) CaptionState.offlineLanguages = value
        }
    private var spoken = SpokenLanguage()

    /** How long to wait for the connection before the phone takes over. */
    private var patienceMs = CONNECTING_MS

    // region From one session to the next

    /** Finds out what the phone can do by itself, for [mayUsePhoneVoice]. */
    suspend fun findModels() {
        if (engine != TranslationEngine.LIVE || !prefs.offlineBackup || target == null) return
        phoneLanguages = SpeechLanguage.ALL.filter { OfflineModels.areInstalled(host.models.forSpeech(it, target)) }
    }

    /** The phone's voice may read the translation: it must not get into the captions again. */
    val mayUsePhoneVoice: Boolean get() = target != null && (engine != TranslationEngine.LIVE || phoneLanguages.isNotEmpty())

    /** Gets ready. The [old] captions go on meanwhile, if there are any, and also after that if it fails. */
    suspend fun prepare(old: CaptionSession?) {
        isChange = old != null
        if (engine == TranslationEngine.LIVE) {
            // The same people go on speaking, in whatever language that is.
            if (old != null && old.languages.spoken == languages.spoken) spoken = old.spoken
            checkConnection(old)
            connect()
            if (old != null) overlap(old)
        } else {
            host.models.fetchSpeech(languages.spoken) { percent ->
                status(
                    if (percent >= 0) context.getString(R.string.status_downloading_speech, percent)
                    else context.getString(R.string.status_unpacking_speech),
                )
            }
            if (target != null) prepareTranslator(target)
            checkConnection(old)
        }
    }

    /** Rather go on in the languages of the [old] captions than wait for the internet in these. */
    private fun checkConnection(old: CaptionSession?) {
        if (old?.onPhone == true && target != null && phoneLanguage() == null && !host.connection.value.exists) {
            throw IOException(context.getString(R.string.no_connection))
        }
    }

    /** Gemini Live takes a second or two to connect: until then, the [old] captions go on. */
    private suspend fun overlap(old: CaptionSession) {
        if (!host.connection.value.exists || old.isConnecting) return
        old.successor = this
        try {
            withTimeoutOrNull(CONNECTING_MS * 2) { connected.await() } ?: run { patienceMs = 0 }
        } catch (e: Exception) {
            if (e !is CancellationException && phoneLanguage() != null) return // The phone does it.
            old.successor = null
            throw e
        }
    }

    /** Captions from now on, beginning with what was said before but is [left] to translate. */
    fun start(left: List<Said> = emptyList()) {
        started = true
        CaptionState.offlineLanguages = phoneLanguages
        startTranscript()
        listening = scope.launch { if (engine == TranslationEngine.LIVE) runLive() else runText(left) }
    }

    /** Whether these captions are also right for the [wanted] languages. */
    fun suits(wanted: LanguagePair): Boolean {
        if (wanted == languages) return true
        // Gemini Live finds out by itself what is spoken: only the phone has to know, when it takes over.
        if (engine != TranslationEngine.LIVE || wanted.target != target || onPhone || isConnecting) return false
        languages = wanted
        heardTag = wanted.spoken.translateTag
        spoken = SpokenLanguage()
        return true
    }

    /** They stay: nothing else is getting ready any more. */
    fun goOn() {
        if (isRunning) host.onRunning()
    }

    /**
     * Ends the captions, and returns when they have let go of the sound. If the [next] ones are the same
     * speech in another language, they get what is left to translate: the sentences whose translation
     * isn't there yet, or else the one on screen.
     */
    suspend fun stop(next: LanguagePair): List<Said> {
        job.cancel()
        listening?.join() // Others may be busy for longer, but nobody has to wait for them.
        val left = when {
            engine == TranslationEngine.LIVE || next.spoken != languages.spoken || next.target == null -> emptyList()
            waiting.isNotEmpty() -> waiting.toList().also { waiting.clear() }
            else -> listOfNotNull(newest?.takeIf { clock() - it.end < STILL_ON_SCREEN_MS })
        }
        close()
        return left
    }

    override fun close() {
        if (closed) return
        closed = true
        job.cancel()
        recordWaiting()
        flushLiveSegment()
        transcript?.finish()
        backup?.close()
        phone?.close()
        live?.stop()
        pipeline?.close()
        translator?.close()
        narrator?.close()
    }

    // endregion

    // region Controls

    /** Captions were paused. */
    fun pause() {
        narrator?.stop()
        live?.pause()
        backup?.pause()
        flushLiveSegment()
        patienceMs = CONNECTING_MS
    }

    fun resume() {
        patienceMs = CONNECTING_MS
        live?.resume()
    }

    fun stopSpeaking() {
        narrator?.stop()
    }

    /** The user switched the voice on or off. */
    fun onVoiceToggled() {
        when {
            !host.isVoiceOn -> narrator?.stop()
            engine != TranslationEngine.LIVE -> if (pipeline != null) prepareVoice()
            onPhone -> narrator?.preparePhone()
        }
    }

    /** A setting changed that can be applied at once. */
    fun onSettingChanged(key: String?) {
        narrator?.onSettingChanged(key)
        when (key) {
            in Prefs.APPEARANCE_KEYS -> render()
            "voiceChoice" -> live?.renew()
            "naturalVoice" -> if (engine == TranslationEngine.GEMINI) {
                narrator?.stop()
                narrator?.closeNatural()
                if (host.isVoiceOn && pipeline != null) prepareVoice()
            }
        }
    }

    // endregion

    // region Offline / Gemini text engines

    private suspend fun prepareTranslator(t: TargetLanguage) {
        if (engine == TranslationEngine.OFFLINE) {
            val offline = host.models.translator(languages.spoken, t)
            translator = offline
            return offline.prepare(::status)
        }
        val gemini = GeminiTranslator(
            prefs.geminiApiKey, languages.spoken.label, t,
            connectingMessage = context.getString(R.string.status_connecting_translation),
            style = prefs.translationStyle(),
            key = host.geminiKey,
            clock = clock,
        )
        // With the phone's own translator behind it, if that is ready to use.
        if (prefs.offlineBackup && OfflineModels.areInstalled(host.models.forText(languages.spoken, t))) {
            phoneLanguages = listOf(languages.spoken)
            val phone = PhoneTranslator(scope) { host.models.translator(languages.spoken, t) }
            val both = BackupTranslator(
                scope, gemini, phone, host.connection, clock, backupEvents, prepared = host.geminiKey.isChecked,
            )
            translator = both
            both.prepare(::status)
        } else {
            translator = gemini
            suggestDownload()
            if (!host.geminiKey.isChecked) gemini.prepare(::status)
        }
    }

    private val backupEvents = object : BackupTranslator.Listener {
        override fun onPhoneTakesOver(refusal: Exception?) = phoneTakesOver(refusal)

        override fun onPhoneIsDone() = phoneIsDone()

        override fun onProblem(e: Exception) = if (e is GeminiException) sayWhyOnPhone(e) else phoneCannot(e)
    }

    private suspend fun runText(left: List<Said>) {
        val speech = host.speechIn(languages.spoken)
        translator?.let {
            pipeline = TranslationPipeline(scope, it, clock, pipelineListener)
            if (host.isVoiceOn) prepareVoice()
        }
        running()
        left.forEach(::caption)
        recognize(speech)
    }

    /** Blocking audio → text loop; runs until the session ends. */
    private suspend fun recognize(speech: SpeechToText) = withContext(Dispatchers.Default) {
        suspend fun show(heard: Heard?) {
            // Even if the session is just ending: the next one, or the transcript, still gets the sentence.
            if (heard != null) withContext(NonCancellable + Dispatchers.Main) { if (!closed) onHeard(heard, clock()) }
        }
        val sound = host.sound
        val buffer = ShortArray(SAMPLE_RATE / 5) // 200 ms
        val silence = ShortArray(buffer.size)
        var wasPaused = false
        sound.start()
        while (isActive) {
            val n = sound.read(buffer)
            if (n == 0) continue
            if (host.isPaused) {
                // Finish the sentence in progress, so it is translated rather than lost.
                if (!wasPaused) show(speech.finish())
                wasPaused = true
                continue
            }
            wasPaused = false
            show(speech.accept(if (host.isMuted) silence else buffer, n))
        }
    }

    /** The phone recognized speech that was heard [at] this time. */
    private fun onHeard(heard: Heard, at: Long) = when (heard) {
        is Heard.Partial -> onPartial(heard.text, heard.voice, at)
        is Heard.Finished -> onFinal(heard.text, heard.speaker, at)
    }

    private fun onPartial(raw: String, voice: VoiceType, at: Long) {
        if (sentenceStart == null) sentenceStart = at
        val text = TextTidy.transcript(raw, heardTag).capitalizeFirst()
        partialSpeaker = SpeakerInfo(null, voice).takeIf { voice != VoiceType.UNKNOWN }
        original.setPending(text, partialSpeaker)
        pipeline?.submitPartial(text, voice)
        renderOriginal()
    }

    private fun onFinal(raw: String, speaker: SpeakerInfo, end: Long) {
        val said = Said(TextTidy.sentence(raw, heardTag), speaker, sentenceStart ?: (end - 1_000), end)
        sentenceStart = null
        partialSpeaker = null
        caption(said)
    }

    private fun caption(said: Said) {
        newest = said
        original.commit(said.text, said.speaker)
        val p = pipeline
        if (p == null) {
            record(said, null)
        } else {
            waiting.addLast(said)
            p.submitFinal(said.text, said.speaker.voice)
        }
        renderOriginal()
    }

    /** The next [count] of the sentences [waiting], which were translated together. */
    private fun takeWaiting(count: Int = 1): Said {
        val all = List(count) { waiting.removeFirstOrNull() }.filterNotNull()
        val now = clock()
        return Said(
            all.joinToString(" ") { it.text }, all.lastOrNull()?.speaker ?: SpeakerInfo.UNKNOWN,
            all.firstOrNull()?.start ?: now, all.lastOrNull()?.end ?: now,
        )
    }

    /** Nobody is going to translate them any more. */
    private fun recordWaiting() {
        waiting.forEach { record(it, null) }
        waiting.clear()
    }

    private val pipelineListener = object : TranslationPipeline.Listener {
        override fun onPartialTranslation(text: String) {
            // In-progress translations are of the sentence still being spoken.
            val speaker = partialSpeaker
            showTranslation { setPending(text, speaker) }
        }

        override fun onFinalTranslation(line: TranslatedLine) {
            val said = takeWaiting(line.parts)
            showTranslation { commit(line.translation, said.speaker) }
            record(said, line.translation)
            if (host.isVoiceAllowed && !host.isPaused) narrator?.read(line.translation, said.speaker.voice)
        }

        override fun onUntranslated(text: String) = record(takeWaiting(), null)

        override fun onRateLimited(retryAfterMs: Long) {
            Log.i(TAG, "Rate limited for $retryAfterMs ms")
            notice(R.string.rate_limited)
        }

        override fun onError(e: Exception) {
            Log.w(TAG, "Translation failed", e)
            notice(R.string.translation_failed, e.message ?: e.javaClass.simpleName)
        }
    }

    /** Gets the voice ready that reads finished sentences. */
    private fun prepareVoice() {
        if (engine == TranslationEngine.GEMINI && prefs.naturalVoice) {
            narrator?.prepareNatural(online = { host.connection.value.exists && (!onPhone || limited) })
        }
        narrator?.preparePhone()
    }

    // endregion

    // region Gemini Live engine

    /** Begins to connect. What Gemini hears until captions have [started] is what [listenTo] gets. */
    private fun connect() {
        val t = target!!
        status(context.getString(R.string.status_connecting_live))
        val hasBackup = phoneLanguages.isNotEmpty()
        // Notice dead connections quickly and reconnect.
        val client = Gemini.http.newBuilder()
            .pingInterval(if (hasBackup) LiveBackup.PING_SECONDS else 10, TimeUnit.SECONDS).build()
        val url = liveUrl(prefs.geminiApiKey)
        val instruction = LiveTranslator.instructionFor(prefs.translationStyle(), t.englishName)
        val translator = LiveTranslator(
            scope,
            { listener, model ->
                LiveTranslateSession(
                    client, url, t.live!!, listener, instruction, model, prefs.voiceChoice.livePreset, t.transcriptCode,
                )
            },
            liveEvents,
            canWait = hasBackup || isChange,
        )
        live = translator
        if (hasBackup) {
            backup = LiveBackup(scope, clock, { toGemini.trySend(it) }, { interpreter()?.speech }, liveBackupEvents)
        } else {
            suggestDownload()
        }
        translator.start()
        scope.launch {
            var network = host.connection.value.network
            host.connection.collect { now ->
                if (!now.exists || now.network != network) translator.networkLost()
                if (!now.exists) return@collect
                network = now.network
                translator.networkBack()
            }
        }
        scope.launch { sendToGemini() }
    }

    private suspend fun runLive() {
        if (host.isPaused) live?.pause()
        if (connected.isCompleted) {
            try {
                connected.await()
                liveGoesOn()
            } catch (refusal: IOException) {
                goOnWithoutGemini(refusal)
            }
        } else {
            status(context.getString(R.string.status_connecting_live))
            backup?.geminiLost(if (host.connection.value.exists) patienceMs else 0)
        }
        streamAudio()
    }

    /** Passes on the captured audio in 100 ms pieces until the session ends. */
    private suspend fun streamAudio() = withContext(Dispatchers.Default) {
        val sound = host.sound
        sound.start()
        while (isActive) {
            val samples = ShortArray(SAMPLE_RATE / 10)
            val n = sound.read(samples)
            if (n == 0 || host.isPaused) continue
            if (host.isMuted) samples.fill(0) else livePitch.feed(samples, n)
            val piece = if (n == samples.size) samples else samples.copyOf(n)
            listenTo(piece)
            successor?.listenTo(piece)
        }
    }

    private fun listenTo(piece: ShortArray) {
        backup?.feed(piece) ?: toGemini.trySend(piece)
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
        if (!isRunning) running() else if (reconnecting) host.showListening()
        reconnecting = false
        isConnecting = false
        host.onChange()
    }

    private fun showReconnecting() {
        isConnecting = true
        reconnecting = true
        host.onChange()
        host.overlay?.setStatus(context.getString(R.string.status_reconnecting_live))
    }

    /** Captions that work go on if the phone can do it. */
    private fun goOnWithoutGemini(refusal: Exception) {
        if (onPhone) sayWhyOnPhone(refusal) else backup?.geminiLost(refusal = refusal)
        if (onPhone) live?.retryLater() else throw refusal
    }

    private val liveEvents = object : LiveTranslator.Events {
        override fun onConnected() {
            patienceMs = LiveBackup.PATIENCE_MS
            backup?.geminiReady()
            connected.complete(Unit)
            if (started && !onPhone) liveGoesOn() // Otherwise Gemini waits until the phone is done with its sentence.
        }

        override fun onReconnecting() {
            if (!started) return
            val b = backup ?: return showReconnecting()
            b.geminiLost(patienceMs)
            while (toGemini.tryReceive().isSuccess) Unit // Not for the next connection: the backup has kept it.
            if (onPhone) return
            isConnecting = true
            host.onChange()
        }

        override fun onInputTranscript(text: String, interim: Boolean, language: String?) {
            val speaker = liveSpeaker()
            if (interim) {
                original.setPending(text, speaker)
            } else {
                if (language != null) spoken.heard(language, text)
                spelling?.heard(text)
                original.append(text, speaker)
                // Gemini keeps quiet about what is said in the language it translates into.
                if (language != null && target?.isSpokenAs(language) == true) showTranslated(text, speaker, untranslated = true)
                if (liveSegmentStart == null) liveSegmentStart = clock()
                liveInput.append(text)
                if (liveInput.length > MAX_LIVE_SEGMENT_CHARS) flushLiveSegment()
            }
            renderOriginal()
        }

        override fun onOutputTranscript(text: String) {
            backup?.geminiTranslated()
            spelling?.append(text)
            liveOutput.append(text)
            // Show the words when the voice says them, not seconds earlier.
            val delayMs = if (host.isVoiceAllowed && prefs.syncCaptions) narrator?.lagMs ?: 0 else 0
            showTranslated(text, liveSpeaker(), untranslated = false, delayMs.coerceAtMost(MAX_CAPTION_DELAY_MS))
        }

        override fun onAudio(pcm: ByteArray, sampleRate: Int) {
            if (started && host.isVoiceAllowed && !host.isPaused) narrator?.play(pcm, sampleRate)
        }

        override fun onTurnComplete() = endLiveTurn()

        override fun onInterrupted() {
            narrator?.interrupt()
        }

        override fun onFatal(message: String) {
            val refusal = IOException(message)
            when {
                !started && connected.completeExceptionally(refusal) -> Unit // Whoever waits for the connection gets to know.
                isRunning || isChange -> goOnWithoutGemini(refusal)
                else -> throw refusal
            }
        }
    }

    /** The next piece of the translation, or of what was said in its language anyway: each has its own lines. */
    private fun showTranslated(text: String, speaker: SpeakerInfo?, untranslated: Boolean, delayMs: Long = 0) =
        showTranslation(delayMs) {
            if (untranslated != this@CaptionSession.untranslated) endSegment()
            this@CaptionSession.untranslated = untranslated
            append(text, speaker)
        }

    private fun endLiveTurn() {
        spelling?.endSentence()
        flushLiveSegment()
        original.endSegment()
        showTranslation { endSegment() }
    }

    /**
     * The voice type heard in the current speech turn. Gemini doesn't say who is speaking, so there
     * are no speaker numbers here, only man / woman / child.
     */
    private fun liveSpeaker(): SpeakerInfo? =
        VoiceType.fromPitch(livePitch.median()).takeIf { it != VoiceType.UNKNOWN }?.let { SpeakerInfo(null, it) }

    /** What was said (and its translation) since the last pause becomes one line of the transcript. */
    private fun flushLiveSegment() {
        val voice = VoiceType.fromPitch(livePitch.take())
        if (liveInput.isBlank() && liveOutput.isBlank()) return
        val now = clock()
        val start = liveSegmentStart ?: now
        val translation = liveOutput.toString()
        record(Said(liveInput.toString(), SpeakerInfo(null, voice), start, now), spelled(translation))
        spelling?.keep(translation) { transcript?.correct(start, it) }
        liveInput.setLength(0)
        liveOutput.setLength(0)
        liveSegmentStart = null
    }

    /** What Gemini Live wrote, as it can be shown at this moment. */
    private fun spelled(text: String): String = spelling?.shown(text) ?: text

    /** Some of the words are spelled right now: also those that are still on the screen. */
    private fun showCorrected() {
        if (!isConnecting) renderTranslation()
    }

    // endregion

    // region The phone translates while Gemini can't be reached

    /** The phone could go on without internet if it had the models: says so when that would help. */
    private fun suggestDownload() {
        if (!prefs.offlineBackup || target?.offline != true) return
        scope.launch {
            host.connection.first { !it.exists }
            notice(R.string.backup_not_downloaded)
        }
    }

    /** Gemini Live's stand-in for speech in [language]. The models are loaded when they are needed. */
    private inner class PhoneInterpreter(val language: SpeechLanguage) : AutoCloseable {
        val speech = Standby(scope) { host.models.speech(language) }
        val translator = PhoneTranslator(scope) { host.models.translator(language, target!!) }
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

    /** What is being spoken now, or null if the phone has no models for that. */
    private fun phoneLanguage(): SpeechLanguage? {
        val chosen = languages.spoken
        val tag = spoken.tag ?: chosen.translateTag
        return (listOf(chosen) + phoneLanguages).firstOrNull { it.translateTag == tag && it in phoneLanguages }
    }

    /** The phone's stand-in for what is being spoken now, or null if it has no models for that. */
    private fun interpreter(): PhoneInterpreter? {
        val language = phoneLanguage() ?: return null
        phone?.takeIf { it.language == language }?.let { return it }
        phone?.close()
        recordWaiting()
        return PhoneInterpreter(language).also { phone = it }
    }

    private val liveBackupEvents = object : LiveBackup.Listener {
        override fun onPhoneTakesOver(refusal: Exception?) {
            val interpreter = phone ?: return
            endLiveTurn()
            interpreter.prepare()
            pipeline = interpreter.pipeline
            heardTag = interpreter.language.translateTag
            phoneTakesOver(refusal)
            if (host.isVoiceOn) narrator?.preparePhone()
            liveGoesOn()
        }

        override fun onHeard(heard: Heard, at: Long) = this@CaptionSession.onHeard(heard, at)

        override fun onPhoneIsDone() {
            phone?.translator?.release()
            livePitch.clear() // It is from the sentences that the phone has translated.
            phoneIsDone()
            liveGoesOn()
        }

        override fun onNobodyListens(problem: Exception?) {
            if (onPhone) phoneIsDone()
            showReconnecting()
            val language = spoken.tag ?: heardTag
            if (problem != null) {
                phoneLanguages = phoneLanguages - phone!!.language
                phoneCannot(problem)
            } else if (target?.isSpokenAs(language) != true) {
                notice(R.string.backup_unknown_language, Locale.forLanguageTag(language).displayLanguage)
            }
        }
    }

    /** From now on the phone translates, because Gemini refuses to ([refusal]) or can't be reached (null). */
    private fun phoneTakesOver(refusal: Exception?) {
        onPhone = true
        limited = refusal is RateLimitedException
        sayWhyOnPhone(refusal)
        host.onChange()
    }

    private fun phoneIsDone() {
        Log.i(TAG, "The phone is done")
        onPhone = false
        host.onChange()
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

    // region What the user sees

    /** From any thread. It may come too late: when captions already run, or are over. */
    private fun status(message: String) {
        scope.launch { if (!isRunning) host.onStatus(message) }
    }

    private fun running() {
        isConnecting = false
        isRunning = true
        host.onRunning()
        host.showListening()
    }

    /** Says something that is worth knowing only once. */
    private fun notice(message: Int, vararg args: Any) {
        if (shownNotices.add(message)) host.tell(context.getString(message, *args))
    }

    /** Changes the translation shown, in order with those that wait for their turn in the voice. */
    private fun showTranslation(delayMs: Long = 0, change: SentenceBuffer.() -> Unit) = captionTimer.post(delayMs) {
        translated.change()
        renderTranslation()
    }

    /** The captions haven't changed for so long that the overlay has cleared them. What was there doesn't come back. */
    private val areGone: Boolean get() = clock() - renderedAt > STILL_ON_SCREEN_MS

    /** There are new words, or only the sentence before the pause has ended or is corrected. */
    private fun renderTranslation() {
        if (!areGone || !translated.isOver) render()
    }

    /** Somebody speaks. After a pause, that isn't translated yet. */
    private fun renderOriginal() {
        if (areGone) translated.clear()
        render()
    }

    private fun render() {
        if (!started) return
        val overlay = host.overlay ?: return
        renderedAt = clock()
        val source = original.snapshot()
        val translation = translated.snapshot()
        when {
            target == null -> overlay.setCaption(source, null)
            // What Gemini Live hears comes seconds before its translation.
            engine == TranslationEngine.LIVE && translation.isEmpty -> overlay.setCaption(source, null)
            else -> overlay.setCaption(translation, source.takeIf { prefs.showOriginal && !untranslated })
        }
    }

    // endregion

    // region Transcript

    private fun startTranscript() {
        if (!prefs.saveTranscripts) return
        val store = TranscriptStore(TranscriptActivity.storeDir(context))
        val now = System.currentTimeMillis()
        val info = TranscriptInfo(
            id = store.newId(now),
            startedAt = now,
            engine = engine,
            sourceTag = if (engine == TranslationEngine.LIVE) TranscriptInfo.AUTO else languages.spoken.translateTag,
            targetTag = target?.tag.orEmpty(),
            topic = if (engine.needsApiKey) prefs.topic.trim() else "",
        )
        transcript = TranscriptRecorder(store, info, clock)
    }

    private fun record(said: Said, translation: String?) {
        transcript?.add(said.text, translation, said.start, said.end, said.speaker)
    }

    // endregion

    companion object {
        private const val TAG = "CaptionSession"
        private const val SAMPLE_RATE = SpeechToText.SAMPLE_RATE

        /** A Gemini Live transcript line is cut here if the speaker never pauses. */
        private const val MAX_LIVE_SEGMENT_CHARS = 600

        /** A new connection to Gemini Live takes a second or two. */
        private const val CONNECTING_MS = 5_000L

        /** Translated text appears at most this much later than it arrives (to match the voice). */
        private const val MAX_CAPTION_DELAY_MS = 4_000L

        /** A sentence that ended longer ago than this isn't on screen any more, or not for long. */
        private const val STILL_ON_SCREEN_MS = 8_000L

        /** Where Gemini Live is, for a key, and where its text models are. (Tests have their own.) */
        internal var liveUrl: (apiKey: String) -> String = LiveTranslator::url
        internal var textUrl: () -> String = { Gemini.BASE_URL }
    }
}
