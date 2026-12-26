package com.iolmoapp.redeye

import android.content.Context
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
    private val screenshotInFlight = AtomicBoolean(false)
    private val nextShotId = AtomicLong(1L)
    private val screenshotBuffer = AtomicReference<BufferedScreenshot?>(null)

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
        onLongPowerPress = {
            Thread({
                runCommand(4096, "input", "keyevent", "--longpress", "26")
            }, "redeye-longpwr").apply {
                isDaemon = true
                start()
            }
        },
        onScreenshotChord = {
            captureAndDispatchScreenshot()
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
        screenshotBuffer.set(null)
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
        screenshotBuffer.set(null)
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

    override fun readScreenshotChunk(shotId: Long, offset: Int, maxLength: Int): ByteArray? {
        val buffered = screenshotBuffer.get() ?: return null
        if (buffered.id != shotId || offset < 0) return null
        if (offset >= buffered.bytes.size) return ByteArray(0)
        val clampedLen = maxLength.coerceIn(1, MAX_BINDER_CHUNK_BYTES)
        val end = minOf(offset + clampedLen, buffered.bytes.size)
        return buffered.bytes.copyOfRange(offset, end)
    }

    override fun clearScreenshotBuffer(shotId: Long) {
        val current = screenshotBuffer.get() ?: return
        if (current.id == shotId) {
            screenshotBuffer.compareAndSet(current, null)
        }
    }

    override fun saveScreenshotDirect(shotId: Long): String? {
        val buffered = screenshotBuffer.get() ?: return null
        if (buffered.id != shotId) return null
        val savedPath = writeScreenshotDirectToStorage(buffered.bytes)
        if (savedPath != null) {
            screenshotBuffer.compareAndSet(buffered, null)
        }
        return savedPath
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

            // Every ~30s re-enforce Doze disable, package exemptions, and dropped Power-key grab against HyperOS 4 sweeps.
            if (tickCount % WATCHDOG_REASSERT_EVERY_TICKS == 0) {
                if (dozeDisabledByUs.get() && !isDozeDisabled()) {
                    runCommand(4096, "dumpsys", "deviceidle", "unforce")
                    runCommand(4096, "dumpsys", "deviceidle", "disable")
                }
                protectedPackage.get()?.let { pkg ->
                    refreshRollingExemptions(pkg)
                }
                refreshRollingExemptions(ShizukuController.SHIZUKU_PACKAGE)

                if (powerKeyGrabDesired.get() && !powerKeyGrabber.isActive && DisplayPowerBridge.isSupported()) {
                    runCatching { powerKeyGrabber.start() }
                }
            }
        }
    }

    private fun refreshRollingExemptions(pkg: String) {
        runCommand(4096, "dumpsys", "deviceidle", "whitelist", "+$pkg")
        runCommand(4096, "cmd", "deviceidle", "tempwhitelist", "-d", TEMP_WHITELIST_MS.toString(), pkg)
        runCommand(4096, "am", "set-standby-bucket", pkg, "active")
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

    /**
     * Captures the primary display via `/system/bin/screencap` (allowed for shell UID 2000 on
     * Android / HyperOS without INJECT_EVENTS) and buffers the PNG for chunked Binder byte[]
     * transfer — avoiding cross-domain SELinux fifo_file/fd denials on Android 10+.
     */
    private fun captureAndDispatchScreenshot() {
        if (displayBlanked.get()) return
        if (!screenshotInFlight.compareAndSet(false, true)) return

        Thread({
            try {
                if (displayBlanked.get()) return@Thread

                val (pngBytes, error) = captureScreenshotWithDiagnostics()
                if (pngBytes == null) {
                    dispatchCallback { it.onScreenshotReady(0L, 0, error ?: "screencap_failed") }
                    return@Thread
                }

                val shotId = nextShotId.getAndIncrement()
                screenshotBuffer.set(BufferedScreenshot(shotId, pngBytes))

                val cb = synchronized(clientLock) { clientCallback }
                if (cb == null) {
                    saveScreenshotDirect(shotId)
                    return@Thread
                }

                val sent = runCatching {
                    cb.onScreenshotReady(shotId, pngBytes.size, null)
                    true
                }.getOrDefault(false)

                if (!sent) {
                    saveScreenshotDirect(shotId)
                }
            } finally {
                screenshotInFlight.set(false)
            }
        }, "redeye-screencap").apply {
            isDaemon = true
            start()
        }
    }

    private fun writeScreenshotDirectToStorage(pngBytes: ByteArray): String? {
        if (!ScreenshotSaver.isValidPng(pngBytes)) return null
        val primaryRel = ScreenshotSaver.preferredRelativePath()
        val fallbackRel = "Pictures/Screenshots"
        val relPaths = if (primaryRel == fallbackRel) listOf(primaryRel) else listOf(primaryRel, fallbackRel)
        val fileName = ScreenshotSaver.buildFileName()

        for (rel in relPaths) {
            val outFile = runCatching {
                val dir = File("/sdcard/$rel")
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, fileName)
                file.writeBytes(pngBytes)
                if (file.length() == pngBytes.size.toLong()) file else null
            }.getOrNull() ?: continue

            triggerMediaScan(outFile.absolutePath)
            return outFile.absolutePath
        }
        return null
    }

    private fun triggerMediaScan(absolutePath: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fileScan = runCommand(
                4096,
                "content", "call",
                "--uri", "content://media",
                "--method", "scan_file",
                "--arg", absolutePath
            )
            if (!fileScan.ok ||
                fileScan.hasPermissionDenial ||
                fileScan.output.contains("Error", ignoreCase = true) ||
                fileScan.output.contains("Exception", ignoreCase = true)
            ) {
                runCommand(
                    4096,
                    "content", "call",
                    "--uri", "content://media",
                    "--method", "scan_volume",
                    "--arg", "external_primary"
                )
            }
        } else {
            runCommand(
                4096,
                "am", "broadcast",
                "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
                "-d", "file://$absolutePath"
            )
        }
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

    private data class BufferedScreenshot(val id: Long, val bytes: ByteArray)

    private data class CaptureAttempt(val bytes: ByteArray?, val error: String?)

    internal data class CommandResult(val exitCode: Int, val output: String) {
        val ok: Boolean get() = exitCode == 0
        val hasPermissionDenial: Boolean
            get() = output.contains("Permission Denial", ignoreCase = true)
    }

    internal companion object {
        private const val WATCHDOG_TICK_MS = 10_000L
        private const val WATCHDOG_REASSERT_EVERY_TICKS = 3
        private const val TEMP_WHITELIST_MS = 300_000L
        private const val MAX_SCREENSHOT_BYTES = 32 * 1024 * 1024
        internal const val MAX_BINDER_CHUNK_BYTES = 256 * 1024

        private val PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

        fun sanitizePackageName(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            return raw.takeIf { PACKAGE_REGEX.matches(it) }
        }

        fun captureScreenshotWithDiagnostics(): Pair<ByteArray?, String?> {
            val bin = if (File("/system/bin/screencap").canExecute()) {
                "/system/bin/screencap"
            } else {
                "screencap"
            }
            val primaryDisplayId = DisplayPowerBridge.getPrimaryPhysicalDisplayId()

            val attempts = buildList<() -> CaptureAttempt> {
                add { runScreencapStdout(bin, "-p") }
                if (primaryDisplayId != null) {
                    add { runScreencapStdout(bin, "-d", primaryDisplayId.toString(), "-p") }
                }
                add { runScreencapTempFile(bin, displayId = null) }
                if (primaryDisplayId != null) {
                    add { runScreencapTempFile(bin, displayId = primaryDisplayId) }
                }
            }

            var lastError: String? = null
            for (attempt in attempts) {
                val result = attempt()
                if (result.bytes != null) return result.bytes to null
                if (!result.error.isNullOrBlank()) {
                    lastError = result.error
                }
            }
            return null to (lastError ?: "screencap_failed")
        }

        private fun runScreencapStdout(vararg args: String): CaptureAttempt {
            return try {
                val proc = ProcessBuilder(*args)
                    .redirectErrorStream(false)
                    .start()
                val errBuf = StringBuilder()
                // Drain stderr separately so OEM/SurfaceFlinger warnings never corrupt PNG stdout.
                val errDrainer = Thread({
                    runCatching {
                        BufferedReader(InputStreamReader(proc.errorStream)).use { reader ->
                            var line = reader.readLine()
                            while (line != null) {
                                if (errBuf.length < 160) {
                                    if (errBuf.isNotEmpty()) errBuf.append(' ')
                                    errBuf.append(line.trim())
                                }
                                line = reader.readLine()
                            }
                        }
                    }
                }, "redeye-screencap-err").apply {
                    isDaemon = true
                    start()
                }
                val outBuf = ByteArrayOutputStream(512 * 1024)
                val outReader = Thread({
                    runCatching {
                        proc.inputStream.use { input ->
                            val chunk = ByteArray(32 * 1024)
                            var total = 0
                            while (total < MAX_SCREENSHOT_BYTES) {
                                val n = input.read(chunk)
                                if (n <= 0) break
                                outBuf.write(chunk, 0, n)
                                total += n
                            }
                        }
                    }
                }, "redeye-screencap-out").apply {
                    isDaemon = true
                    start()
                }
                val finished = proc.waitFor(10, TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    return CaptureAttempt(null, "timeout")
                }
                outReader.join(1500)
                errDrainer.join(500)
                val exit = proc.exitValue()
                val errText = errBuf.toString().trim().take(80)
                if (exit != 0) {
                    return CaptureAttempt(null, if (errText.isNotEmpty()) "exit=$exit:$errText" else "exit=$exit")
                }
                val bytes = outBuf.toByteArray()
                if (!ScreenshotSaver.isValidPng(bytes)) {
                    return CaptureAttempt(
                        null,
                        if (errText.isNotEmpty()) "bad_png(${bytes.size}B):$errText" else "bad_png(${bytes.size}B)"
                    )
                }
                CaptureAttempt(bytes, null)
            } catch (e: Exception) {
                CaptureAttempt(null, (e.message ?: e.javaClass.simpleName).take(80))
            }
        }

        private fun runScreencapTempFile(bin: String, displayId: Long?): CaptureAttempt {
            val tmpFile = File("/data/local/tmp/redeye_shot_${SystemClock.elapsedRealtime()}.png")
            return try {
                val res = if (displayId != null) {
                    runCommand(512, bin, "-d", displayId.toString(), "-p", tmpFile.absolutePath)
                } else {
                    runCommand(512, bin, "-p", tmpFile.absolutePath)
                }
                if (!res.ok) {
                    val msg = res.output.replace('\n', ' ').trim().take(80)
                    return CaptureAttempt(null, if (msg.isNotEmpty()) "tmp_exit=${res.exitCode}:$msg" else "tmp_exit=${res.exitCode}")
                }
                if (!tmpFile.exists()) return CaptureAttempt(null, "tmp_missing")
                val size = tmpFile.length()
                if (size < 8 || size > MAX_SCREENSHOT_BYTES) {
                    return CaptureAttempt(null, "tmp_size=$size")
                }
                val bytes = tmpFile.readBytes()
                if (!ScreenshotSaver.isValidPng(bytes)) {
                    return CaptureAttempt(null, "tmp_bad_png(${bytes.size}B)")
                }
                CaptureAttempt(bytes, null)
            } catch (e: Exception) {
                CaptureAttempt(null, ("tmp:" + (e.message ?: e.javaClass.simpleName)).take(80))
            } finally {
                runCatching { tmpFile.delete() }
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
