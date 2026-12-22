package com.livecaption.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.TypefaceSpan
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.text.buildSpannedString
import androidx.core.text.inSpans
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.mlkit.nl.translate.TranslateLanguage
import com.livecaption.app.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs

    private val catalog by lazy { TargetLanguage.catalog(TranslateLanguage.getAllLanguages()) }

    /** Entries of the "Translate to" list; null is "no translation". */
    private var targets: List<TargetLanguage?> = emptyList()

    /** Used to check and preview the phone's voice for the chosen language, and Gemini's. */
    private var previewTts: TextToSpeech? = null
    private var previewPlayer: PcmPlayer? = null
    private var previewJob: Job? = null
    private var voiceCheck: Job? = null

    /** Looks which models for translating without internet are on this phone. */
    private var backupCheck: Job? = null

    private val starter = CaptionStarter(this) { if (it == CaptionStarter.Outcome.STARTED) releasePreview() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }

        bindSettings()
        binding.toggle.setOnClickListener {
            if (CaptionState.status.value.isActive) CaptionService.stop(this) else starter.start()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { CaptionState.status.collect(::showStatus) }
                // Captions download what they need themselves.
                launch { merge(DownloadService.status, CaptionState.status).collect { refreshBackup() } }
            }
        }
    }

    /** The adb command at the end of the device-audio hint, for the copy button. */
    private var captureCommand = ""

    /**
     * Explains the audio source. For device audio that includes Android's screen-sharing
     * question and the adb command that turns it off (or, once off, back on). Checked again
     * on every return to the app, e.g. after running adb.
     */
    private fun updateAudioSourceHint() = with(binding) {
        if (prefs.useMicrophone) {
            audioSourceHint.setText(R.string.source_mic_hint)
            return@with
        }
        val skipped = CapturePrompt.isSkipped(this@MainActivity)
        captureCommand = if (skipped) CapturePrompt.resetCommand(packageName) else CapturePrompt.allowCommand(packageName)
        audioSourceHint.text = buildSpannedString {
            append(getString(R.string.source_device_hint))
            append("\n\n")
            append(getString(if (skipped) R.string.capture_prompt_skipped else R.string.capture_prompt_hint))
            append("\n")
            val copy = object : ClickableSpan() {
                override fun onClick(widget: View) = copyCaptureCommand()
            }
            inSpans(TypefaceSpan("monospace"), copy) { append(captureCommand) }
            append("\n")
            append(getString(R.string.tap_to_copy))
        }
    }

    private fun copyCaptureCommand() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.copy_command), captureCommand))
        // Android 13 and later confirm copies themselves.
        if (Build.VERSION.SDK_INT < 33) toast(R.string.command_copied)
    }

    override fun onStart() {
        super.onStart()
        // The user may have just installed a voice in the text-to-speech settings.
        refreshVoice()
        // The captions' toolbar may have changed the look meanwhile.
        loadSubtitleSettings()
        // Opening the app is a way out of locked captions.
        if (CaptionState.locked.value) CaptionService.unlock(this)
        // The screen-sharing question may have been turned on or off over adb meanwhile.
        updateAudioSourceHint()
    }

    override fun onStop() {
        releasePreview()
        super.onStop()
    }

    private fun bindSettings() = with(binding) {
        engine.check(
            when (prefs.engine) {
                TranslationEngine.OFFLINE -> R.id.engineOffline
                TranslationEngine.GEMINI -> R.id.engineGemini
                TranslationEngine.LIVE -> R.id.engineLive
            },
        )
        engine.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.engine = when (checkedId) {
                R.id.engineGemini -> TranslationEngine.GEMINI
                R.id.engineLive -> TranslationEngine.LIVE
                else -> TranslationEngine.OFFLINE
            }
            onEngineChanged()
        }

        apiKey.setText(prefs.geminiApiKey)
        apiKey.doAfterTextChanged { prefs.geminiApiKey = it?.toString()?.trim().orEmpty() }
        topic.setText(prefs.topic)
        topic.doAfterTextChanged { prefs.topic = it?.toString().orEmpty() }
        tone.check(
            when (prefs.tone) {
                Tone.NATURAL -> R.id.toneNatural
                Tone.POLITE -> R.id.tonePolite
                Tone.CASUAL -> R.id.toneCasual
            },
        )
        tone.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.tone = when (checkedId) {
                R.id.tonePolite -> Tone.POLITE
                R.id.toneCasual -> Tone.CASUAL
                else -> Tone.NATURAL
            }
        }
        terms.setText(prefs.terms)
        terms.doAfterTextChanged { prefs.terms = it?.toString().orEmpty() }

        for (list in listOf(sourceLanguage, backupLanguage)) {
            list.adapter = dropdown(SpeechLanguage.ALL)
            list.setSelection(SpeechLanguage.ALL.indexOf(selectedSource()))
            list.onSelected(::onSourceSelected)
        }

        targetLanguage.onSelected {
            prefs.targetTag = targets.getOrNull(it)?.tag.orEmpty()
            updateHints()
            refreshVoice()
            refreshBackup()
            updatePreview()
        }

        offlineBackup.isChecked = prefs.offlineBackup
        offlineBackup.setOnCheckedChangeListener { _, checked ->
            prefs.offlineBackup = checked
            if (!checked) DownloadService.cancel(this@MainActivity)
            refreshBackup()
        }
        backupDownload.setOnClickListener { onBackupButton() }

        audioSource.check(if (prefs.useMicrophone) R.id.sourceMic else R.id.sourceDevice)
        audioSourceHint.movementMethod = LinkMovementMethod.getInstance() // the tappable adb command
        updateAudioSourceHint()
        audioSource.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.useMicrophone = checkedId == R.id.sourceMic
            updateAudioSourceHint()
        }

        voiceEnabled.isChecked = prefs.voiceEnabled
        voiceEnabled.setOnCheckedChangeListener { _, checked ->
            prefs.voiceEnabled = checked
            refreshVoice()
        }
        naturalVoice.isChecked = prefs.naturalVoice
        naturalVoice.setOnCheckedChangeListener { _, checked ->
            prefs.naturalVoice = checked
            refreshVoice()
        }
        voiceChoice.check(
            when (prefs.voiceChoice) {
                VoiceChoice.AUTO -> R.id.voiceAuto
                VoiceChoice.WOMAN -> R.id.voiceWoman
                VoiceChoice.MAN -> R.id.voiceMan
            },
        )
        voiceChoice.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.voiceChoice = when (checkedId) {
                R.id.voiceWoman -> VoiceChoice.WOMAN
                R.id.voiceMan -> VoiceChoice.MAN
                else -> VoiceChoice.AUTO
            }
        }
        voiceRate.value = prefs.voiceRate.coerceIn(voiceRate.valueFrom, voiceRate.valueTo)
        voiceRate.addOnChangeListener { _, value, _ -> prefs.voiceRate = value }
        duckOthers.isChecked = prefs.duckOthers
        duckOthers.setOnCheckedChangeListener { _, checked -> prefs.duckOthers = checked }
        allowSpeaker.isChecked = prefs.allowSpeaker
        allowSpeaker.setOnCheckedChangeListener { _, checked -> prefs.allowSpeaker = checked }
        voiceBoost.isChecked = prefs.voiceBoost
        voiceBoost.setOnCheckedChangeListener { _, checked -> prefs.voiceBoost = checked }
        testVoice.setOnClickListener { previewVoice() }

        subtitleStyle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.subtitleStyle = when (checkedId) {
                R.id.styleOutline -> SubtitleStyle.OUTLINE
                R.id.styleContrast -> SubtitleStyle.CONTRAST
                else -> SubtitleStyle.BOX
            }
            updatePreview()
        }
        alignment.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.centered = checkedId == R.id.alignCenter
            updatePreview()
        }
        textSize.addOnChangeListener { _, value, fromUser -> if (fromUser) setAppearance { prefs.textSizeSp = value } }
        boxOpacity.addOnChangeListener { _, value, fromUser -> if (fromUser) setAppearance { prefs.boxOpacity = value } }
        captionLines.addOnChangeListener { _, value, fromUser ->
            if (fromUser) setAppearance { prefs.captionLines = value.toInt() }
        }
        showOriginal.setOnCheckedChangeListener { _, checked -> setAppearance { prefs.showOriginal = checked } }
        sentenceMode.setOnCheckedChangeListener { _, checked -> setAppearance { prefs.sentenceMode = checked } }
        syncCaptions.setOnCheckedChangeListener { _, checked -> prefs.syncCaptions = checked }
        showSpeakers.setOnCheckedChangeListener { _, checked -> setAppearance { prefs.showSpeakers = checked } }
        identifySpeakers.isChecked = prefs.identifySpeakers
        identifySpeakers.setOnCheckedChangeListener { _, checked -> prefs.identifySpeakers = checked }
        matchVoice.isChecked = prefs.matchVoice
        matchVoice.setOnCheckedChangeListener { _, checked -> prefs.matchVoice = checked }
        saveTranscripts.isChecked = prefs.saveTranscripts
        saveTranscripts.setOnCheckedChangeListener { _, checked -> prefs.saveTranscripts = checked }
        openTranscripts.setOnClickListener { startActivity(Intent(this@MainActivity, TranscriptsActivity::class.java)) }
        addTile.setOnClickListener { CaptionTileService.add(this@MainActivity) }
        loadSubtitleSettings()

        onEngineChanged()
    }

    private inline fun setAppearance(change: () -> Unit) {
        change()
        updatePreview()
    }

    /** Puts the subtitle settings on screen (they may also be changed from the captions' toolbar). */
    private fun loadSubtitleSettings() = with(binding) {
        subtitleStyle.check(
            when (prefs.subtitleStyle) {
                SubtitleStyle.BOX -> R.id.styleBox
                SubtitleStyle.OUTLINE -> R.id.styleOutline
                SubtitleStyle.CONTRAST -> R.id.styleContrast
            },
        )
        alignment.check(if (prefs.centered) R.id.alignCenter else R.id.alignLeft)
        textSize.value = prefs.textSizeSp.coerceIn(textSize.valueFrom, textSize.valueTo)
        boxOpacity.value = (Math.round(prefs.boxOpacity * 20) / 20f).coerceIn(boxOpacity.valueFrom, boxOpacity.valueTo)
        captionLines.value = prefs.captionLines.toFloat().coerceIn(captionLines.valueFrom, captionLines.valueTo)
        showOriginal.isChecked = prefs.showOriginal
        sentenceMode.isChecked = prefs.sentenceMode
        showSpeakers.isChecked = prefs.showSpeakers
        syncCaptions.isChecked = prefs.syncCaptions
        updatePreview()
    }

    /** Draws the sample subtitles with the current settings. */
    private fun updatePreview() = with(binding) {
        val appearance = prefs.appearance()
        preview.apply(appearance)
        // The background slider only matters for the box style.
        val boxStyle = appearance.style == SubtitleStyle.BOX
        boxOpacity.isEnabled = boxStyle
        backgroundLabel.alpha = if (boxStyle) 1f else 0.5f
        // Two sentences, so both subtitle layouts can be seen.
        val target = selectedTarget()
        val woman = SpeakerInfo(1, VoiceType.WOMAN)
        val man = SpeakerInfo(2, VoiceType.MAN)
        fun twoSpeakers(first: String, second: String) =
            SentenceSnapshot(listOf(Sentence(first, woman)), second, second.length, man)
        val english = twoSpeakers(getString(R.string.preview_first), getString(R.string.preview_second))
        val sample = target?.let { PREVIEW_SAMPLES[it.tag] }?.let { (first, second) -> twoSpeakers(first, second) }
        if (target == null) preview.setCaption(english, null) else preview.setCaption(sample ?: english, english)
    }

    private fun onEngineChanged() = with(binding) {
        val current = prefs.engine
        engineHint.setText(
            when (current) {
                TranslationEngine.OFFLINE -> R.string.engine_hint_offline
                TranslationEngine.GEMINI -> R.string.engine_hint_gemini
                TranslationEngine.LIVE -> R.string.engine_hint_live
            },
        )
        onlineSettings.isVisible = current.needsApiKey
        syncCaptions.isVisible = current == TranslationEngine.LIVE
        // Gemini Live recognises the spoken language by itself.
        sourceLanguage.isVisible = current != TranslationEngine.LIVE
        sourceAuto.isVisible = current == TranslationEngine.LIVE

        val locale = resources.configuration.locales[0]
        val supported = catalog.filter { it.supports(current) }.sortedBy { it.displayName(locale) }
        targets = (if (current == TranslationEngine.LIVE) emptyList() else listOf(null)) + supported
        targetLanguage.adapter = dropdown(targets.map { it?.displayName(locale) ?: getString(R.string.no_translation) })
        val saved = targets.indexOfFirst { it?.tag == prefs.targetTag }
        val index = when {
            saved >= 0 -> saved
            current == TranslationEngine.LIVE -> targets.indexOfFirst { it?.tag == TargetLanguage.KHMER }.coerceAtLeast(0)
            else -> 0
        }
        targetLanguage.setSelection(index)
        prefs.targetTag = targets.getOrNull(index)?.tag.orEmpty()
        updateHints()
        refreshVoice()
        refreshBackup()
    }

    /** One choice for all engines, also for what listens when Gemini Live can't. */
    private fun onSourceSelected(index: Int) = with(binding) {
        prefs.sourceModel = SpeechLanguage.ALL[index].modelName
        // Each list reports a new selection, which comes back here.
        listOf(sourceLanguage, backupLanguage).forEach { if (it.selectedItemPosition != index) it.setSelection(index) }
        refreshBackup()
    }

    private fun updateHints() {
        binding.offlineKhmerHint.isVisible =
            prefs.engine == TranslationEngine.OFFLINE && prefs.targetTag == TargetLanguage.KHMER
    }

    private fun selectedSource(): SpeechLanguage = SpeechLanguage.byModelName(prefs.sourceModel)

    private fun selectedTarget(): TargetLanguage? = catalog.firstOrNull { it.tag == prefs.targetTag }

    /** Shows whether this phone can translate without Gemini, and offers what it takes. */
    private fun refreshBackup() = with(binding) {
        backupCheck?.cancel()
        val source = selectedSource()
        val target = selectedTarget()
        val live = prefs.engine == TranslationEngine.LIVE
        // The Gemini engine doesn't translate what is already in the right language.
        backupSettings.isVisible = prefs.engine.needsApiKey && target != null && (live || source.translateTag != target.tag)
        if (target == null) return@with
        offlineBackup.isVisible = target.offline
        backupHint.text = if (target.offline) getString(R.string.offline_backup_hint)
        else getString(R.string.offline_backup_impossible, target.displayName())
        backupModels.isVisible = target.offline && prefs.offlineBackup
        backupLanguageSettings.isVisible = live
        val status = DownloadService.status.value
        backupProgress.isVisible = status is DownloadStatus.Running
        backupDownload.setText(if (status is DownloadStatus.Running) R.string.cancel else R.string.download)
        if (status is DownloadStatus.Running) {
            backupStatus.text = getString(R.string.download_progress, status.what, status.percent)
            backupProgress.setProgressCompat(status.percent, true)
            backupDownload.isVisible = true
            return@with
        }
        val models = OfflineModels(this@MainActivity).forSpeech(source, target)
        if (models == null) {
            backupStatus.setText(R.string.offline_backup_same_language)
            backupDownload.isVisible = false
            return@with
        }
        backupCheck = lifecycleScope.launch {
            val missingMb = models.filterNot { it.isInstalled() }.sumOf { it.sizeMb }
            backupDownload.isVisible = missingMb > 0
            backupStatus.text = when {
                missingMb == 0 && CaptionState.status.value == CaptionStatus.Running && source !in CaptionState.offlineLanguages ->
                    getString(R.string.offline_backup_restart)
                missingMb == 0 -> getString(R.string.offline_backup_ready, source.label, target.displayName())
                status is DownloadStatus.Failed && status.what == DownloadService.nameOf(source, target) ->
                    getString(R.string.download_failed, status.message)
                else -> getString(R.string.offline_backup_needs_download, missingMb)
            }
        }
    }

    private fun onBackupButton() {
        if (DownloadService.status.value is DownloadStatus.Running) return DownloadService.cancel(this)
        DownloadService.start(this, selectedSource(), selectedTarget() ?: return)
    }

    /** Shows how the translation will be spoken, and checks that a voice exists for the language. */
    private fun refreshVoice() = with(binding) {
        voiceCheck?.cancel()
        releasePreview()
        val target = selectedTarget()
        voiceSettings.isVisible = prefs.voiceEnabled
        naturalVoiceSettings.isVisible = target != null && prefs.engine == TranslationEngine.GEMINI
        val geminiSpeaks = target != null && (prefs.engine == TranslationEngine.LIVE || naturalVoiceOn)
        voiceChoiceSettings.isVisible = geminiSpeaks
        voiceBoost.isVisible = geminiSpeaks
        ttsSettings.isVisible = false
        when {
            target == null -> voiceHint.setText(R.string.voice_hint_no_target)
            prefs.engine == TranslationEngine.LIVE -> voiceHint.setText(R.string.voice_hint_live)
            else -> {
                voiceHint.setText(R.string.voice_hint_tts)
                if (prefs.voiceEnabled) checkPhoneVoice(target)
            }
        }
    }

    /** Finished sentences are read by Gemini's voice instead of the phone's. */
    private val naturalVoiceOn get() = prefs.engine == TranslationEngine.GEMINI && prefs.naturalVoice

    private fun checkPhoneVoice(target: TargetLanguage) = with(binding) {
        val name = target.displayName(resources.configuration.locales[0])
        ttsSettings.isVisible = true
        voiceStatus.text = getString(R.string.voice_checking, name)
        installVoice.isVisible = false
        testVoice.isVisible = naturalVoiceOn
        voiceCheck = lifecycleScope.launch {
            when (val result = PhoneVoices.find(this@MainActivity, target.voiceLocale)) {
                is VoiceLookup.Ready -> {
                    previewTts = result.tts
                    voiceStatus.text = getString(R.string.voice_ready, result.engineLabel)
                    testVoice.isVisible = true
                }
                is VoiceLookup.NeedsDownload -> {
                    voiceStatus.text = getString(R.string.voice_missing, name)
                    installVoice.setText(R.string.voice_install)
                    installVoice.setOnClickListener { installVoiceData(result.enginePackage) }
                    installVoice.isVisible = true
                }
                VoiceLookup.Unsupported -> {
                    voiceStatus.text = getString(R.string.voice_none, name)
                    installVoice.setText(R.string.voice_get_google)
                    installVoice.setOnClickListener { openStore(GOOGLE_TTS_PACKAGE) }
                    installVoice.isVisible = true
                }
            }
        }
    }

    private fun previewVoice() {
        val target = selectedTarget() ?: return
        if (naturalVoiceOn) return previewNaturalVoice(target)
        val tts = previewTts ?: return
        tts.setAudioAttributes(VoiceAudio.attributes)
        tts.setSpeechRate(prefs.voiceRate)
        tts.speak(voiceSample(target), TextToSpeech.QUEUE_FLUSH, null, "preview")
    }

    private fun previewNaturalVoice(target: TargetLanguage) {
        if (prefs.geminiApiKey.isEmpty()) return toast(R.string.need_api_key)
        val player = previewPlayer ?: PcmPlayer(GeminiSpeech.SAMPLE_RATE, prefs.voiceBoost, catchesUp = false) {}
            .also { previewPlayer = it }
        player.flush()
        player.setBoost(prefs.voiceBoost)
        player.setSpeed(prefs.voiceRate)
        previewJob?.cancel()
        previewJob = lifecycleScope.launch {
            // The voice takes a moment to arrive; another tap would only start over.
            binding.testVoice.isEnabled = false
            try {
                val voice = prefs.voiceChoice.presetFor(VoiceType.UNKNOWN)
                GeminiSpeech(prefs.geminiApiKey).speak(voiceSample(target), voice, player::enqueue)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = getString(R.string.natural_voice_failed, e.message ?: e.javaClass.simpleName)
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            } finally {
                binding.testVoice.isEnabled = true
            }
        }
    }

    private fun releasePreview() {
        previewTts?.shutdown()
        previewTts = null
        previewJob?.cancel()
        previewPlayer?.release()
        previewPlayer = null
    }

    private fun installVoiceData(enginePackage: String) {
        try {
            startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).setPackage(enginePackage))
        } catch (e: ActivityNotFoundException) {
            try {
                startActivity(Intent("com.android.settings.TTS_SETTINGS"))
            } catch (e2: ActivityNotFoundException) {
                toast(R.string.voice_settings_missing)
            }
        }
    }

    private fun openStore(packageName: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, "market://details?id=$packageName".toUri()))
        } catch (e: ActivityNotFoundException) {
            startActivity(Intent(Intent.ACTION_VIEW, "https://play.google.com/store/apps/details?id=$packageName".toUri()))
        }
    }

    private fun showStatus(status: CaptionStatus) = with(binding) {
        toggle.setText(if (status.isActive) R.string.stop else R.string.start)
        progress.visibility = if (status is CaptionStatus.Preparing) View.VISIBLE else View.INVISIBLE
        this.status.text = when (status) {
            CaptionStatus.Idle -> getString(R.string.status_idle)
            CaptionStatus.Running -> getString(R.string.status_running)
            is CaptionStatus.Preparing -> status.message
            is CaptionStatus.Error -> getString(R.string.status_error, status.message)
        }
        // Settings are read when captions start, so lock them while running.
        val editable = !status.isActive
        // Looks and voice settings apply to running captions at once.
        listOf(
            engineOffline, engineGemini, engineLive, apiKeyLayout, topicLayout, toneNatural, tonePolite, toneCasual,
            termsLayout, sourceLanguage, targetLanguage, offlineBackup, backupLanguage, sourceDevice, sourceMic,
            saveTranscripts, identifySpeakers,
        ).forEach { it.isEnabled = editable }
    }

    private fun <T> dropdown(items: List<T>) =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun AdapterView<*>.onSelected(action: (Int) -> Unit) {
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = action(position)
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"

        /** A short sentence to preview the voice: "Hello! This is your translation voice." */
        val SAMPLES = mapOf(
            "km" to "សួស្តី! នេះជាសំឡេងបកប្រែរបស់អ្នក។",
            "en" to "Hello! This is your translation voice.",
            "es" to "¡Hola! Esta es tu voz de traducción.",
            "fr" to "Bonjour ! Voici votre voix de traduction.",
            "de" to "Hallo! Das ist deine Übersetzungsstimme.",
            "zh" to "你好！这是你的翻译语音。",
            "ja" to "こんにちは！これはあなたの翻訳音声です。",
            "ko" to "안녕하세요! 번역 음성입니다.",
            "vi" to "Xin chào! Đây là giọng dịch của bạn.",
            "th" to "สวัสดี! นี่คือเสียงแปลของคุณ",
        )

        /** "Hello everyone." and "How are you today?" for the subtitle preview. */
        val PREVIEW_SAMPLES = mapOf(
            "km" to ("សួស្តីអ្នកទាំងអស់គ្នា។" to "តើថ្ងៃនេះអ្នកសុខសប្បាយជាទេ?"),
            "en" to ("Hello everyone." to "How are you today?"),
            "es" to ("Hola a todos." to "¿Cómo están hoy?"),
            "fr" to ("Bonjour à tous." to "Comment allez-vous aujourd'hui ?"),
            "de" to ("Hallo zusammen." to "Wie geht es euch heute?"),
            "zh" to ("大家好。" to "你们今天好吗？"),
            "ja" to ("皆さん、こんにちは。" to "今日はお元気ですか？"),
            "ko" to ("안녕하세요, 여러분." to "오늘 어떻게 지내세요?"),
            "vi" to ("Xin chào mọi người." to "Hôm nay các bạn thế nào?"),
            "th" to ("สวัสดีทุกคน" to "วันนี้เป็นอย่างไรบ้าง"),
        )

        /** Falls back to the language's own name, spoken in that language. */
        fun voiceSample(target: TargetLanguage): String =
            SAMPLES[target.tag] ?: target.locale.getDisplayLanguage(target.locale)
    }
}
