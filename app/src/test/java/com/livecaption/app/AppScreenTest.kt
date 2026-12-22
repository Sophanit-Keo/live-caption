package com.livecaption.app

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.speech.tts.TextToSpeech
import android.view.View
import android.widget.Button
import android.widget.CompoundButton
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowTextToSpeech
import org.robolectric.shadows.ShadowToast
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.Locale

/**
 * The app's screens, its Quick Settings button and the phone's voice, on a simulated Android.
 * Only runs with `./gradlew testDebugUnitTest -Pscreenshots`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-xxhdpi")
class AppScreenTest {

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val prefs = Prefs(app)

    @Before
    fun nothingRuns() {
        CaptionState.status.value = CaptionStatus.Idle
        CaptionState.currentTranscript.value = null
        CaptionState.readingAloud.value = false
    }

    // region Settings

    private fun settings(engine: TranslationEngine): Activity {
        prefs.engine = engine
        prefs.targetTag = TargetLanguage.KHMER
        return Robolectric.buildActivity(MainActivity::class.java).setup().get().also { idle() }
    }

    private fun Activity.shows(id: Int): Boolean {
        var view: View? = findViewById(id)
        while (view != null) {
            if (view.visibility != View.VISIBLE) return false
            view = view.parent as? View
        }
        return true
    }

    @Test
    fun eachEngineShowsItsOwnOptions() {
        val offline = settings(TranslationEngine.OFFLINE)
        for (id in listOf(R.id.tone, R.id.terms, R.id.naturalVoice, R.id.voiceChoice, R.id.voiceBoost)) assertFalse(offline.shows(id))
        assertTrue(offline.shows(R.id.offlineKhmerHint))

        val gemini = settings(TranslationEngine.GEMINI)
        for (id in listOf(R.id.tone, R.id.terms, R.id.naturalVoice)) assertTrue(gemini.shows(id))
        for (id in listOf(R.id.voiceChoice, R.id.voiceBoost, R.id.testVoice)) assertFalse(gemini.shows(id))
        gemini.findViewById<CompoundButton>(R.id.naturalVoice).performClick()
        assertTrue(prefs.naturalVoice)
        for (id in listOf(R.id.voiceChoice, R.id.voiceBoost, R.id.testVoice)) assertTrue(gemini.shows(id))

        val live = settings(TranslationEngine.LIVE)
        for (id in listOf(R.id.tone, R.id.terms, R.id.voiceChoice, R.id.voiceBoost)) assertTrue(live.shows(id))
        assertFalse(live.shows(R.id.naturalVoice))
    }

    @Test
    fun toneWordsAndVoiceAreRemembered() {
        val first = settings(TranslationEngine.LIVE)
        first.findViewById<Button>(R.id.tonePolite).performClick()
        first.findViewById<TextView>(R.id.terms).text = "Angkor Wat\nboss = លោកនាយក"
        first.findViewById<Button>(R.id.voiceMan).performClick()
        assertEquals(Tone.POLITE, prefs.tone)
        assertEquals(VoiceChoice.MAN, prefs.voiceChoice)
        assertEquals(2, prefs.translationStyle().terms.size)

        val second = settings(TranslationEngine.LIVE)
        assertTrue(second.findViewById<MaterialButton>(R.id.tonePolite).isChecked)
        assertTrue(second.findViewById<MaterialButton>(R.id.voiceMan).isChecked)
        assertEquals("Angkor Wat\nboss = លោកនាយក", second.findViewById<TextView>(R.id.terms).text.toString())
    }

    @Test
    fun runningCaptionsOnlyLockWhatTheyReadAtTheStart() {
        val screen = settings(TranslationEngine.GEMINI)
        CaptionState.status.value = CaptionStatus.Running
        idle()
        for (id in listOf(R.id.termsLayout, R.id.tonePolite, R.id.apiKeyLayout)) assertFalse(screen.findViewById<View>(id).isEnabled)
        for (id in listOf(R.id.naturalVoice, R.id.voiceMan)) assertTrue(screen.findViewById<View>(id).isEnabled)
    }

    // endregion

    // region Starting captions

    private fun allowEverything() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        ShadowSettings.setCanDrawOverlays(true)
    }

    private fun startFromTile(): Activity =
        Robolectric.buildActivity(StartCaptionsActivity::class.java).setup().get().also { idle() }

    private fun Activity.answer(resultCode: Int, data: Intent?) {
        val asked = shadowOf(this).nextStartedActivityForResult
        shadowOf(this).receiveResult(asked.intent, resultCode, data)
        idle()
    }

    private fun assertStartedCaptions(started: Boolean) =
        assertEquals(if (started) CaptionService::class.java.name else null, shadowOf(app).nextStartedService?.component?.className)

    @Test
    fun microphoneCaptionsStartAtOnce() {
        allowEverything()
        prefs.useMicrophone = true
        val screen = startFromTile()
        assertStartedCaptions(true)
        assertTrue(screen.isFinishing)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun deviceAudioAsksAndroidFirst() {
        allowEverything()
        val screen = startFromTile()
        assertStartedCaptions(false)
        assertFalse(screen.isFinishing)
        screen.answer(Activity.RESULT_OK, Intent("consent"))
        assertStartedCaptions(true)
        assertTrue(screen.isFinishing)
    }

    @Test
    fun aNoEndsQuietly() {
        allowEverything()
        val screen = startFromTile()
        screen.answer(Activity.RESULT_CANCELED, null)
        assertStartedCaptions(false)
        assertTrue(screen.isFinishing)
        assertEquals(app.getString(R.string.capture_denied), ShadowToast.getTextOfLatestToast())
        assertEquals(CaptionStatus.Idle, CaptionState.status.value)
    }

    @Test
    fun missingSettingsOpenTheApp() {
        allowEverything()
        prefs.engine = TranslationEngine.GEMINI
        val screen = startFromTile()
        assertStartedCaptions(false)
        assertEquals(MainActivity::class.java.name, shadowOf(app).nextStartedActivity.component?.className)
        assertEquals(app.getString(R.string.need_api_key), ShadowToast.getTextOfLatestToast())
        assertTrue(screen.isFinishing)
    }

    @Test
    fun missingOverlayPermissionOpensItsSetting() {
        allowEverything()
        ShadowSettings.setCanDrawOverlays(false)
        val screen = startFromTile()
        assertStartedCaptions(false)
        assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, shadowOf(app).nextStartedActivity.action)
        assertTrue(screen.isFinishing)
    }

    @Test
    fun aTurnedScreenDoesNotAskTwice() {
        allowEverything()
        val controller = Robolectric.buildActivity(StartCaptionsActivity::class.java).setup()
        idle()
        val asked = shadowOf(controller.get()).nextStartedActivityForResult
        controller.recreate()
        idle()
        assertNull(shadowOf(controller.get()).nextStartedActivityForResult)
        shadowOf(controller.get()).callOnActivityResult(asked.requestCode, Activity.RESULT_OK, Intent("consent"))
        idle()
        assertStartedCaptions(true)
    }

    // endregion

    // region Quick Settings button

    @Test
    fun tileShowsAndSwitchesCaptions() {
        val tile = Robolectric.buildService(CaptionTileService::class.java).create().get()
        // Stands in for Android's side of Quick Settings, to see what a tap opens.
        var opened: PendingIntent? = null
        val service = TileService::class.java.getDeclaredField("mService").apply { isAccessible = true }
        service.set(tile, Proxy.newProxyInstance(service.type.classLoader, arrayOf(service.type)) { _, _, args ->
            args?.filterIsInstance<PendingIntent>()?.firstOrNull()?.let { opened = it }
            null
        })

        tile.onStartListening()
        idle()
        assertEquals(Tile.STATE_INACTIVE, tile.qsTile.state)
        tile.onClick()
        assertEquals(StartCaptionsActivity::class.java.name, shadowOf(opened).savedIntent.component?.className)

        CaptionState.status.value = CaptionStatus.Preparing("")
        idle()
        assertEquals(Tile.STATE_ACTIVE, tile.qsTile.state)
        CaptionState.status.value = CaptionStatus.Running
        tile.onClick()
        assertEquals(CaptionService::class.java.name, shadowOf(app).nextStoppedService.component?.className)

        CaptionState.status.value = CaptionStatus.Error("no network")
        idle()
        assertEquals(Tile.STATE_INACTIVE, tile.qsTile.state)

        tile.onStopListening()
        CaptionState.status.value = CaptionStatus.Running
        idle()
        assertEquals("closed Quick Settings isn't updated", Tile.STATE_INACTIVE, tile.qsTile.state)
    }

    // endregion

    // region Hearing a transcript

    private fun openTranscript(vararg lines: TranscriptLine): ActivityController<TranscriptActivity> {
        val info = TranscriptInfo("20261222-100000", 1_000, TranslationEngine.GEMINI, "en", "km")
        TranscriptStore(TranscriptActivity.storeDir(app)).create(info).apply {
            lines.forEach(::append)
            finish(60_000)
        }
        val screen = Robolectric.buildActivity(TranscriptActivity::class.java, TranscriptActivity.intent(app, info.id)).setup()
        repeat(20) {
            Thread.sleep(20) // the file is read in the background
            idle()
        }
        screen.get().layout()
        return screen
    }

    private fun Activity.layout() = window.decorView.run {
        measure(View.MeasureSpec.makeMeasureSpec(1179, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2556, View.MeasureSpec.EXACTLY))
        layout(0, 0, 1179, 2556)
    }

    private fun Activity.line(n: Int): View =
        findViewById<RecyclerView>(R.id.lines).findViewHolderForAdapterPosition(n)!!.itemView

    /** The phone's text-to-speech reports that it is ready. */
    private fun voiceIsReady() = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).also {
        it.onInitListener.onInit(TextToSpeech.SUCCESS)
    }

    @Test
    fun tappedLineIsReadInTheTranslationsLanguage() {
        ShadowTextToSpeech.addLanguageAvailability(Locale.forLanguageTag("km"))
        val screen = openTranscript(
            TranscriptLine(2_000, 6_000, "Good morning.", "អរុណសួស្តី។", 1, VoiceType.WOMAN),
            TranscriptLine(9_000, 13_000, "Let's go.", "តោះទៅ។", 1, VoiceType.WOMAN),
        ).get()
        screen.line(2).performClick()
        screen.layout()
        assertTrue(screen.line(2).isActivated)
        assertFalse(screen.line(1).isActivated)

        val phone = voiceIsReady()
        assertEquals(listOf("តោះទៅ។"), phone.spokenTextList.toList())
        assertTrue("running captions must know", CaptionState.readingAloud.value)

        idle() // the voice finishes
        screen.layout()
        assertFalse(screen.line(2).isActivated)
        assertFalse(CaptionState.readingAloud.value)

        // The voice is kept for the next line.
        screen.line(1).performClick()
        assertEquals(listOf("តោះទៅ។", "អរុណសួស្តី។"), phone.spokenTextList.toList())
    }

    @Test
    fun secondTapStopsAndLeavingClosesTheVoice() {
        ShadowTextToSpeech.addLanguageAvailability(Locale.forLanguageTag("km"))
        val screen = openTranscript(TranscriptLine(2_000, 6_000, "Good morning.", "អរុណសួស្តី។"))
        screen.get().line(1).performClick()
        val phone = voiceIsReady()
        screen.get().line(1).performClick()
        assertTrue(phone.isStopped)
        assertFalse(CaptionState.readingAloud.value)
        assertEquals(1, phone.spokenTextList.size)

        screen.pause().stop()
        assertTrue(phone.isShutdown)
    }

    @Test
    fun untranslatedLineIsReadInItsOwnLanguage() {
        ShadowTextToSpeech.addLanguageAvailability(Locale.ENGLISH)
        val screen = openTranscript(TranscriptLine(2_000, 6_000, "Good morning.", null)).get()
        screen.line(1).performClick()
        val phone = voiceIsReady()
        assertEquals(Locale.ENGLISH, phone.currentLanguage)
        assertEquals(listOf("Good morning."), phone.spokenTextList.toList())
    }

    @Test
    fun missingVoiceIsExplained() {
        val screen = openTranscript(TranscriptLine(2_000, 6_000, "Good morning.", "អរុណសួស្តី។")).get()
        screen.line(1).performClick()
        voiceIsReady()
        idle()
        screen.layout()
        assertFalse(screen.line(1).isActivated)
        assertEquals(app.getString(R.string.voice_none, "Khmer"), ShadowToast.getTextOfLatestToast())
    }

    // endregion

    // region The phone's voice

    @Test
    fun voiceGoesOnAfterTheSpeechEngineCrashed() {
        val tts = TextToSpeech(app, null)
        val engine = shadowOf(tts)
        var speaking = false
        val voice = TtsVoice(tts, 1f, SystemClock::elapsedRealtime) { speaking = it }
        val reports = engine.utteranceProgressListener
        tts.setOnUtteranceProgressListener(null) // It crashed: the sentences it has are never reported.
        listOf("One.", "Two.", "Three.").forEach { voice.speak(it) }
        idle()
        assertEquals(listOf("One.", "Two."), engine.spokenTextList.toList())
        assertTrue(speaking)

        tts.setOnUtteranceProgressListener(reports)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertEquals(listOf("One.", "Two.", "Three."), engine.spokenTextList.toList())
        assertFalse("other apps get their volume back", speaking)
    }

    // endregion

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
