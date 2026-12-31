package com.iolmoapp.redeye

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.widget.RemoteViews

class RedEyeAppWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        updateWidgets(context, appWidgetManager, appWidgetIds)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_TOGGLE) {
            ShizukuController.init(context)
            // 3-step cycle: Off -> Kernel Awake -> Kernel + Screen -> Off.
            if (!RedEyeState.isAwake) {
                RedEyeState.setKeepScreenOn(context, false)
                try {
                    RedEyeService.start(context)
                } catch (_: Exception) {
                    // Android 14+ may block direct FGS start from a widget broadcast; bridge via invisible Activity.
                    val trampoline = Intent(context, TileTrampolineActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    }
                    runCatching { context.startActivity(trampoline) }
                }
            } else if (!RedEyeState.isKeepScreenOn(context)) {
                RedEyeService.setKeepScreenOn(context, true)
            } else {
                RedEyeState.setKeepScreenOn(context, false)
                RedEyeService.stop(context)
            }
            updateAllWidgets(context)
        }
    }

    companion object {
        const val ACTION_TOGGLE = "com.iolmoapp.redeye.ACTION_WIDGET_TOGGLE"

        fun hasPinnedWidgets(context: Context): Boolean {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx) ?: return false
            val ids = manager.getAppWidgetIds(ComponentName(appCtx, RedEyeAppWidgetProvider::class.java))
            return ids.isNotEmpty()
        }

        fun updateAllWidgets(context: Context) {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(appCtx, RedEyeAppWidgetProvider::class.java))
            if (ids.isEmpty()) return
            updateWidgets(appCtx, manager, ids)
        }

        internal fun buildRemoteViews(context: Context, awake: Boolean, keepScreenOn: Boolean): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_redeye)
            views.setInt(
                R.id.widget_root,
                "setBackgroundResource",
                if (awake) R.drawable.widget_bg_awake else R.drawable.widget_bg_sleep
            )
            views.setImageViewResource(
                R.id.widget_icon,
                when {
                    awake && keepScreenOn -> R.drawable.ic_tile_awake_screen
                    awake -> R.drawable.ic_tile_awake
                    else -> R.drawable.ic_tile_sleep
                }
            )
            val accentColor = when {
                awake && keepScreenOn -> Color.rgb(255, 208, 54)
                awake -> Color.rgb(255, 171, 46)
                else -> Color.argb(175, 255, 255, 255)
            }
            views.setInt(R.id.widget_icon, "setColorFilter", accentColor)
            val statusText = context.getString(
                when {
                    awake && keepScreenOn -> R.string.mode_kernel_screen_awake
                    awake -> R.string.mode_kernel_awake
                    else -> R.string.status_sleep
                }
            )
            views.setTextViewText(R.id.widget_status, statusText)
            views.setTextColor(
                R.id.widget_status,
                if (awake) accentColor else Color.argb(153, 255, 255, 255)
            )
            views.setImageViewResource(
                R.id.widget_switch,
                when {
                    awake && keepScreenOn -> R.drawable.widget_switch_screen
                    awake -> R.drawable.widget_switch_kernel
                    else -> R.drawable.widget_switch_off
                }
            )
            views.setContentDescription(
                R.id.widget_switch,
                context.getString(R.string.a11y_cycle_mode)
            )

            val toggleIntent = Intent(context, RedEyeAppWidgetProvider::class.java).apply {
                action = ACTION_TOGGLE
            }
            val pending = PendingIntent.getBroadcast(
                context,
                101,
                toggleIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            views.setOnClickPendingIntent(R.id.widget_root, pending)
            return views
        }

        private fun updateWidgets(
            context: Context,
            manager: AppWidgetManager,
            appWidgetIds: IntArray
        ) {
            val views = buildRemoteViews(
                context,
                awake = RedEyeState.isAwake,
                keepScreenOn = RedEyeState.isKeepScreenOn(context)
            )
            for (id in appWidgetIds) {
                manager.updateAppWidget(id, views)
            }
        }
    }
}
