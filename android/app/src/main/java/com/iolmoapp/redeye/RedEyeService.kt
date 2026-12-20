package com.iolmoapp.redeye

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

class RedEyeService : Service() {

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var cleanedUp: Boolean = false

    private val shizukuDozeListener: (Boolean) -> Unit = {
        if (RedEyeState.isAwake) {
            runCatching {
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIFICATION_ID, buildNotification())
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ShizukuController.init(this)
        RedEyeState.addShizukuListener(shizukuDozeListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            cleanupAwakeState()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        cleanedUp = false
        ensureNotificationChannel()
        val notification = buildNotification()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        acquireCpuWakeLock()
        RedEyeState.setAwake(this, true)
        ShizukuController.applyAwake(this, true)
        return START_STICKY
    }

    override fun onDestroy() {
        RedEyeState.removeShizukuListener(shizukuDozeListener)
        cleanupAwakeState()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun cleanupAwakeState() {
        if (cleanedUp) return
        cleanedUp = true
        releaseCpuWakeLock()
        RedEyeState.setAwake(this, false)
        ShizukuController.applyAwake(this, false)
    }

    // Kernel-only PARTIAL_WAKE_LOCK lets display enter standby while keeping CPU/kernel awake.
    private fun acquireCpuWakeLock() {
        val powerManager = getSystemService(PowerManager::class.java) ?: return

        if (cpuWakeLock == null) {
            cpuWakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "RedEye:CpuAwake"
            ).apply {
                setReferenceCounted(false)
            }
        }
        if (cpuWakeLock?.isHeld == false) {
            cpuWakeLock?.acquire()
        }
    }

    private fun releaseCpuWakeLock() {
        cpuWakeLock?.let { wl ->
            runCatching { if (wl.isHeld) wl.release() }
        }
        cpuWakeLock = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, RedEyeService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_tile_sleep),
            getString(R.string.notification_turn_off),
            stopPending
        ).build()

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        }

        val textRes = if (RedEyeState.isShizukuDozeDisabled) {
            R.string.notification_text_shizuku
        } else {
            R.string.notification_text
        }

        return builder
            .setSmallIcon(R.drawable.ic_tile_awake)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(textRes))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .addAction(stopAction)
            .build()
    }

    companion object {
        const val ACTION_START = "com.iolmoapp.redeye.ACTION_START"
        const val ACTION_STOP = "com.iolmoapp.redeye.ACTION_STOP"
        private const val CHANNEL_ID = "redeye_awake"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val appCtx = context.applicationContext
            ShizukuController.init(appCtx)
            val intent = Intent(appCtx, RedEyeService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(intent)
            } else {
                appCtx.startService(intent)
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            val stopped = appCtx.stopService(Intent(appCtx, RedEyeService::class.java))
            if (!stopped) {
                RedEyeState.setAwake(appCtx, false)
                ShizukuController.applyAwake(appCtx, false)
            }
        }

        fun toggle(context: Context) {
            if (RedEyeState.isAwake) {
                stop(context)
            } else {
                start(context)
            }
        }
    }
}
