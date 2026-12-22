package com.iolmoapp.redeye

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.hypot

/**
 * Optional fullscreen pure-black non-focusable overlay that absorbs accidental pocket touches
 * while hardware display power is OFF. Uses FLAG_NOT_FOCUSABLE so foreground apps (e.g. WhatsApp
 * recording audio) never lose window or microphone focus.
 */
internal class PocketTouchShield {

    private var overlayView: View? = null
    private var lastTapAtMs: Long = 0L
    private var lastTapX: Float = 0f
    private var lastTapY: Float = 0f

    val isShowing: Boolean
        get() = overlayView != null

    fun show(context: Context, onDoubleTapWake: () -> Unit): Boolean {
        if (overlayView != null) return true
        val appCtx = context.applicationContext
        if (!Settings.canDrawOverlays(appCtx)) return false

        val wm = appCtx.getSystemService(WindowManager::class.java) ?: return false
        val maxSlopPx = 160f * appCtx.resources.displayMetrics.density

        val view = View(appCtx).apply {
            setBackgroundColor(Color.BLACK)
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    val now = SystemClock.elapsedRealtime()
                    val dist = hypot((event.rawX - lastTapX).toDouble(), (event.rawY - lastTapY).toDouble())
                    if (now - lastTapAtMs <= DOUBLE_TAP_WINDOW_MS && dist <= maxSlopPx) {
                        lastTapAtMs = 0L
                        onDoubleTapWake()
                    } else {
                        lastTapAtMs = now
                        lastTapX = event.rawX
                        lastTapY = event.rawY
                    }
                }
                true
            }
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        return runCatching {
            wm.addView(view, params)
            overlayView = view
            lastTapAtMs = 0L
            true
        }.getOrDefault(false)
    }

    fun hide(context: Context) {
        val view = overlayView ?: return
        overlayView = null
        lastTapAtMs = 0L
        val wm = context.applicationContext.getSystemService(WindowManager::class.java) ?: return
        runCatching { wm.removeViewImmediate(view) }
    }

    companion object {
        private const val DOUBLE_TAP_WINDOW_MS = 450L
    }
}
