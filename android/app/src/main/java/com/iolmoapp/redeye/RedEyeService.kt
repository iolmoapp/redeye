package com.iolmoapp.redeye

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast

class RedEyeService : Service() {

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var cleanedUp: Boolean = false
    private var receiverRegistered: Boolean = false
    private var needsWakeRestoreOnScreenOn: Boolean = false
    private var blankedAtElapsedMs: Long = 0L
    private var pendingBlankRunnable: Runnable? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchShield = PocketTouchShield()

    // Re-verifies app-level wake locks periodically in case HyperOS 4 PowerKeeper strips them.
    private val wakeLockKeepAliveRunnable = object : Runnable {
        override fun run() {
            if (!RedEyeState.isAwake || cleanedUp) return
            acquireCpuWakeLock()
            syncScreenWakeLock()
            mainHandler.postDelayed(this, WAKELOCK_REFRESH_MS)
        }
    }

    private val shizukuDozeListener: (Boolean) -> Unit = {
        refreshNotificationIfAwake()
    }

    private val displayBlankListener: (Boolean) -> Unit = {
        refreshNotificationIfAwake()
    }

    private val keepScreenOnListener: (Boolean) -> Unit = {
        refreshNotificationIfAwake()
    }

    private val hardwareKeyListener = object : ShizukuController.HardwareKeyListener {
        override fun onVolumeChordBlankRequest() {
            if (RedEyeState.isAwake && !RedEyeState.isDisplayBlanked) {
                enterDisplayBlankMode()
            }
        }

        override fun onVolumeWakeRequest() {
            // Hardware display power is already restored directly inside RedEyeShizukuService.
            ShizukuController.markDisplayAwakeLocally()
            exitDisplayBlankMode(restoreHardware = false)
        }

        override fun onPowerKeyBlankRequest() {
            if (RedEyeState.isAwake && !RedEyeState.isDisplayBlanked) {
                enterDisplayBlankMode()
            }
        }

        override fun onPowerKeyWakeRequest() {
            ShizukuController.markDisplayAwakeLocally()
            exitDisplayBlankMode(restoreHardware = false)
        }

        override fun onScreenshotReady(shotId: Long, totalBytes: Int, error: String?) {
            handleScreenshotReady(shotId, totalBytes, error)
        }
    }

    private val systemEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // Phone entered real OS standby: release Power-key grab so physical Power can
                    // always wake the phone from real sleep, and clear any Touch Shield overlay.
                    if (RedEyeState.isDisplayBlanked || pendingBlankRunnable != null) {
                        needsWakeRestoreOnScreenOn = true
                        exitDisplayBlankMode(restoreHardware = false)
                        ShizukuController.notifySystemSleepReset(this@RedEyeService)
                    } else if (RedEyeState.isPowerKeyGrabbed) {
                        ShizukuController.setPowerKeyGrabEnabled(this@RedEyeService, false)
                    }
                    if (RedEyeState.isAwake && !cleanedUp) {
                        acquireCpuWakeLock()
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (needsWakeRestoreOnScreenOn) {
                        needsWakeRestoreOnScreenOn = false
                        ShizukuController.setDisplayPower(this@RedEyeService, true)
                    }
                    if (RedEyeState.isAwake && !cleanedUp) {
                        acquireCpuWakeLock()
                        syncScreenWakeLock()
                        ShizukuController.setPowerKeyGrabEnabled(this@RedEyeService, true)
                    }
                }
                ACTION_VOLUME_CHANGED -> {
                    // Redundant wake trigger in case `getevent` is blocked by OEM SELinux.
                    if (RedEyeState.isDisplayBlanked &&
                        SystemClock.elapsedRealtime() - blankedAtElapsedMs >= VOLUME_WAKE_GRACE_MS
                    ) {
                        exitDisplayBlankMode(restoreHardware = true)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ShizukuController.init(this)
        ShizukuController.setHardwareKeyListener(hardwareKeyListener)
        RedEyeState.addShizukuListener(shizukuDozeListener)
        RedEyeState.addDisplayBlankListener(displayBlankListener)
        RedEyeState.addKeepScreenOnListener(keepScreenOnListener)
        registerSystemEventReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                cleanupAwakeState()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_WAKE_SCREEN -> {
                exitDisplayBlankMode(restoreHardware = true)
                return if (RedEyeState.isAwake) START_STICKY else START_NOT_STICKY
            }
            ACTION_UPDATE_KEEP_SCREEN_ON -> {
                if (!RedEyeState.isAwake || cleanedUp) return START_NOT_STICKY
                val keepOn = RedEyeState.isKeepScreenOn(this)
                if (keepOn && RedEyeState.isDisplayBlanked) {
                    exitDisplayBlankMode(restoreHardware = true)
                }
                syncScreenWakeLock()
                ShizukuController.setKeepScreenOn(this, keepOn)
                refreshNotificationIfAwake()
                return START_STICKY
            }
        }

        val wasAwake = RedEyeState.isAwake && !cleanedUp
        val keepScreenOn = RedEyeState.isKeepScreenOn(this)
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
        syncScreenWakeLock()
        scheduleWakeLockKeepAlive()
        if (!wasAwake) {
            ShizukuController.applyAwake(this, true, keepScreenOn)
        } else {
            ShizukuController.setKeepScreenOn(this, keepScreenOn)
        }

        if (intent?.action == ACTION_BLANK_SCREEN) {
            val collapseShade = intent.getBooleanExtra(EXTRA_COLLAPSE_SHADE, false)
            val delayMs = intent.getLongExtra(EXTRA_DELAY_MS, 0L).coerceIn(0L, MAX_BLANK_DELAY_MS)
            scheduleDisplayBlank(collapseShade, delayMs)
        }

        return START_STICKY
    }

    override fun onDestroy() {
        unregisterSystemEventReceiver()
        ShizukuController.setHardwareKeyListener(null)
        RedEyeState.removeShizukuListener(shizukuDozeListener)
        RedEyeState.removeDisplayBlankListener(displayBlankListener)
        RedEyeState.removeKeepScreenOnListener(keepScreenOnListener)
        cleanupAwakeState()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleWakeLockKeepAlive() {
        mainHandler.removeCallbacks(wakeLockKeepAliveRunnable)
        mainHandler.postDelayed(wakeLockKeepAliveRunnable, WAKELOCK_REFRESH_MS)
    }

    private fun scheduleDisplayBlank(collapseShade: Boolean, delayMs: Long) {
        cancelPendingBlank()
        if (collapseShade) {
            ShizukuController.collapseStatusBar(this)
        }
        if (delayMs <= 0L) {
            enterDisplayBlankMode()
            return
        }
        val task = Runnable {
            pendingBlankRunnable = null
            if (RedEyeState.isAwake && !cleanedUp) {
                enterDisplayBlankMode()
            }
        }
        pendingBlankRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun cancelPendingBlank() {
        pendingBlankRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingBlankRunnable = null
    }

    private fun enterDisplayBlankMode() {
        if (!RedEyeState.isAwake || cleanedUp) return
        cancelPendingBlank()
        needsWakeRestoreOnScreenOn = false
        blankedAtElapsedMs = SystemClock.elapsedRealtime()

        // Keep PowerManager logically awake so idle screen-off timeout cannot call goToSleep().
        acquireScreenWakeLock()
        val shieldShown = touchShield.show(this) {
            exitDisplayBlankMode(restoreHardware = true)
        }
        RedEyeState.setDisplayBlanked(this, true)

        ShizukuController.setDisplayPower(this, on = false) { hwOk ->
            if (!RedEyeState.isAwake || cleanedUp || !RedEyeState.isDisplayBlanked) {
                if (hwOk) {
                    ShizukuController.setDisplayPower(this, on = true)
                }
                return@setDisplayPower
            }
            if (!hwOk && !shieldShown) {
                exitDisplayBlankMode(restoreHardware = false)
            }
        }
    }

    private fun exitDisplayBlankMode(restoreHardware: Boolean) {
        cancelPendingBlank()
        touchShield.hide(this)
        val wasBlanked = RedEyeState.isDisplayBlanked
        RedEyeState.setDisplayBlanked(this, false)
        syncScreenWakeLock()
        if (restoreHardware && (wasBlanked || ShizukuController.getStatus(this) == ShizukuStatus.GRANTED)) {
            ShizukuController.setDisplayPower(this, on = true)
        }
        refreshNotificationIfAwake()
    }

    private fun cleanupAwakeState() {
        if (cleanedUp) return
        cleanedUp = true
        mainHandler.removeCallbacks(wakeLockKeepAliveRunnable)
        cancelPendingBlank()
        needsWakeRestoreOnScreenOn = false
        releaseScreenWakeLock()
        touchShield.hide(this)
        releaseCpuWakeLock()
        RedEyeState.setDisplayBlanked(this, false)
        RedEyeState.setAwake(this, false)
        ShizukuController.applyAwake(this, false, keepScreenOn = false)
    }

    private fun syncScreenWakeLock() {
        val shouldHoldScreen = RedEyeState.isAwake && !cleanedUp &&
            (RedEyeState.isDisplayBlanked || RedEyeState.isKeepScreenOn(this))
        if (shouldHoldScreen) {
            acquireScreenWakeLock()
        } else {
            releaseScreenWakeLock()
        }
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

    // Held when Keep Screen On is enabled OR while Screen-Off Awake is active so idle timeout never calls goToSleep().
    @Suppress("DEPRECATION")
    private fun acquireScreenWakeLock() {
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        if (screenWakeLock == null) {
            screenWakeLock = powerManager.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                "RedEye:ScreenAwake"
            ).apply {
                setReferenceCounted(false)
            }
        }
        if (screenWakeLock?.isHeld == false) {
            screenWakeLock?.acquire()
        }
    }

    private fun releaseScreenWakeLock() {
        screenWakeLock?.let { wl ->
            runCatching { if (wl.isHeld) wl.release() }
        }
        screenWakeLock = null
    }

    private fun registerSystemEventReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(ACTION_VOLUME_CHANGED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(systemEventReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(systemEventReceiver, filter)
            }
            receiverRegistered = true
        }
    }

    private fun unregisterSystemEventReceiver() {
        if (!receiverRegistered) return
        receiverRegistered = false
        runCatching { unregisterReceiver(systemEventReceiver) }
    }

    private fun refreshNotificationIfAwake() {
        if (RedEyeState.isAwake && !cleanedUp) {
            runCatching {
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIFICATION_ID, buildNotification())
            }
        }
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

    private fun handleScreenshotReady(shotId: Long, totalBytes: Int, error: String?) {
        Thread({
            try {
                if (shotId <= 0L || totalBytes <= 0) {
                    showToast(getString(R.string.screenshot_failed_toast, error ?: "capture failed"))
                    return@Thread
                }

                val pngBytes = ShizukuController.readScreenshotBytes(shotId, totalBytes)
                if (pngBytes != null && ScreenshotSaver.isValidPng(pngBytes)) {
                    val saved = ScreenshotSaver.saveToGallery(this@RedEyeService, pngBytes)
                    if (saved != null) {
                        val thumbnail = ScreenshotSaver.decodeNotificationThumbnail(pngBytes)
                        postScreenshotSavedNotification(saved, thumbnail)
                        showToast(getString(R.string.screenshot_saved_toast))
                        return@Thread
                    }
                }

                // Fallback for Android 7-9 or OEM MediaStore quirks: write directly to /sdcard via Shizuku shell.
                val directPath = ShizukuController.saveScreenshotDirect(shotId)
                if (!directPath.isNullOrBlank()) {
                    showToast(getString(R.string.screenshot_saved_toast))
                } else {
                    val reason = when {
                        pngBytes == null -> "ipc_read_failed"
                        !ScreenshotSaver.isValidPng(pngBytes) -> "invalid_png"
                        else -> "save_failed"
                    }
                    showToast(getString(R.string.screenshot_failed_toast, reason))
                }
            } finally {
                if (shotId > 0L) {
                    ShizukuController.clearScreenshotBuffer(shotId)
                }
            }
        }, "redeye-shot-save").apply {
            isDaemon = true
            start()
        }
    }

    private fun showToast(message: String) {
        mainHandler.post {
            runCatching {
                Toast.makeText(this@RedEyeService, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun postScreenshotSavedNotification(saved: SavedScreenshot, thumbnail: Bitmap?) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                SCREENSHOT_CHANNEL_ID,
                getString(R.string.screenshot_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(saved.uri, "image/png")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val viewPending = PendingIntent.getActivity(
            this,
            10,
            viewIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, saved.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val shareChooser = Intent.createChooser(shareIntent, getString(R.string.screenshot_share_action)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val sharePending = PendingIntent.getActivity(
            this,
            11,
            shareChooser,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, SCREENSHOT_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_HIGH)
        }

        builder
            .setSmallIcon(R.drawable.ic_tile_awake)
            .setContentTitle(getString(R.string.screenshot_saved_title))
            .setContentText(getString(R.string.screenshot_saved_text))
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setContentIntent(viewPending)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_tile_awake),
                    getString(R.string.screenshot_share_action),
                    sharePending
                ).build()
            )

        if (thumbnail != null) {
            builder.setLargeIcon(thumbnail)
            builder.setStyle(
                Notification.BigPictureStyle()
                    .bigPicture(thumbnail)
                    .bigLargeIcon(null as Bitmap?)
            )
        }

        runCatching { manager.notify(SCREENSHOT_NOTIFICATION_ID, builder.build()) }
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

        val blanked = RedEyeState.isDisplayBlanked
        val keepScreenOn = RedEyeState.isKeepScreenOn(this)
        val canBlank = ShizukuController.getStatus(this) == ShizukuStatus.GRANTED ||
            Settings.canDrawOverlays(this)

        val textRes = when {
            blanked && RedEyeState.isPowerKeyGrabbed -> R.string.notification_text_screen_off_power
            blanked -> R.string.notification_text_screen_off
            keepScreenOn && RedEyeState.isPowerKeyGrabbed -> R.string.notification_text_shizuku_screen_on
            keepScreenOn -> R.string.notification_text_screen_on
            RedEyeState.isPowerKeyGrabbed -> R.string.notification_text_shizuku_power
            RedEyeState.isShizukuDozeDisabled -> R.string.notification_text_shizuku
            else -> R.string.notification_text
        }

        builder
            .setSmallIcon(R.drawable.ic_tile_awake)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(textRes))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openPending)

        if (blanked) {
            val wakeIntent = Intent(this, RedEyeService::class.java).apply {
                action = ACTION_WAKE_SCREEN
            }
            val wakePending = PendingIntent.getService(
                this,
                2,
                wakeIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_tile_awake),
                    getString(R.string.notification_wake_screen),
                    wakePending
                ).build()
            )
        } else if (canBlank) {
            val blankIntent = Intent(this, RedEyeService::class.java).apply {
                action = ACTION_BLANK_SCREEN
                putExtra(EXTRA_COLLAPSE_SHADE, true)
                putExtra(EXTRA_DELAY_MS, SHADE_COLLAPSE_DELAY_MS)
            }
            val blankPending = PendingIntent.getService(
                this,
                3,
                blankIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_tile_screen_off),
                    getString(R.string.notification_screen_off),
                    blankPending
                ).build()
            )
        }

        builder.addAction(stopAction)
        return builder.build()
    }

    companion object {
        const val ACTION_START = "com.iolmoapp.redeye.ACTION_START"
        const val ACTION_STOP = "com.iolmoapp.redeye.ACTION_STOP"
        const val ACTION_BLANK_SCREEN = "com.iolmoapp.redeye.ACTION_BLANK_SCREEN"
        const val ACTION_WAKE_SCREEN = "com.iolmoapp.redeye.ACTION_WAKE_SCREEN"
        const val ACTION_UPDATE_KEEP_SCREEN_ON = "com.iolmoapp.redeye.ACTION_UPDATE_KEEP_SCREEN_ON"
        const val EXTRA_COLLAPSE_SHADE = "collapse_shade"
        const val EXTRA_DELAY_MS = "delay_ms"
        const val SHADE_COLLAPSE_DELAY_MS = 450L

        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val VOLUME_WAKE_GRACE_MS = 800L
        private const val MAX_BLANK_DELAY_MS = 2000L
        private const val WAKELOCK_REFRESH_MS = 60_000L
        private const val CHANNEL_ID = "redeye_awake"
        private const val SCREENSHOT_CHANNEL_ID = "redeye_screenshots"
        private const val NOTIFICATION_ID = 1001
        private const val SCREENSHOT_NOTIFICATION_ID = 1002

        fun start(context: Context) {
            val appCtx = context.applicationContext
            ShizukuController.init(appCtx)
            val intent = Intent(appCtx, RedEyeService::class.java).apply {
                action = ACTION_START
            }
            dispatchServiceIntent(appCtx, intent)
        }

        fun setKeepScreenOn(context: Context, enabled: Boolean) {
            val appCtx = context.applicationContext
            RedEyeState.setKeepScreenOn(appCtx, enabled)
            if (RedEyeState.isAwake) {
                val intent = Intent(appCtx, RedEyeService::class.java).apply {
                    action = ACTION_UPDATE_KEEP_SCREEN_ON
                }
                runCatching { appCtx.startService(intent) }
                    .onFailure { ShizukuController.setKeepScreenOn(appCtx, enabled) }
            }
        }

        fun blankScreen(context: Context, collapseShade: Boolean = false, delayMs: Long = 0L) {
            val appCtx = context.applicationContext
            ShizukuController.init(appCtx)
            val intent = Intent(appCtx, RedEyeService::class.java).apply {
                action = ACTION_BLANK_SCREEN
                putExtra(EXTRA_COLLAPSE_SHADE, collapseShade)
                putExtra(EXTRA_DELAY_MS, delayMs)
            }
            dispatchServiceIntent(appCtx, intent)
        }

        fun wakeScreen(context: Context) {
            val appCtx = context.applicationContext
            if (!RedEyeState.isAwake) {
                RedEyeState.setDisplayBlanked(appCtx, false)
                ShizukuController.setDisplayPower(appCtx, true)
                return
            }
            val intent = Intent(appCtx, RedEyeService::class.java).apply {
                action = ACTION_WAKE_SCREEN
            }
            runCatching { appCtx.startService(intent) }
                .onFailure {
                    RedEyeState.setDisplayBlanked(appCtx, false)
                    ShizukuController.setDisplayPower(appCtx, true)
                }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            val stopped = appCtx.stopService(Intent(appCtx, RedEyeService::class.java))
            if (!stopped) {
                RedEyeState.setDisplayBlanked(appCtx, false)
                RedEyeState.setAwake(appCtx, false)
                ShizukuController.applyAwake(appCtx, false, keepScreenOn = false)
            }
        }

        fun toggle(context: Context) {
            if (RedEyeState.isAwake) {
                stop(context)
            } else {
                start(context)
            }
        }

        private fun dispatchServiceIntent(appCtx: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(intent)
            } else {
                appCtx.startService(intent)
            }
        }
    }
}
