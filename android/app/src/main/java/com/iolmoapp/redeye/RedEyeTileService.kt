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

    /**
     * 3-step cycle on tap:
     * 1. Off (Sleep Enabled) -> Kernel Awake (awake=true, keepScreenOn=false)
     * 2. Kernel Awake -> Kernel + Screen (awake=true, keepScreenOn=true)
     * 3. Kernel + Screen -> Off (awake=false, keepScreenOn=false)
     */
    override fun onClick() {
        super.onClick()
        ShizukuController.init(this)
        if (!RedEyeState.isAwake) {
            RedEyeState.setKeepScreenOn(this, false)
            try {
                startServiceDirectly()
                syncTile(awake = true, keepScreenOn = false)
            } catch (_: Exception) {
                // Android 14/15 may block direct FGS start from QS tile; bridge via invisible Activity.
                launchTrampoline()
            }
            return
        }

        if (!RedEyeState.isKeepScreenOn(this)) {
            RedEyeService.setKeepScreenOn(this, true)
            syncTile(awake = true, keepScreenOn = true)
            return
        }

        RedEyeState.setKeepScreenOn(this, false)
        RedEyeService.stop(this)
        syncTile(awake = false, keepScreenOn = false)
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

    internal fun syncTile(
        awake: Boolean = RedEyeState.isAwake,
        keepScreenOn: Boolean = RedEyeState.isKeepScreenOn(this)
    ) {
        val tile = qsTile ?: return
        tile.state = if (awake) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.app_name)
        val iconRes = when {
            awake && keepScreenOn -> R.drawable.ic_tile_awake_screen
            awake -> R.drawable.ic_tile_awake
            else -> R.drawable.ic_tile_sleep
        }
        tile.icon = Icon.createWithResource(this, iconRes)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val status = getString(
                when {
                    awake && keepScreenOn -> R.string.mode_kernel_screen_awake
                    awake -> R.string.mode_kernel_awake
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
