package com.iolmoapp.redeye

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

open class RedEyeTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        RedEyeState.setTileAdded(this, true)
        syncTile()
    }

    override fun onTileRemoved() {
        super.onTileRemoved()
        RedEyeState.setTileAdded(this, false)
    }

    override fun onStartListening() {
        super.onStartListening()
        ShizukuController.init(this)
        RedEyeState.setTileAdded(this, true)
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        ShizukuController.init(this)
        if (RedEyeState.isAwake) {
            RedEyeService.stop(this)
            syncTile(awake = false)
            return
        }

        try {
            startServiceDirectly()
            syncTile(awake = true)
        } catch (_: Exception) {
            // Android 14/15 may block direct FGS start from QS tile; bridge via invisible Activity.
            launchTrampoline()
        }
    }

    internal open fun startServiceDirectly() {
        RedEyeService.start(this)
    }

    internal open fun launchTrampoline() {
        val intent = Intent(this, TileTrampolineActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    internal fun syncTile(awake: Boolean = RedEyeState.isAwake) {
        val tile = qsTile ?: return
        tile.state = if (awake) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.app_name)
        tile.icon = Icon.createWithResource(
            this,
            if (awake) R.drawable.ic_tile_awake else R.drawable.ic_tile_sleep
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val status = getString(
                when {
                    awake && RedEyeState.isKeepScreenOn(this) -> R.string.status_awake_screen_on
                    awake -> R.string.status_awake
                    else -> R.string.status_sleep
                }
            )
            tile.subtitle = status
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                tile.stateDescription = status
            }
        }
        tile.updateTile()
    }
}
