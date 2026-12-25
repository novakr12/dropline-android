package io.github.novakr12.dropline

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.novakr12.dropline.core.clipTargets

class SendClipboardTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val app = application as DroplineApp
        val targets = clipTargets(app.engine.peers.value)
        qsTile?.apply {
            state = if (targets.isNotEmpty()) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                subtitle = when {
                    targets.isEmpty() -> "No paired device"
                    targets.size == 1 -> targets[0].name
                    else -> "${targets.size} devices"
                }
            }
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = SendClipboardActivity.intent(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            @SuppressLint("StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }
}
