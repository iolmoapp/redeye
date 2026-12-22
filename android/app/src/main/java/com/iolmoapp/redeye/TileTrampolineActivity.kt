package com.iolmoapp.redeye

import android.app.Activity
import android.os.Build
import android.os.Bundle

class TileTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        }
        val blankAfterStart = intent?.getBooleanExtra(EXTRA_BLANK_AFTER_START, false) == true
        runCatching {
            if (blankAfterStart) {
                RedEyeService.blankScreen(
                    context = applicationContext,
                    collapseShade = false,
                    delayMs = RedEyeService.SHADE_COLLAPSE_DELAY_MS
                )
            } else {
                RedEyeService.start(applicationContext)
            }
        }
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val EXTRA_BLANK_AFTER_START = "blank_after_start"
    }
}
