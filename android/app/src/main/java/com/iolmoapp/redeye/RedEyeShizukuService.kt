package com.iolmoapp.redeye

import android.content.Context
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running under ADB (UID 2000) or Root (UID 0).
 * - Disables Android Doze / Device Idle while RedEye is active and restores it on turn-off.
 * - Holds shell-domain IPowerManager wake locks + periodic HyperOS 4 watchdog so aggressive OEM
 *   daemons (PowerKeeper / Millet) cannot re-enable Doze, freeze RedEye/Shizuku, or expire screen
 *   timeouts behind RedEye's back.
 * - Controls physical display power mode (POWER_MODE_OFF / NORMAL) without sleeping Android.
 * - Grabs dedicated hardware Power-key evdev node via Linux EVIOCGRAB so clicking Power toggles
 *   hardware display power directly instead of putting foreground apps to sleep.
 * - Streams hardware Volume key events via `getevent` as backup blank/wake triggers.
 * - Monitors client process death via IBinder.DeathRecipient to guarantee full recovery.
 */
class RedEyeShizukuService : IRedEyeShizukuService.Stub {

    private val clientLock = Any()
    private val awakeActive = AtomicBoolean(false)
    private val displayBlanked = AtomicBoolean(false)
    private val keepScreenOn = AtomicBoolean(false)
    private val dozeDisabledByUs = AtomicBoolean(false)
    private val powerKeyGrabDesired = AtomicBoolean(false)
    private val protectedPackage = AtomicReference<String?>(null)

    private var clientToken: IBinder? = null
    private var clientCallback: IRedEyeShizukuCallback? = null

    private val monitorLock = Any()
    private var monitorThread: Thread? = null
    private var monitorProcess: java.lang.Process? = null
    private val monitorRunning = AtomicBoolean(false)

    private val watchdogLock = Any()
    private var watchdogThread: Thread? = null
    private val watchdogRunning = AtomicBoolean(false)

    private val powerKeyGrabber = PowerKeyGrabber(
        isDisplayBlanked = { displayBlanked.get() },
        onShortPowerBlank = {
            dispatchCallback { it.onPowerKeyBlankRequest() }
        },
        onPowerWake = {
            // Restore physical panel immediately inside Shizuku UID 2000 before app IPC.
            setDisplayPower(true)
            dispatchCallback { it.onPowerKeyWakeRequest() }
        },
        onVolumeWake = {
            setDisplayPower(true)
            dispatchCallback { it.onVolumeWakeRequest() }
        },
        onForwardKey = { keyCode, isDown ->
            PowerKeyGrabber.injectKeyEvent(keyCode, isDown)
        }
    )

    private val clientDeathRecipient = IBinder.DeathRecipient {
        // App process crashed or was killed by OEM battery manager (e.g. HyperOS 4):
        // release Power-key grab + shell wake locks immediately and restore display power + Doze.
        awakeActive.set(false)
        keepScreenOn.set(false)
        powerKeyGrabDesired.set(false)
        stopWatchdogInternal()
        powerKeyGrabber.stop()
        stopVolumeKeyMonitorInternal()
        ShizukuPowerBridge.releaseAll()
        if (displayBlanked.getAndSet(false)) {
            runCatching {
                DisplayPowerBridge.setDisplayPower(true)
                nudgeBrightnessForWake()
            }
        }
        if (dozeDisabledByUs.getAndSet(false)) {
            runCatching { runCommand(4096, "dumpsys", "deviceidle", "enable") }
        }
        exitProcess(0)
    }

    constructor() : super()

    // Shizuku v13+ looks up the Context constructor first when starting UserService.
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    override fun destroy() {
        awakeActive.set(false)
        keepScreenOn.set(false)
        powerKeyGrabDesired.set(false)
        stopWatchdogInternal()
        powerKeyGrabber.stop()
        stopVolumeKeyMonitorInternal()
        ShizukuPowerBridge.releaseAll()
        unlinkClientLocked()
        if (displayBlanked.getAndSet(false)) {
            runCatching {
                DisplayPowerBridge.setDisplayPower(true)
                nudgeBrightnessForWake()
            }
        }
        if (dozeDisabledByUs.getAndSet(false)) {
            runCatching { runCommand(4096, "dumpsys", "deviceidle", "enable") }
        }
        exitProcess(0)
    }

    override fun exit() {
        destroy()
    }

    override fun getUid(): Int = Process.myUid()

    override fun whitelistPackage(packageName: String?): Boolean {
        val pkg = sanitizePackageName(packageName) ?: return false
        protectedPackage.set(pkg)
        val ok = applyPackageExemptions(pkg)
        // Also protect Shizuku itself so HyperOS 4 PowerKeeper does not kill the binder daemon mid-session.
        applyPackageExemptions(ShizukuController.SHIZUKU_PACKAGE)
        return ok
    }

    override fun disableDoze(packageName: String?): Boolean {
        awakeActive.set(true)
        sanitizePackageName(packageName)?.let { whitelistPackage(it) }
        ShizukuPowerBridge.acquireCpuWakeLock()
        syncShellScreenPowerState()

        runCommand(4096, "dumpsys", "deviceidle", "unforce")
        val res = runCommand(4096, "dumpsys", "deviceidle", "disable")
        val disabled = res.ok && !res.hasPermissionDenial &&
            (isDozeDisabled() || !res.output.contains("Unknown command", ignoreCase = true))
        if (disabled) {
            dozeDisabledByUs.set(true)
        }
        startWatchdogInternal()
        return disabled
    }

    override fun enableDoze(): Boolean {
        awakeActive.set(false)
        keepScreenOn.set(false)
        powerKeyGrabDesired.set(false)
        stopWatchdogInternal()
        ShizukuPowerBridge.releaseAll()
        dozeDisabledByUs.set(false)
        val res = runCommand(4096, "dumpsys", "deviceidle", "enable")
        return res.ok && !res.hasPermissionDenial
    }

    override fun isDozeDisabled(): Boolean {
        val res = runCommand(4096, "dumpsys", "deviceidle", "enabled")
        if (!res.ok || res.hasPermissionDenial) return false
        val trimmed = res.output.trim()
        return trimmed == "0" || trimmed.equals("false", ignoreCase = true)
    }

    override fun isDisplayPowerSupported(): Boolean = DisplayPowerBridge.isSupported()

    override fun setDisplayPower(on: Boolean): Boolean {
        val ok = DisplayPowerBridge.setDisplayPower(on)
        if (ok) {
            displayBlanked.set(!on)
            syncShellScreenPowerState()
            if (on) {
                nudgeBrightnessForWake()
            }
        } else if (on) {
            displayBlanked.set(false)
            syncShellScreenPowerState()
        }
        return ok
    }

    override fun setKeepScreenOn(keepOn: Boolean) {
        keepScreenOn.set(keepOn)
        syncShellScreenPowerState()
    }

    override fun notifySystemSleepReset() {
        displayBlanked.set(false)
        powerKeyGrabDesired.set(false)
        syncShellScreenPowerState()
    }

    override fun collapseStatusBar(): Boolean {
        val res = runCommand(4096, "cmd", "statusbar", "collapse")
        return res.ok && !res.hasPermissionDenial
    }

    override fun startPowerKeyGrab(): Boolean {
        // Safety rule: never grab the hardware Power button if we cannot blank/wake the display.
        if (!DisplayPowerBridge.isSupported()) {
            powerKeyGrabDesired.set(false)
            return false
        }
        powerKeyGrabDesired.set(true)
        return powerKeyGrabber.start()
    }

    override fun stopPowerKeyGrab() {
        powerKeyGrabDesired.set(false)
        powerKeyGrabber.stop()
    }

    override fun getPowerKeyGrabStatus(): String = powerKeyGrabber.statusDetail

    override fun registerClient(token: IBinder?, callback: IRedEyeShizukuCallback?) {
        synchronized(clientLock) {
            if (clientToken === token && clientCallback === callback) return
            unlinkClientInternal()
            clientToken = token
            clientCallback = callback
            if (token != null) {
                runCatching { token.linkToDeath(clientDeathRecipient, 0) }
            }
        }
    }

    override fun unregisterClient() {
        unlinkClientLocked()
    }

    override fun startVolumeKeyMonitor(): Boolean {
        synchronized(monitorLock) {
            if (monitorRunning.get() && monitorThread?.isAlive == true) return true
            monitorRunning.set(true)
            val thread = Thread({ runVolumeKeyMonitorLoop() }, "redeye-getevent").apply {
                isDaemon = true
            }
            monitorThread = thread
            thread.start()
            return true
        }
    }

    override fun stopVolumeKeyMonitor() {
        stopVolumeKeyMonitorInternal()
    }

    private fun applyPackageExemptions(pkg: String): Boolean {
        val wl = runCommand(4096, "dumpsys", "deviceidle", "whitelist", "+$pkg")
        // Rolling temp whitelist + active/exempted standby bucket + HyperOS/MIUI AppOps exemptions.
        runCommand(4096, "cmd", "deviceidle", "tempwhitelist", "-d", TEMP_WHITELIST_MS.toString(), pkg)
        val exempted = runCommand(4096, "am", "set-standby-bucket", pkg, "5")
        if (!exempted.ok || exempted.hasPermissionDenial) {
            runCommand(4096, "am", "set-standby-bucket", pkg, "active")
        }
        runCommand(4096, "cmd", "activity", "set-inactive", pkg, "false")
        runCommand(4096, "cmd", "appops", "set", pkg, "RUN_IN_BACKGROUND", "allow")
        runCommand(4096, "cmd", "appops", "set", pkg, "RUN_ANY_IN_BACKGROUND", "allow")
        runCommand(4096, "cmd", "appops", "set", pkg, "WAKE_LOCK", "allow")
        runCommand(4096, "cmd", "appops", "set", pkg, "START_FOREGROUND", "allow")
        // Ensure persistent foreground notification stays visible on Android 13-17 / HyperOS 4.
        runCommand(4096, "pm", "grant", pkg, "android.permission.POST_NOTIFICATIONS")
        runCommand(4096, "cmd", "appops", "set", pkg, "POST_NOTIFICATION", "allow")
        // Best-effort Xiaomi MIUI/HyperOS custom AppOps (10008 = AutoStart, 10021 = BgStartActivity).
        runCommand(4096, "cmd", "appops", "set", pkg, "10008", "allow")
        runCommand(4096, "cmd", "appops", "set", pkg, "10021", "allow")
        return wl.ok && !wl.hasPermissionDenial
    }

    private fun syncShellScreenPowerState() {
        if (!awakeActive.get()) {
            ShizukuPowerBridge.releaseScreenWakeLock()
            return
        }
        val blanked = displayBlanked.get()
        val keepOn = keepScreenOn.get()
        if (blanked || keepOn) {
            ShizukuPowerBridge.acquireScreenWakeLock()
            ShizukuPowerBridge.pingUserActivity(noChangeLights = blanked)
        } else {
            ShizukuPowerBridge.releaseScreenWakeLock()
        }
    }

    private fun startWatchdogInternal() {
        synchronized(watchdogLock) {
            if (watchdogRunning.get() && watchdogThread?.isAlive == true) return
            watchdogRunning.set(true)
            val thread = Thread({ runWatchdogLoop() }, "redeye-watchdog").apply {
                isDaemon = true
            }
            watchdogThread = thread
            thread.start()
        }
    }

    private fun stopWatchdogInternal() {
        val thread: Thread?
        synchronized(watchdogLock) {
            watchdogRunning.set(false)
            thread = watchdogThread
            watchdogThread = null
        }
        runCatching { thread?.interrupt() }
    }

    private fun runWatchdogLoop() {
        var tickCount = 0
        while (watchdogRunning.get() && awakeActive.get() && !Thread.currentThread().isInterrupted) {
            try {
                Thread.sleep(WATCHDOG_TICK_MS)
            } catch (_: InterruptedException) {
                break
            }
            if (!watchdogRunning.get() || !awakeActive.get()) break
            tickCount++

            // Keep shell CPU wake lock alive and pulse userActivity every 10s when screen must stay awake.
            ShizukuPowerBridge.acquireCpuWakeLock()
            val blanked = displayBlanked.get()
            if (blanked || keepScreenOn.get()) {
                ShizukuPowerBridge.acquireScreenWakeLock()
                ShizukuPowerBridge.pingUserActivity(noChangeLights = blanked)
            }

            // Every 60s re-enforce Doze disable and dropped Power-key grab against HyperOS 4 sweeps.
            if (tickCount % WATCHDOG_DOZE_REASSERT_TICKS == 0) {
                if (dozeDisabledByUs.get() && !isDozeDisabled()) {
                    runCommand(4096, "dumpsys", "deviceidle", "unforce")
                    runCommand(4096, "dumpsys", "deviceidle", "disable")
                }
                if (powerKeyGrabDesired.get() && !powerKeyGrabber.isActive && DisplayPowerBridge.isSupported()) {
                    runCatching { powerKeyGrabber.start() }
                }
            }

            // Refresh 5-minute rolling exemptions every 180s in one batched shell invocation (~20x fewer forks).
            if (tickCount % WATCHDOG_EXEMPTION_REFRESH_TICKS == 0) {
                val pkgs = buildList {
                    protectedPackage.get()?.let { add(it) }
                    add(ShizukuController.SHIZUKU_PACKAGE)
                }
                refreshRollingExemptionsBatched(pkgs)
            }
        }
    }

    private fun refreshRollingExemptionsBatched(packages: List<String>) {
        val script = buildBatchedRollingExemptionCommand(packages, TEMP_WHITELIST_MS) ?: return
        runCommand(4096, "/system/bin/sh", "-c", script)
    }

    private fun runVolumeKeyMonitorLoop() {
        val detector = VolumeChordDetector()
        var proc: java.lang.Process? = null
        try {
            proc = ProcessBuilder("getevent")
                .redirectErrorStream(true)
                .start()
            synchronized(monitorLock) {
                if (!monitorRunning.get()) {
                    proc.destroyForcibly()
                    return
                }
                monitorProcess = proc
            }

            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                while (monitorRunning.get() && !Thread.currentThread().isInterrupted) {
                    val line = reader.readLine() ?: break
                    // Secondary chord feed for volume keys only so touch/sensor EV_KEY noise never pollutes chord state.
                    PowerKeyDeviceScanner.parseGetEventKeyLine(line)?.let { (code, isDown) ->
                        if (code == PowerKeyDeviceScanner.KEY_VOLUMEDOWN ||
                            code == PowerKeyDeviceScanner.KEY_VOLUMEUP
                        ) {
                            powerKeyGrabber.notifyExternalKey(code, isDown)
                        }
                    }
                    val action = detector.onGetEventLine(
                        line = line,
                        nowMs = SystemClock.elapsedRealtime(),
                        isDisplayBlanked = displayBlanked.get()
                    )
                    when (action) {
                        VolumeKeyAction.WAKE_DISPLAY -> {
                            setDisplayPower(true)
                            dispatchCallback { it.onVolumeWakeRequest() }
                        }
                        VolumeKeyAction.BLANK_DISPLAY -> {
                            if (!powerKeyGrabber.isPowerActiveOrRecent()) {
                                dispatchCallback { it.onVolumeChordBlankRequest() }
                            }
                        }
                        VolumeKeyAction.NONE -> Unit
                    }
                }
            }
        } catch (_: Exception) {
            // Best-effort: device may restrict /dev/input under SELinux; UI/notification triggers still work.
        } finally {
            runCatching { proc?.destroyForcibly() }
            synchronized(monitorLock) {
                if (monitorProcess === proc) {
                    monitorProcess = null
                }
                monitorRunning.set(false)
            }
        }
    }

    private fun stopVolumeKeyMonitorInternal() {
        val proc: java.lang.Process?
        val thread: Thread?
        synchronized(monitorLock) {
            monitorRunning.set(false)
            proc = monitorProcess
            monitorProcess = null
            thread = monitorThread
            monitorThread = null
        }
        runCatching { proc?.destroyForcibly() }
        runCatching { thread?.interrupt() }
    }

    private fun dispatchCallback(call: (IRedEyeShizukuCallback) -> Unit) {
        val cb = synchronized(clientLock) { clientCallback } ?: return
        runCatching { call(cb) }
    }

    private fun unlinkClientLocked() {
        synchronized(clientLock) {
            unlinkClientInternal()
        }
    }

    private fun unlinkClientInternal() {
        clientToken?.let { token ->
            runCatching { token.unlinkToDeath(clientDeathRecipient, 0) }
        }
        clientToken = null
        clientCallback = null
    }

    // Android 15-17 OEM displays (HyperOS/ColorOS) can leave backlight at 0 after POWER_MODE_NORMAL
    // until a brightness recalculation triggers; shift by +/-1 and restore original value immediately.
    private fun nudgeBrightnessForWake() {
        runCatching {
            val current = runCommand(4096, "settings", "get", "system", "screen_brightness")
                .output
                .trim()
                .toIntOrNull()
                ?: return
            if (current < 0) return
            val nudged = if (current > 1) current - 1 else current + 1
            runCommand(4096, "settings", "put", "system", "screen_brightness", nudged.toString())
            runCommand(4096, "settings", "put", "system", "screen_brightness", current.toString())
        }
    }

    internal data class CommandResult(val exitCode: Int, val output: String) {
        val ok: Boolean get() = exitCode == 0
        val hasPermissionDenial: Boolean
            get() = output.contains("Permission Denial", ignoreCase = true)
    }

    internal companion object {
        private const val WATCHDOG_TICK_MS = 10_000L
        private const val WATCHDOG_DOZE_REASSERT_TICKS = 6
        private const val WATCHDOG_EXEMPTION_REFRESH_TICKS = 18
        private const val TEMP_WHITELIST_MS = 300_000L

        private val PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

        fun sanitizePackageName(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            return raw.takeIf { PACKAGE_REGEX.matches(it) }
        }

        fun buildBatchedRollingExemptionCommand(
            packages: List<String>,
            tempWhitelistMs: Long = TEMP_WHITELIST_MS,
        ): String? {
            val cleanPkgs = packages.mapNotNull { sanitizePackageName(it) }.distinct()
            if (cleanPkgs.isEmpty()) return null
            val durationMs = tempWhitelistMs.coerceAtLeast(60_000L)
            return cleanPkgs.joinToString("; ") { pkg ->
                "cmd deviceidle tempwhitelist -d $durationMs $pkg; am set-standby-bucket $pkg active"
            }
        }

        fun runCommand(maxOutputChars: Int = 4096, vararg args: String): CommandResult {
            return try {
                val process = ProcessBuilder(*args)
                    .redirectErrorStream(true)
                    .start()
                val outBuf = StringBuilder()
                val readerThread = Thread {
                    runCatching {
                        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                            var line = reader.readLine()
                            while (line != null && outBuf.length < maxOutputChars) {
                                if (outBuf.isNotEmpty()) outBuf.append('\n')
                                outBuf.append(line)
                                line = reader.readLine()
                            }
                        }
                    }
                }.apply {
                    isDaemon = true
                    start()
                }
                val finished = process.waitFor(8, TimeUnit.SECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    readerThread.join(500)
                    CommandResult(-1, outBuf.toString())
                } else {
                    readerThread.join(1000)
                    CommandResult(process.exitValue(), outBuf.toString())
                }
            } catch (e: Exception) {
                CommandResult(-1, e.message ?: "exec failed")
            }
        }
    }
}
