package com.evilgenius79.screenrecorder

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: tap to start recording, tap again to stop. */
class RecordTileService : TileService() {

    private val refresh: () -> Unit = { updateTile() }

    override fun onStartListening() {
        RecorderService.addListener(refresh)
        updateTile()
    }

    override fun onStopListening() {
        RecorderService.removeListener(refresh)
    }

    override fun onClick() {
        if (RecorderService.isRecording) {
            RecorderService.stop()
        } else if (isLocked) {
            unlockAndRun { launchRecorder() }
        } else {
            launchRecorder()
        }
    }

    private fun launchRecorder() {
        val intent = Intent(this, RecordActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14+ only accepts a PendingIntent here.
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val recording = RecorderService.isRecording
        tile.state = if (recording) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(if (recording) R.string.tile_stop else R.string.tile_label)
        tile.updateTile()
    }
}
