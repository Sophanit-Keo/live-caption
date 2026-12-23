package com.livecaption.app

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

/** The "Live captions" button in Quick Settings: starts captions with the saved settings, or stops them. */
class CaptionTileService : TileService() {
    private var watching: Job? = null

    /** Quick Settings is open: keep the button up to date. */
    override fun onStartListening() {
        watching?.cancel()
        watching = MainScope().launch {
            CaptionState.status.collect { status ->
                val tile = qsTile ?: return@collect
                tile.state = if (status.isActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                tile.updateTile()
            }
        }
    }

    override fun onStopListening() {
        watching?.cancel()
    }

    override fun onClick() {
        if (CaptionState.status.value.isActive) return CaptionService.stop(this)
        // Android only lets an activity ask to capture audio, or start using the microphone.
        val start = Intent(this, StartCaptionsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, start, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(start)
        }
    }

    companion object {
        /** Asks Android to add the button (Android 13 and later), or explains how to do it by hand. */
        fun add(context: Context) {
            if (Build.VERSION.SDK_INT < 33) {
                Toast.makeText(context, R.string.tile_add_by_hand, Toast.LENGTH_LONG).show()
                return
            }
            context.getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(context, CaptionTileService::class.java),
                context.getString(R.string.tile_label),
                Icon.createWithResource(context, R.drawable.ic_caption),
                context.mainExecutor,
            ) { result ->
                if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                    Toast.makeText(context, R.string.tile_already_added, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
