package com.livecaption.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.net.toUri

/**
 * Starts captions with the saved settings, after asking for what they need: permissions, and
 * Android's screen-sharing question for device audio. Must be created together with [activity].
 */
class CaptionStarter(private val activity: ComponentActivity, private val onDone: (Outcome) -> Unit) {

    enum class Outcome {
        STARTED,

        /** The user said no, or was sent to Android's settings to allow something. */
        NOT_STARTED,

        /** Something is missing in the app's own settings; a message says what. */
        NEEDS_SETTINGS,
    }

    private val requestPermissions =
        activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            if (granted[Manifest.permission.RECORD_AUDIO] == true) start()
            else stop(R.string.need_mic_permission, Outcome.NOT_STARTED)
        }

    private val requestCapture =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                CaptionService.start(activity, result.resultCode, data)
                onDone(Outcome.STARTED)
            } else {
                stop(R.string.capture_denied, Outcome.NOT_STARTED)
            }
        }

    fun start() {
        val prefs = Prefs(activity)
        val needed = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED }
        // Notifications are optional; only the microphone permission blocks starting.
        if (Manifest.permission.RECORD_AUDIO in needed) {
            requestPermissions.launch(needed.toTypedArray())
            return
        }
        if (!Settings.canDrawOverlays(activity)) {
            activity.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${activity.packageName}".toUri()))
            return stop(R.string.need_overlay_permission, Outcome.NOT_STARTED)
        }
        if (prefs.engine.needsApiKey && prefs.geminiApiKey.isEmpty()) return stop(R.string.need_api_key, Outcome.NEEDS_SETTINGS)
        if (prefs.engine == TranslationEngine.LIVE && prefs.targetTag.isEmpty()) {
            return stop(R.string.live_needs_target, Outcome.NEEDS_SETTINGS)
        }
        if (prefs.useMicrophone) {
            CaptionService.start(activity)
            return onDone(Outcome.STARTED)
        }
        val manager = activity.getSystemService(MediaProjectionManager::class.java)
        // Capture the whole device (not a single app) so captions follow the user across apps.
        requestCapture.launch(
            if (Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                manager.createScreenCaptureIntent()
            },
        )
    }

    private fun stop(message: Int, outcome: Outcome) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
        onDone(outcome)
    }
}

/** Opened by the Quick Settings tile: an invisible screen that starts captions over whatever is open. */
class StartCaptionsActivity : ComponentActivity() {
    private val starter = CaptionStarter(this) { outcome ->
        if (outcome == CaptionStarter.Outcome.NEEDS_SETTINGS) startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Recreated (for example turned) while Android asks something: the answer still arrives.
        if (savedInstanceState == null) starter.start()
    }
}
