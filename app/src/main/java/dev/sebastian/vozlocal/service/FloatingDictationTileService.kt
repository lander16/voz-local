package dev.sebastian.vozlocal.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile that pauses the active [DictationAccessibilityService] via `disableSelf()`,
 * or opens Android Accessibility Settings when paused.
 */
class FloatingDictationTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile(active = DictationAccessibilityService.isRunning())
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        if (DictationAccessibilityService.isRunning()) {
            DictationAccessibilityService.requestDisableService()
            syncTile(active = false, pausedLabel = "Paused")
        } else {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }

    private fun syncTile(active: Boolean, pausedLabel: String = "Tap to enable") {
        val tile = qsTile ?: return
        tile.label = "VozLocal Bar"
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) "Tap to pause" else pausedLabel
        }
        tile.updateTile()
    }

    companion object {
        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context,
                    ComponentName(context, FloatingDictationTileService::class.java)
                )
            }
        }
    }
}
