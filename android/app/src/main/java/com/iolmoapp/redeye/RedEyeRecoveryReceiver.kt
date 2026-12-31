package com.iolmoapp.redeye

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restores RedEyeService automatically if HyperOS/Android kills the process or updates the package
 * while RedEye is still toggled ON (mirrors Paseolly's PaseoBootReceiver recovery path).
 */
class RedEyeRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            Intent.ACTION_MY_PACKAGE_REPLACED,
            RedEyeService.ACTION_ENSURE_SERVICE,
            RedEyeService.ACTION_RESTORE_NOTIFICATION -> {
                if (RedEyeState.isAwakeDesired(context)) {
                    RedEyeService.ensureStarted(context)
                }
            }
        }
        RedEyeState.requestTileSync(context)
    }
}
