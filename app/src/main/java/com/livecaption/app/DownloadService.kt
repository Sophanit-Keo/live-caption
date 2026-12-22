package com.livecaption.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

/** What [DownloadService] is doing. [what] is meant for, as in "English (US) → Khmer". */
sealed interface DownloadStatus {
    data object Idle : DownloadStatus
    data class Running(val what: String, val percent: Int) : DownloadStatus
    data class Failed(val what: String, val message: String) : DownloadStatus
}

/**
 * Downloads the models that translate without internet. They are big: this goes on while the
 * phone is used for something else.
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var latestStart = 0
    private val isConnected get() = ConnectionWatch(this).connection.value.exists
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiveCaption:download")
            .apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStart = startId
        if (intent == null || intent.action == ACTION_CANCEL) stopSelf()
        else if (job?.isActive != true) job = start(intent) // One after the other.
        return START_NOT_STICKY
    }

    private fun start(intent: Intent): Job {
        val source = SpeechLanguage.byModelName(intent.getStringExtra(EXTRA_SOURCE))
        val tag = intent.getStringExtra(EXTRA_TARGET)
        val target = TargetLanguage.catalog(TranslateLanguage.getAllLanguages()).first { it.tag == tag }
        val what = nameOf(source, target)
        return scope.launch {
            status.value = try {
                download(source, target, what)
                DownloadStatus.Idle
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("DownloadService", "Download failed", e)
                val message = if (isConnected) e.message ?: e.javaClass.simpleName else getString(R.string.no_connection)
                val text = getString(R.string.download_failed, message)
                Toast.makeText(this@DownloadService, text, Toast.LENGTH_LONG).show()
                DownloadStatus.Failed(what, message)
            }
            stopSelf(latestStart) // Unless the next one has been asked for already.
        }
    }

    private suspend fun download(source: SpeechLanguage, target: TargetLanguage, what: String) = coroutineScope {
        ServiceCompat.startForeground(
            this@DownloadService, NOTIFICATION_ID, notification(what, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        // Shown from this thread only: a last report from the network can't come after the end.
        val progress = MutableStateFlow(0)
        val showing = launch {
            progress.collect { percent ->
                status.value = DownloadStatus.Running(what, percent)
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(what, percent))
            }
        }
        if (!isConnected) throw IOException("No connection to start with")
        wakeLock.acquire(LONGEST_MS)
        OfflineModels.download(checkNotNull(OfflineModels(this@DownloadService).forSpeech(source, target))) { progress.value = it }
        showing.cancel()
    }

    /** Android 15 allows downloads six hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() {
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        if (status.value is DownloadStatus.Running) status.value = DownloadStatus.Idle // Cancelled.
        super.onDestroy()
    }

    private fun notification(what: String, percent: Int): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.download_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(
            this, 0, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_caption)
            .setContentTitle(getString(R.string.download_title))
            .setContentText(what)
            .setProgress(100, percent, false)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.cancel), cancel)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID = 2
        private const val LONGEST_MS = 6 * 60 * 60_000L
        private const val ACTION_CANCEL = "com.livecaption.app.CANCEL_DOWNLOAD"

        /** [SpeechLanguage.modelName] and [TargetLanguage.tag]. */
        const val EXTRA_SOURCE = "source"
        const val EXTRA_TARGET = "target"

        val status = MutableStateFlow<DownloadStatus>(DownloadStatus.Idle)

        fun nameOf(source: SpeechLanguage, target: TargetLanguage) = "${source.label} → ${target.displayName()}"

        /** Downloads what it takes to translate [source] speech into [target] without internet. Call it from an open screen. */
        fun start(context: Context, source: SpeechLanguage, target: TargetLanguage) {
            val intent = Intent(context, DownloadService::class.java)
                .putExtra(EXTRA_SOURCE, source.modelName)
                .putExtra(EXTRA_TARGET, target.tag)
            context.startService(intent)
        }

        /** What has arrived so far is kept for the next time. */
        fun cancel(context: Context) {
            context.stopService(Intent(context, DownloadService::class.java))
        }
    }
}
