package com.iolmoapp.redeye

import android.app.AlarmManager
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
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings

class RedEyeService : Service() {

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var cleanedUp: Boolean = false
    private var userStopped: Boolean = false
    private var isForegroundActive: Boolean = false
    private var receiverRegistered: Boolean = false
    private var needsWakeRestoreOnScreenOn: Boolean = false
    private var blankedAtElapsedMs: Long = 0L
    private var pendingBlankRunnable: Runnable? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchShield = PocketTouchShield()

    // Re-verifies wake locks and restores the persistent foreground notification if HyperOS drops either.
    private val serviceWatchdogRunnable = object : Runnable {
        override fun run() {
            if (!RedEyeState.isAwake || cleanedUp) return
            acquireCpuWakeLock()
            syncScreenWakeLock()
            if (!isPersistentNotificationShowing()) {
                startForegroundCompat(forceNotify = true)
            }
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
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
    }

    private val systemEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_NOTIFICATION_DISMISSED -> {
                    // Mirror Paseolly: immediately restore persistent notification if swiped away while active.
                    if (RedEyeState.isAwakeDesired(this@RedEyeService) && !cleanedUp) {
                        startForegroundCompat(forceNotify = true)
                    }
                }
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
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startedAsFgs = intent?.getBooleanExtra(EXTRA_STARTED_AS_FGS, false) == true
        when (intent?.action) {
            ACTION_STOP -> {
                userStopped = true
                RedEyeState.setAwakeDesired(this, false)
                cancelServiceRecoveryAlarm(this)
                if (startedAsFgs && !isForegroundActive) {
                    ensureNotificationChannel()
                    startForegroundCompat(forceNotify = false)
                }
                cleanupAwakeState(releaseShizuku = true)
                stopForegroundNotification()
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
            ACTION_ENSURE_SERVICE, ACTION_RESTORE_NOTIFICATION, null -> {
                // Recovery after OS kill / task swipe / notification dismiss: only resume if user left RedEye ON.
                if (!RedEyeState.isAwakeDesired(this)) {
                    // Satisfy Android's startForegroundService() contract before stopping so OS never throws ForegroundServiceDidNotStartInTimeException.
                    if (startedAsFgs && !isForegroundActive) {
                        ensureNotificationChannel()
                        startForegroundCompat(forceNotify = false)
                    }
                    cancelServiceRecoveryAlarm(this)
                    stopForegroundNotification()
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }

        val wasAwake = RedEyeState.isAwake && !cleanedUp
        val keepScreenOn = RedEyeState.isKeepScreenOn(this)
        cleanedUp = false
        userStopped = false
        RedEyeState.setAwakeDesired(this, true)
        ensureNotificationChannel()
        startForegroundCompat(forceNotify = true)

        acquireCpuWakeLock()
        RedEyeState.setAwake(this, true)
        syncScreenWakeLock()
        scheduleServiceWatchdog()
        if (!wasAwake) {
            ShizukuController.applyAwake(this, true, keepScreenOn)
        } else {
            ShizukuController.setKeepScreenOn(this, keepScreenOn)
            refreshNotificationIfAwake()
        }

        if (intent?.action == ACTION_BLANK_SCREEN) {
            val collapseShade = intent.getBooleanExtra(EXTRA_COLLAPSE_SHADE, false)
            val delayMs = intent.getLongExtra(EXTRA_DELAY_MS, 0L).coerceIn(0L, MAX_BLANK_DELAY_MS)
            scheduleDisplayBlank(collapseShade, delayMs)
        }

        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (userStopped || !RedEyeState.isAwakeDesired(this)) return
        // Mirror Paseolly: re-promote FGS notification and schedule immediate recovery if HyperOS kills task.
        startForegroundCompat(forceNotify = true)
        runCatching {
            sendBroadcast(Intent(this, RedEyeRecoveryReceiver::class.java).setAction(ACTION_ENSURE_SERVICE))
        }
        scheduleServiceRecoveryAlarm(TASK_REMOVED_RECOVERY_MS)
    }

    override fun onDestroy() {
        val shouldRecover = !userStopped && RedEyeState.isAwakeDesired(this)
        unregisterSystemEventReceiver()
        ShizukuController.setHardwareKeyListener(null)
        RedEyeState.removeShizukuListener(shizukuDozeListener)
        RedEyeState.removeDisplayBlankListener(displayBlankListener)
        RedEyeState.removeKeepScreenOnListener(keepScreenOnListener)
        cleanupAwakeState(releaseShizuku = !shouldRecover)
        isForegroundActive = false
        if (shouldRecover) {
            scheduleServiceRecoveryAlarm(DESTROY_RECOVERY_MS)
        } else {
            cancelServiceRecoveryAlarm(this)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleServiceWatchdog() {
        mainHandler.removeCallbacks(serviceWatchdogRunnable)
        mainHandler.postDelayed(serviceWatchdogRunnable, WATCHDOG_INTERVAL_MS)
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
        startForegroundCompat(forceNotify = true)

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

    private fun cleanupAwakeState(releaseShizuku: Boolean) {
        if (cleanedUp) return
        cleanedUp = true
        mainHandler.removeCallbacks(serviceWatchdogRunnable)
        cancelPendingBlank()
        needsWakeRestoreOnScreenOn = false
        releaseScreenWakeLock()
        touchShield.hide(this)
        releaseCpuWakeLock()
        RedEyeState.setDisplayBlanked(this, false)
        RedEyeState.setPowerKeyGrabbed(this, false)
        RedEyeState.setAwake(this, false)
        if (releaseShizuku) {
            cancelServiceRecoveryAlarm(this)
            ShizukuController.applyAwake(this, false, keepScreenOn = false)
        }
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
            addAction(ACTION_NOTIFICATION_DISMISSED)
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

    private fun startForegroundCompat(forceNotify: Boolean = false) {
        val notification = buildNotification()
        if (!isForegroundActive) {
            val started = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                true
            }.recoverCatching {
                startForeground(NOTIFICATION_ID, notification)
                true
            }.getOrDefault(false)
            if (started) {
                isForegroundActive = true
            }
        } else if (forceNotify) {
            runCatching {
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIFICATION_ID, notification)
            }
        }
    }

    private fun stopForegroundNotification() {
        if (isForegroundActive) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            isForegroundActive = false
        }
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    private fun isPersistentNotificationShowing(): Boolean = runCatching {
        val nm = getSystemService(NotificationManager::class.java) ?: return false
        nm.activeNotifications.any { it.id == NOTIFICATION_ID }
    }.getOrDefault(false)

    private fun scheduleServiceRecoveryAlarm(delayMs: Long) {
        val alarmManager = getSystemService(AlarmManager::class.java) ?: return
        val pi = recoveryAlarmPendingIntent(this, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        runCatching {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + delayMs,
                pi
            )
        }
    }

    private fun refreshNotificationIfAwake() {
        if (RedEyeState.isAwake && !cleanedUp) {
            startForegroundCompat(forceNotify = true)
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
                description = getString(R.string.notification_text)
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

        val dismissPending = PendingIntent.getBroadcast(
            this,
            4,
            Intent(ACTION_NOTIFICATION_DISMISSED).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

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
            .setSmallIcon(if (keepScreenOn) R.drawable.ic_tile_awake_screen else R.drawable.ic_tile_awake)
            .setContentTitle(
                getString(if (keepScreenOn) R.string.mode_kernel_screen_awake else R.string.mode_kernel_awake)
            )
            .setContentText(getString(textRes))
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .setDeleteIntent(dismissPending)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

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
        return builder.build().apply {
            flags = flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
        }
    }

    companion object {
        const val ACTION_START = "com.iolmoapp.redeye.ACTION_START"
        const val ACTION_STOP = "com.iolmoapp.redeye.ACTION_STOP"
        const val ACTION_BLANK_SCREEN = "com.iolmoapp.redeye.ACTION_BLANK_SCREEN"
        const val ACTION_WAKE_SCREEN = "com.iolmoapp.redeye.ACTION_WAKE_SCREEN"
        const val ACTION_UPDATE_KEEP_SCREEN_ON = "com.iolmoapp.redeye.ACTION_UPDATE_KEEP_SCREEN_ON"
        const val ACTION_ENSURE_SERVICE = "com.iolmoapp.redeye.ACTION_ENSURE_SERVICE"
        const val ACTION_RESTORE_NOTIFICATION = "com.iolmoapp.redeye.ACTION_RESTORE_NOTIFICATION"
        const val ACTION_NOTIFICATION_DISMISSED = "com.iolmoapp.redeye.ACTION_NOTIFICATION_DISMISSED"
        const val EXTRA_COLLAPSE_SHADE = "collapse_shade"
        const val EXTRA_DELAY_MS = "delay_ms"
        const val EXTRA_STARTED_AS_FGS = "started_as_fgs"
        const val SHADE_COLLAPSE_DELAY_MS = 450L

        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val VOLUME_WAKE_GRACE_MS = 800L
        private const val MAX_BLANK_DELAY_MS = 2000L
        private const val WATCHDOG_INTERVAL_MS = 25_000L
        private const val TASK_REMOVED_RECOVERY_MS = 1_200L
        private const val DESTROY_RECOVERY_MS = 1_500L
        private const val RECOVERY_ALARM_REQUEST_CODE = 44
        private const val CHANNEL_ID = "redeye_awake"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val appCtx = context.applicationContext
            ShizukuController.init(appCtx)
            RedEyeState.setAwakeDesired(appCtx, true)
            val intent = Intent(appCtx, RedEyeService::class.java).apply {
                action = ACTION_START
            }
            dispatchServiceIntent(appCtx, intent)
        }

        fun ensureStarted(context: Context) {
            val appCtx = context.applicationContext
            ShizukuController.init(appCtx)
            val intent = Intent(appCtx, RedEyeService::class.java).apply {
                action = ACTION_ENSURE_SERVICE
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
            RedEyeState.setAwakeDesired(appCtx, true)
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
            RedEyeState.setAwakeDesired(appCtx, false)
            cancelServiceRecoveryAlarm(appCtx)
            val stopped = appCtx.stopService(Intent(appCtx, RedEyeService::class.java))
            if (!stopped) {
                RedEyeState.setDisplayBlanked(appCtx, false)
                RedEyeState.setAwake(appCtx, false)
                ShizukuController.applyAwake(appCtx, false, keepScreenOn = false)
            }
        }

        fun setMode(context: Context, mode: Int) {
            val appCtx = context.applicationContext
            when (mode) {
                RedEyeSwitchView.MODE_KERNEL -> {
                    RedEyeState.setKeepScreenOn(appCtx, false)
                    if (RedEyeState.isAwake) {
                        setKeepScreenOn(appCtx, false)
                    } else {
                        start(appCtx)
                    }
                }
                RedEyeSwitchView.MODE_SCREEN -> {
                    if (RedEyeState.isAwake) {
                        setKeepScreenOn(appCtx, true)
                    } else {
                        RedEyeState.setKeepScreenOn(appCtx, true)
                        start(appCtx)
                    }
                }
                else -> {
                    RedEyeState.setKeepScreenOn(appCtx, false)
                    stop(appCtx)
                }
            }
        }

        fun cycleMode(context: Context) {
            val appCtx = context.applicationContext
            val nextMode = when {
                !RedEyeState.isAwake -> RedEyeSwitchView.MODE_KERNEL
                !RedEyeState.isKeepScreenOn(appCtx) -> RedEyeSwitchView.MODE_SCREEN
                else -> RedEyeSwitchView.MODE_OFF
            }
            setMode(appCtx, nextMode)
        }

        fun toggle(context: Context) {
            if (RedEyeState.isAwake) {
                stop(context)
            } else {
                start(context)
            }
        }

        private fun recoveryAlarmPendingIntent(context: Context, flags: Int): PendingIntent? =
            PendingIntent.getBroadcast(
                context.applicationContext,
                RECOVERY_ALARM_REQUEST_CODE,
                Intent(context.applicationContext, RedEyeRecoveryReceiver::class.java).setAction(ACTION_ENSURE_SERVICE),
                flags or PendingIntent.FLAG_IMMUTABLE
            )

        internal fun cancelServiceRecoveryAlarm(context: Context) {
            val appCtx = context.applicationContext
            val pi = recoveryAlarmPendingIntent(appCtx, PendingIntent.FLAG_NO_CREATE) ?: return
            runCatching {
                appCtx.getSystemService(AlarmManager::class.java)?.cancel(pi)
            }
            runCatching { pi.cancel() }
        }

        private fun dispatchServiceIntent(appCtx: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                intent.putExtra(EXTRA_STARTED_AS_FGS, true)
                appCtx.startForegroundService(intent)
            } else {
                appCtx.startService(intent)
            }
        }
    }
}
