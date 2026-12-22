package com.iolmoapp.redeye

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Dedicated Quick Settings tile that blanks the physical display panel while keeping the
 * foreground app (e.g. WhatsApp recording audio) resumed and active.
 */
open class RedEyeScreenOffTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        RedEyeState.setScreenOffTileAdded(this, true)
        syncTile()
    }

    override fun onTileRemoved() {
        super.onTileRemoved()
        RedEyeState.setScreenOffTileAdded(this, false)
    }

    override fun onStartListening() {
        super.onStartListening()
        ShizukuController.init(this)
        RedEyeState.setScreenOffTileAdded(this, true)
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        ShizukuController.init(this)
        if (RedEyeState.isDisplayBlanked) {
            RedEyeService.wakeScreen(this)
            syncTile(blanked = false)
            return
        }

        try {
            blankScreenDirectly()
            syncTile(blanked = true)
        } catch (_: Exception) {
            // Android 14/15 may block cold FGS start from QS tile; bridge via invisible Activity.
            launchTrampoline()
        }
    }

    internal open fun blankScreenDirectly() {
        RedEyeService.blankScreen(
            context = this,
            collapseShade = true,
            delayMs = RedEyeService.SHADE_COLLAPSE_DELAY_MS
        )
    }

    internal open fun launchTrampoline() {
        val intent = Intent(this, TileTrampolineActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            putExtra(TileTrampolineActivity.EXTRA_BLANK_AFTER_START, true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this,
                1,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    internal fun syncTile(blanked: Boolean = RedEyeState.isDisplayBlanked) {
        val tile = qsTile ?: return
        tile.state = if (blanked) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_screen_off_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_screen_off)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val status = getString(
                if (blanked) R.string.status_screen_off else R.string.tile_screen_off_subtitle
            )
            tile.subtitle = status
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                tile.stateDescription = status
            }
        }
        tile.updateTile()
    }
}
