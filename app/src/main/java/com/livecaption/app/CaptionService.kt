package com.livecaption.app

import android.Manifest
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
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.vosk.SpeakerModel
import java.io.IOException

/**
 * Foreground service that captures audio (device playback or microphone) and shows
 * translated captions in a floating overlay, optionally speaking the translation.
 *
 * It holds what stays the same for as long as captions run: the sound, the window with the captions
 * and their buttons, the notification. What depends on the languages, which can change at any time,
 * is in a [CaptionSession].
 */
class CaptionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val clock = { SystemClock.elapsedRealtime() }
    private var started = false
    private var failed = false
    private lateinit var prefs: Prefs
    private var prefsWatcher: SharedPreferences.OnSharedPreferenceChangeListener? = null

    private var projection: MediaProjection? = null
    private var sound: SoundInput? = null
    private var overlay: CaptionOverlay? = null
    private var useMic = false
    private var engine = TranslationEngine.OFFLINE

    /** Paused from the captions' toolbar or the notification: audio is ignored. */
    @Volatile private var paused = false
    private var locked = false

    /** What the user has chosen in the settings, and what that means for captions with this engine. */
    private data class Choice(val sourceModel: String, val targetTag: String, val languages: LanguagePair)

    private fun choice() = Choice(prefs.sourceModel, prefs.targetTag, prefs.languages)

    /** The captions follow the [latest] choice as soon as they can. Until then they stay as they are, with the [current] one. */
    private val latest by lazy { MutableStateFlow(choice()) }
    private var current: Choice? = null
    private var session: CaptionSession? = null

    private val offlineModels by lazy { openModels(this) }
    private var ear: Ear? = null
    private val geminiKey = GeminiTranslator.Key()
    private var connectionWatch: ConnectionWatch? = null

    // Spoken translation.
    private var headphones: HeadphoneMonitor? = null
    private var focus: VoiceFocus? = null
    private var voiceOn = false

    /** Microphone + phone speaker: the microphone would hear the app's own voice, so it is muted meanwhile. */
    @Volatile private var muteInput = false

    /** The notification says that the phone translates by itself. */
    private var offlineShown = false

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

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val projectionData = IntentCompat.getParcelableExtra(intent, EXTRA_PROJECTION_DATA, Intent::class.java)
        prefsWatcher = prefs.watch(::onSettingChanged)
        scope.launch {
            try {
                run(resultCode, projectionData)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (isActive) fail(e) // Otherwise somebody has just closed the captions, and their sound with them.
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun run(resultCode: Int, projectionData: Intent?) {
        if (!useMic) {
            val data = projectionData ?: throw IllegalStateException(getString(R.string.capture_denied))
            val mp = getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
                ?: throw IllegalStateException(getString(R.string.capture_denied))
            projection = mp
            mp.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
        }
        try {
            coroutineScope { latest.collectLatest { changeTo(it) } }
        } finally {
            // Nobody listens any more: all sessions have ended.
            ear?.close()
            sound?.close()
        }
    }

    // region Languages

    /**
     * Captions in the [wanted] languages. Until these are ready, which can take a download, or if
     * they can't be used, the captions go on as they are.
     */
    private suspend fun CoroutineScope.changeTo(wanted: Choice) {
        val old = session
        if (old != null && old.suits(wanted.languages)) {
            current = wanted
            return old.goOn()
        }
        val new = CaptionSession(host, this, wanted.languages)
        try {
            new.findModels()
            if (old == null) begin(new)
            new.prepare(old)
        } catch (e: Throwable) {
            new.close()
            if (old == null || e is CancellationException) throw e
            Log.w(TAG, "The languages can't be used", e)
            tell(getString(R.string.switch_failed, whatIsNew(wanted.languages, old.languages), describe(e)))
            // The settings go back, too, unless the user has already chosen something else.
            current?.takeIf { choice() == wanted }?.let { prefs.chooseLanguages(it.sourceModel, it.targetTag) }
            return
        }
        // From here on there is no way back. A choice that comes in between is next.
        withContext(NonCancellable) {
            val left = old?.stop(wanted.languages).orEmpty()
            session = new
            current = wanted
            if (!scope.isActive) return@withContext new.close() // The captions were closed meanwhile.
            openSoundFor(new)
            new.start(left)
            updateVoiceButton()
            host.onChange()
        }
    }

    /** Claims the sound right away, because the consent to capture it expires if left unused. */
    private fun begin(first: CaptionSession) {
        openSoundFor(first)
        if (overlay != null) return
        overlay = CaptionOverlay(this, prefs, overlayActions).also { it.show() }
        updateIndicator()
        startVoice()
    }

    /** What is open already goes on, unless the phone's voice would be heard in it now. */
    private fun openSoundFor(session: CaptionSession) {
        val open = sound
        val leaveOutVoices = !useMic && session.mayUsePhoneVoice
        if (open != null && (open.leavesOutVoices || !leaveOutVoices)) return
        sound = if (useMic) SoundInput.fromMicrophone(this, clock)
        else SoundInput.fromApps(this, projection!!, leaveOutVoices, clock)
        open?.close()
    }

    /** The name of the language that the user has just chosen. */
    private fun whatIsNew(wanted: LanguagePair, old: LanguagePair) = when {
        wanted.spoken != old.spoken -> wanted.spoken.label
        else -> wanted.target?.displayName() ?: getString(R.string.no_translation)
    }

    /** The speech recognition for [language]. It goes on when only the translation changes. */
    private class Ear(val language: SpeechLanguage, val speech: SpeechToText) : AutoCloseable by speech

    private val host = object : CaptionSession.Host {
        override val context get() = this@CaptionService
        override val prefs get() = this@CaptionService.prefs
        override val engine get() = this@CaptionService.engine
        override val clock get() = this@CaptionService.clock
        override val models get() = offlineModels
        override val geminiKey get() = this@CaptionService.geminiKey
        override val overlay get() = this@CaptionService.overlay
        override val sound get() = checkNotNull(this@CaptionService.sound)
        override val isPaused get() = paused
        override val isMuted get() = muteInput
        override val isVoiceOn get() = voiceOn
        override val isVoiceAllowed get() = voiceAllowed()

        override val connection: StateFlow<Connection>
            get() {
                val watch = connectionWatch ?: ConnectionWatch(this@CaptionService, onSwitch = Gemini::reconnect).also {
                    connectionWatch = it
                    it.start()
                }
                return watch.connection
            }

        override suspend fun speechIn(language: SpeechLanguage): SpeechToText {
            ear?.takeIf { it.language == language }?.let { return it.speech }
            ear?.close() // First, because each takes a lot of memory.
            ear = null
            val speakers = if (prefs.identifySpeakers) loadSpeakerModel() else null
            onStatus(getString(R.string.status_loading_speech))
            return offlineModels.speech(language, speakers).also { ear = Ear(language, it) }
        }

        override fun onStatus(message: String) {
            CaptionState.status.value = CaptionStatus.Preparing(message)
            val captionsGoOn = session?.isRunning == true
            overlay?.setProgress(message.takeIf { captionsGoOn })
            if (!captionsGoOn) overlay?.setStatus(message)
        }

        override fun onRunning() {
            CaptionState.status.value = CaptionStatus.Running
            overlay?.setProgress(null)
            updateVoiceButton()
            updateIndicator()
        }

        override fun showListening() = this@CaptionService.showListening()

        override fun onChange() {
            focus?.setSpeaking(session?.isSpeaking == true)
            updateInputMute()
            updateIndicator()
            if (offlineShown != (session?.onPhone == true)) updateNotification()
        }

        override fun tell(message: String) = this@CaptionService.tell(message)
    }

    /** Vosk's speaker model, to tell speakers apart; captions work without it if it can't load. */
    private suspend fun loadSpeakerModel(): SpeakerModel? {
        var model: SpeakerModel? = null
        try {
            val dir = ModelManager.ensureSpeakerModel(this) { percent ->
                scope.launch {
                    host.onStatus(
                        if (percent >= 0) getString(R.string.status_downloading_speakers, percent)
                        else getString(R.string.status_unpacking_speech),
                    )
                }
            }
            withContext(Dispatchers.IO) { model = SpeakerModel(dir.absolutePath) }
        } catch (e: CancellationException) {
            model?.close()
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Speaker model unavailable", e)
            tell(getString(R.string.speakers_unavailable))
        }
        return model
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
            val id = CaptionState.currentTranscript.value
            val intent = if (id != null) TranscriptActivity.intent(this@CaptionService, id)
            else Intent(this@CaptionService, TranscriptsActivity::class.java)
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            if (id == null && !prefs.saveTranscripts) tell(getString(R.string.transcripts_off))
        }
    }

    private fun togglePause() {
        paused = !paused
        if (paused) session?.pause()
        showListening()
        if (!paused) session?.resume()
        overlay?.setPaused(paused)
        updateIndicator()
        updateNotification()
    }

    /** Settings changed (on the captions' toolbar, or in the app while captions run). */
    private fun onSettingChanged(key: String?) {
        when (key) {
            in Prefs.LANGUAGE_KEYS -> {
                overlay?.showLanguages()
                latest.value = choice()
            }
            in Prefs.APPEARANCE_KEYS -> overlay?.applyAppearance()
            "duckOthers" -> focus?.duckOthers = prefs.duckOthers
            "allowSpeaker" -> onVoicePossible()
            "voiceEnabled" -> if (prefs.voiceEnabled != voiceOn) toggleVoice()
        }
        session?.onSettingChanged(key)
    }

    private fun updateIndicator() {
        val session = session
        overlay?.setIndicator(
            when {
                paused -> CaptionIndicator.PAUSED
                session?.isConnecting != false -> CaptionIndicator.CONNECTING
                session.isSpeaking -> CaptionIndicator.SPEAKING
                else -> CaptionIndicator.LISTENING
            },
            offline = session?.onPhone == true,
        )
    }

    private fun showListening() {
        overlay?.setStatus(getString(if (paused) R.string.overlay_paused else R.string.listening))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onConfigurationChanged()
    }

    // endregion

    // region Spoken translation

    private fun startVoice() {
        focus = VoiceFocus(this, prefs.duckOthers) { session?.stopSpeaking() }
        val monitor = HeadphoneMonitor(this).also { headphones = it }
        monitor.start()
        scope.launch {
            monitor.connected.combine(CaptionState.readingAloud) { _, _ -> }.collect { onVoicePossible() }
        }
    }

    /** It may have become possible or impossible to speak. */
    private fun onVoicePossible() {
        if (!voiceAllowed()) session?.stopSpeaking()
        updateInputMute()
        updateVoiceButton()
    }

    private val headphonesConnected get() = headphones?.connected?.value == true

    private fun voiceAllowed() = voiceOn && (headphonesConnected || prefs.allowSpeaker) && !CaptionState.readingAloud.value

    private fun toggleVoice() {
        voiceOn = !voiceOn
        if (prefs.voiceEnabled != voiceOn) prefs.voiceEnabled = voiceOn
        session?.onVoiceToggled()
        if (voiceOn && !headphonesConnected && !prefs.allowSpeaker) tell(getString(R.string.voice_connect_headphones))
        updateVoiceButton()
    }

    private fun updateVoiceButton() {
        overlay?.setVoiceButton(
            when {
                (session?.languages ?: prefs.languages).target == null -> VoiceButton.HIDDEN
                !voiceOn -> VoiceButton.OFF
                !headphonesConnected && !prefs.allowSpeaker -> VoiceButton.WAITING_FOR_HEADPHONES
                else -> VoiceButton.ON
            },
        )
    }

    private fun updateInputMute() {
        muteInput = useMic && (session?.isSpeaking == true || CaptionState.readingAloud.value) && !headphonesConnected
    }

    // endregion

    private fun tell(message: String) {
        overlay?.say(message)
    }

    /** What went wrong, for the user. */
    private fun describe(e: Throwable) =
        if (e is IOException && !Connection.of(this).exists) getString(R.string.no_connection)
        else e.message ?: e.javaClass.simpleName

    private fun fail(e: Throwable) {
        Log.e(TAG, "Caption service failed", e)
        failed = true
        CaptionState.status.value = CaptionStatus.Error(describe(e))
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        session?.close()
        prefsWatcher?.let { prefs.unwatch(it) }
        connectionWatch?.stop()
        overlay?.hide()
        overlay = null
        focus?.abandon()
        headphones?.stop()
        projection?.let {
            it.unregisterCallback(projectionCallback)
            it.stop()
        }
        CaptionState.locked.value = false
        CaptionState.offlineLanguages = emptyList()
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
        offlineShown = session?.onPhone == true
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_caption)
            .setContentTitle(getString(if (paused) R.string.notification_paused else R.string.notification_title))
            .setContentText(
                getString(
                    when {
                        locked -> R.string.notification_locked
                        offlineShown -> R.string.notification_offline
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
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "captions"
        private const val ACTION_STOP = "com.livecaption.app.STOP"
        private const val ACTION_TOGGLE_PAUSE = "com.livecaption.app.TOGGLE_PAUSE"
        private const val ACTION_UNLOCK = "com.livecaption.app.UNLOCK"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_PROJECTION_DATA = "projectionData"

        /** Where captions get their models from. (Tests have their own.) */
        internal var openModels: (Context) -> OfflineModels = ::OfflineModels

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
