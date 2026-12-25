package com.iolmoapp.redeye

import android.annotation.SuppressLint
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import java.io.FileDescriptor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class PowerChordDecision(
    val triggerPowerWake: Boolean = false,
    val triggerVolumeWake: Boolean = false,
    val triggerScreenshotChord: Boolean = false,
    val scheduleLongPress: Boolean = false,
    val cancelLongPress: Boolean = false,
    val scheduleShortBlankSeq: Long? = null,
    val cancelPendingBlank: Boolean = false,
    val suppressGrabbedKeyForward: Boolean = false
)

/**
 * Pure, deterministic state machine governing Power-button Screen-Off Awake vs. multi-button
 * hardware chords (e.g. Power + Volume Down screenshot, Power + Volume Up, Power + Action/Camera).
 *
 * Only a standalone short Power press — with no other physical button held, pressed during Power,
 * released right before Power, or pressed right after Power release — blanks the screen.
 */
internal class PowerKeyChordStateMachine(
    private val toggleCooldownMs: Long = TOGGLE_COOLDOWN_MS,
    private val prePressChordGraceMs: Long = PRE_PRESS_CHORD_GRACE_MS,
    private val postReleaseChordGraceMs: Long = POST_RELEASE_CHORD_GRACE_MS,
    private val screenshotCooldownMs: Long = SCREENSHOT_COOLDOWN_MS,
    private val staleKeyTimeoutMs: Long = STALE_KEY_TIMEOUT_MS
) {
    private val lock = Any()
    private var powerDown = false
    private var powerDownAtMs = Long.MIN_VALUE / 4
    private var powerUpAtMs = Long.MIN_VALUE / 4
    private var wokeOnPowerDown = false
    private var longPressTriggered = false
    private var powerChorded = false
    private var screenshotTriggeredForChord = false
    private var pendingBlankActive = false
    private var pendingBlankSeq = 0L
    private var lastToggleAtMs = Long.MIN_VALUE / 4
    private var lastScreenshotAtMs = Long.MIN_VALUE / 4
    private var lastOtherKeyUpAtMs = Long.MIN_VALUE / 4

    // Track evdev-polled keys and getevent-fallback keys separately so duplicate streams never clobber each other.
    private val pollOtherKeysDown = mutableMapOf<Int, Long>()
    private val externalOtherKeysDown = mutableMapOf<Int, Long>()

    fun isPowerActiveOrRecent(nowMs: Long): Boolean = synchronized(lock) {
        powerDown || pendingBlankActive || (nowMs - powerUpAtMs) <= postReleaseChordGraceMs
    }

    fun onPowerKey(isDown: Boolean, nowMs: Long, isDisplayBlanked: Boolean): PowerChordDecision =
        synchronized(lock) {
            pruneStaleKeysLocked(nowMs)

            if (isDown) {
                if (powerDown) return PowerChordDecision()
                powerDown = true
                powerDownAtMs = nowMs
                longPressTriggered = false
                wokeOnPowerDown = false
                screenshotTriggeredForChord = false

                val hadPendingBlank = pendingBlankActive
                pendingBlankActive = false

                if (isDisplayBlanked) {
                    var wake = false
                    if (nowMs - lastToggleAtMs >= toggleCooldownMs) {
                        lastToggleAtMs = nowMs
                        wokeOnPowerDown = true
                        wake = true
                    }
                    val otherDown = hasOtherKeyDownLocked()
                    powerChorded = otherDown
                    return PowerChordDecision(
                        triggerPowerWake = wake,
                        scheduleLongPress = !otherDown,
                        cancelLongPress = true,
                        cancelPendingBlank = hadPendingBlank
                    )
                }

                val otherDown = hasOtherKeyDownLocked()
                val recentOtherRelease = (nowMs - lastOtherKeyUpAtMs) <= prePressChordGraceMs
                if (otherDown || recentOtherRelease) {
                    powerChorded = true
                    var triggerScreenshot = false
                    if (otherDown &&
                        isOnlyVolumeDownActiveLocked() &&
                        (nowMs - lastScreenshotAtMs) >= screenshotCooldownMs
                    ) {
                        screenshotTriggeredForChord = true
                        lastScreenshotAtMs = nowMs
                        triggerScreenshot = true
                    }
                    return PowerChordDecision(
                        triggerScreenshotChord = triggerScreenshot,
                        cancelLongPress = true,
                        cancelPendingBlank = hadPendingBlank
                    )
                }

                powerChorded = false
                return PowerChordDecision(
                    scheduleLongPress = true,
                    cancelLongPress = true,
                    cancelPendingBlank = hadPendingBlank
                )
            } else {
                if (!powerDown) return PowerChordDecision()
                powerDown = false
                powerUpAtMs = nowMs

                val otherDown = hasOtherKeyDownLocked()
                val shouldScheduleBlank = !wokeOnPowerDown &&
                    !longPressTriggered &&
                    !powerChorded &&
                    !isDisplayBlanked &&
                    !otherDown &&
                    (nowMs - lastToggleAtMs) >= toggleCooldownMs

                val seq = if (shouldScheduleBlank) {
                    pendingBlankActive = true
                    pendingBlankSeq += 1L
                    pendingBlankSeq
                } else {
                    pendingBlankActive = false
                    null
                }

                wokeOnPowerDown = false
                longPressTriggered = false
                powerChorded = false
                screenshotTriggeredForChord = false

                return PowerChordDecision(
                    cancelLongPress = true,
                    scheduleShortBlankSeq = seq
                )
            }
        }

    fun onOtherKey(
        code: Int,
        isDown: Boolean,
        fromExternal: Boolean,
        nowMs: Long,
        isDisplayBlanked: Boolean
    ): PowerChordDecision = synchronized(lock) {
        if (!PowerKeyDeviceScanner.isOtherPhysicalButton(code)) return PowerChordDecision()
        pruneStaleKeysLocked(nowMs)

        val map = if (fromExternal) externalOtherKeysDown else pollOtherKeysDown
        if (isDown) {
            map[code] = nowMs

            if (isDisplayBlanked) {
                val isVolume = code == PowerKeyDeviceScanner.KEY_VOLUMEDOWN ||
                    code == PowerKeyDeviceScanner.KEY_VOLUMEUP
                if (isVolume && !fromExternal && (nowMs - lastToggleAtMs) >= toggleCooldownMs) {
                    lastToggleAtMs = nowMs
                    return PowerChordDecision(triggerVolumeWake = true)
                }
                return PowerChordDecision()
            }

            if (powerDown) {
                powerChorded = true
                var triggerScreenshot = false
                if (!screenshotTriggeredForChord &&
                    code == PowerKeyDeviceScanner.KEY_VOLUMEDOWN &&
                    isOnlyVolumeDownActiveLocked() &&
                    (nowMs - lastScreenshotAtMs) >= screenshotCooldownMs
                ) {
                    screenshotTriggeredForChord = true
                    lastScreenshotAtMs = nowMs
                    triggerScreenshot = true
                }
                return PowerChordDecision(
                    triggerScreenshotChord = triggerScreenshot,
                    cancelLongPress = true,
                    suppressGrabbedKeyForward = triggerScreenshot
                )
            }

            if (pendingBlankActive) {
                pendingBlankActive = false
                var triggerScreenshot = false
                if (code == PowerKeyDeviceScanner.KEY_VOLUMEDOWN &&
                    isOnlyVolumeDownActiveLocked() &&
                    (nowMs - powerUpAtMs) <= postReleaseChordGraceMs &&
                    (nowMs - lastScreenshotAtMs) >= screenshotCooldownMs
                ) {
                    lastScreenshotAtMs = nowMs
                    triggerScreenshot = true
                }
                return PowerChordDecision(
                    triggerScreenshotChord = triggerScreenshot,
                    cancelPendingBlank = true,
                    suppressGrabbedKeyForward = triggerScreenshot
                )
            }

            return PowerChordDecision()
        } else {
            val removed = map.remove(code) != null
            if (removed) {
                lastOtherKeyUpAtMs = nowMs
            }
            return PowerChordDecision()
        }
    }

    fun onShortBlankTimerFired(seq: Long, nowMs: Long, isDisplayBlanked: Boolean): Boolean =
        synchronized(lock) {
            pruneStaleKeysLocked(nowMs)
            if (!pendingBlankActive || seq != pendingBlankSeq) return false
            pendingBlankActive = false
            if (powerDown || powerChorded || isDisplayBlanked || hasOtherKeyDownLocked()) {
                return false
            }
            if (nowMs - lastToggleAtMs < toggleCooldownMs) return false
            lastToggleAtMs = nowMs
            return true
        }

    fun onLongPressTimerFired(nowMs: Long): Boolean = synchronized(lock) {
        pruneStaleKeysLocked(nowMs)
        if (!powerDown || powerChorded || hasOtherKeyDownLocked()) return false
        longPressTriggered = true
        return true
    }

    fun reset() = synchronized(lock) {
        powerDown = false
        wokeOnPowerDown = false
        longPressTriggered = false
        powerChorded = false
        screenshotTriggeredForChord = false
        pendingBlankActive = false
        pollOtherKeysDown.clear()
        externalOtherKeysDown.clear()
    }

    private fun pruneStaleKeysLocked(nowMs: Long) {
        pollOtherKeysDown.entries.removeAll { (_, downAt) -> (nowMs - downAt) > staleKeyTimeoutMs }
        externalOtherKeysDown.entries.removeAll { (_, downAt) -> (nowMs - downAt) > staleKeyTimeoutMs }
    }

    private fun hasOtherKeyDownLocked(): Boolean =
        pollOtherKeysDown.isNotEmpty() || externalOtherKeysDown.isNotEmpty()

    private fun isOnlyVolumeDownActiveLocked(): Boolean {
        val all = HashSet<Int>(pollOtherKeysDown.size + externalOtherKeysDown.size)
        all.addAll(pollOtherKeysDown.keys)
        all.addAll(externalOtherKeysDown.keys)
        return all.size == 1 && PowerKeyDeviceScanner.KEY_VOLUMEDOWN in all
    }

    companion object {
        const val LONG_PRESS_MS = 650L
        const val TOGGLE_COOLDOWN_MS = 350L
        const val PRE_PRESS_CHORD_GRACE_MS = 80L
        const val POST_RELEASE_CHORD_GRACE_MS = 120L
        const val SCREENSHOT_COOLDOWN_MS = 450L
        const val STALE_KEY_TIMEOUT_MS = 10_000L
    }
}

/**
 * Grabs dedicated hardware Power-key evdev node(s) via Linux `EVIOCGRAB` inside Shizuku (UID 2000)
 * so Android / HyperOS PhoneWindowManager does not put the phone to sleep on short Power clicks.
 *
 * Also passively observes auxiliary hardware button evdev nodes (without `EVIOCGRAB`) so pressing
 * Power together with Volume Down (screenshot) or any other physical button suppresses Screen-Off
 * Awake and forwards the screenshot chord cleanly.
 *
 * Kernel safety guarantee: `EVIOCGRAB` is bound strictly to the open file descriptor; Linux
 * `evdev_release()` automatically releases the grab the instant `fd` closes or the process dies.
 */
internal class PowerKeyGrabber(
    private val isDisplayBlanked: () -> Boolean,
    private val onShortPowerBlank: () -> Unit,
    private val onPowerWake: () -> Unit,
    private val onVolumeWake: () -> Unit,
    private val onLongPowerPress: () -> Unit,
    private val onScreenshotChord: () -> Unit,
    private val onForwardKey: (androidKeyCode: Int, isDown: Boolean) -> Unit
) {
    private val lock = Any()
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null
    private var wakePipeRead: FileDescriptor? = null
    private var wakePipeWrite: FileDescriptor? = null
    private var grabbedFds: MutableList<FileDescriptor> = mutableListOf()
    private var observedFds: MutableList<FileDescriptor> = mutableListOf()

    private val chordState = PowerKeyChordStateMachine()
    private val timerLock = Any()
    private var longPressTask: ScheduledFuture<*>? = null
    private var shortBlankTask: ScheduledFuture<*>? = null

    @Volatile
    var isActive: Boolean = false
        private set

    @Volatile
    var statusDetail: String = "inactive"
        private set

    private val timerScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "redeye-pwr-timers").apply { isDaemon = true }
    }

    fun isPowerActiveOrRecent(): Boolean =
        chordState.isPowerActiveOrRecent(SystemClock.elapsedRealtime())

    /**
     * Secondary fallback hook fed by `getevent` in case an auxiliary hardware button evdev node
     * could not be opened directly by the grabber.
     */
    fun notifyExternalKey(code: Int, isDown: Boolean) {
        if (!running.get() || !isActive) return
        val decision = chordState.onOtherKey(
            code = code,
            isDown = isDown,
            fromExternal = true,
            nowMs = SystemClock.elapsedRealtime(),
            isDisplayBlanked = isDisplayBlanked()
        )
        applyDecision(decision)
    }

    fun start(): Boolean {
        if (running.get() && isActive) return true
        stop()

        val probe = RedEyeShizukuService.runCommand(131_072, "getevent", "-p")
        if (!probe.ok || probe.output.isBlank()) {
            statusDetail = "getevent_failed"
            return false
        }

        val allDevices = PowerKeyDeviceScanner.parseGetEventCapabilities(probe.output)
        val targets = PowerKeyDeviceScanner.selectSafePowerKeyDevices(allDevices)
        if (targets.isEmpty()) {
            statusDetail = "no_power_device"
            return false
        }

        val openedGrabbed = mutableListOf<FileDescriptor>()
        val grabbedPaths = mutableListOf<String>()
        var lastError = "grab_failed"

        for (target in targets) {
            try {
                val fd = Os.open(target.path, OsConstants.O_RDONLY, 0)
                val grabErr = grabEvdev(fd)
                if (grabErr == null) {
                    openedGrabbed.add(fd)
                    grabbedPaths.add(target.path)
                } else {
                    lastError = "$grabErr:${target.path}"
                    runCatching { Os.close(fd) }
                }
            } catch (e: Exception) {
                lastError = "${e.javaClass.simpleName}:${target.path}"
            }
        }

        if (openedGrabbed.isEmpty()) {
            statusDetail = lastError
            return false
        }

        // Open auxiliary hardware button nodes read-only (NO EVIOCGRAB) to detect multi-button chords.
        val auxTargets = PowerKeyDeviceScanner.selectAuxiliaryKeyDevices(allDevices, grabbedPaths.toSet())
        val openedObserved = mutableListOf<FileDescriptor>()
        for (aux in auxTargets) {
            runCatching {
                openedObserved.add(Os.open(aux.path, OsConstants.O_RDONLY, 0))
            }
        }

        val pipe = try {
            Os.pipe()
        } catch (_: Exception) {
            for (fd in openedGrabbed) runCatching { Os.close(fd) }
            for (fd in openedObserved) runCatching { Os.close(fd) }
            statusDetail = "pipe_failed"
            return false
        }

        chordState.reset()
        synchronized(lock) {
            grabbedFds = openedGrabbed
            observedFds = openedObserved
            wakePipeRead = pipe[0]
            wakePipeWrite = pipe[1]
            running.set(true)
            isActive = true
            statusDetail = "ok:${grabbedPaths.joinToString(",")}"

            val grabbedSnapshot = openedGrabbed.toList()
            val observedSnapshot = openedObserved.toList()
            val wakeReadSnapshot = pipe[0]
            val thread = Thread(
                { runEventLoop(grabbedSnapshot, observedSnapshot, wakeReadSnapshot) },
                "redeye-pwr-grab"
            ).apply {
                isDaemon = true
            }
            readerThread = thread
            thread.start()
        }
        return true
    }

    fun stop() {
        val writeEnd: FileDescriptor?
        val thread: Thread?
        synchronized(lock) {
            running.set(false)
            isActive = false
            writeEnd = wakePipeWrite
            wakePipeWrite = null
            thread = readerThread
            readerThread = null
        }

        cancelAllTimers()
        chordState.reset()

        if (writeEnd != null) {
            runCatching { Os.write(writeEnd, byteArrayOf(1), 0, 1) }
            runCatching { Os.close(writeEnd) }
        }

        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(500) }
            if (thread.isAlive) {
                runCatching { thread.interrupt() }
            }
        }

        synchronized(lock) {
            if (!running.get()) {
                closeAllFdsLocked()
                statusDetail = "inactive"
            }
        }
    }

    private fun closeAllFdsLocked() {
        for (fd in grabbedFds) {
            runCatching { Os.close(fd) }
        }
        grabbedFds.clear()
        for (fd in observedFds) {
            runCatching { Os.close(fd) }
        }
        observedFds.clear()
        wakePipeRead?.let { runCatching { Os.close(it) } }
        wakePipeRead = null
    }

    private fun cancelAllTimers() {
        synchronized(timerLock) {
            longPressTask?.cancel(false)
            longPressTask = null
            shortBlankTask?.cancel(false)
            shortBlankTask = null
        }
    }

    private fun applyDecision(decision: PowerChordDecision) {
        if (decision.cancelLongPress) {
            synchronized(timerLock) {
                longPressTask?.cancel(false)
                longPressTask = null
            }
        }
        if (decision.cancelPendingBlank) {
            synchronized(timerLock) {
                shortBlankTask?.cancel(false)
                shortBlankTask = null
            }
        }
        if (decision.triggerPowerWake) {
            runCatching { onPowerWake() }
        }
        if (decision.triggerVolumeWake) {
            runCatching { onVolumeWake() }
        }
        if (decision.triggerScreenshotChord) {
            runCatching { onScreenshotChord() }
        }
        if (decision.scheduleLongPress) {
            synchronized(timerLock) {
                longPressTask?.cancel(false)
                longPressTask = timerScheduler.schedule({
                    if (running.get() && chordState.onLongPressTimerFired(SystemClock.elapsedRealtime())) {
                        runCatching { onLongPowerPress() }
                    }
                }, PowerKeyChordStateMachine.LONG_PRESS_MS, TimeUnit.MILLISECONDS)
            }
        }
        val seq = decision.scheduleShortBlankSeq
        if (seq != null) {
            synchronized(timerLock) {
                shortBlankTask?.cancel(false)
                shortBlankTask = timerScheduler.schedule({
                    if (running.get() &&
                        chordState.onShortBlankTimerFired(seq, SystemClock.elapsedRealtime(), isDisplayBlanked())
                    ) {
                        runCatching { onShortPowerBlank() }
                    }
                }, PowerKeyChordStateMachine.POST_RELEASE_CHORD_GRACE_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun runEventLoop(
        grabbedEventFds: List<FileDescriptor>,
        observedEventFds: List<FileDescriptor>,
        wakeRead: FileDescriptor
    ) {
        val is64Bit = Process.is64Bit()
        val eventSize = if (is64Bit) 24 else 16
        val buf = ByteArray(eventSize * 16)

        val grabbedCount = grabbedEventFds.size
        val allEventFds = grabbedEventFds + observedEventFds
        val activeObserved = BooleanArray(observedEventFds.size) { true }
        val forwardedGrabbedKeys = mutableSetOf<Int>()

        val pollFds = Array(allEventFds.size + 1) { idx ->
            StructPollfd().apply {
                fd = if (idx < allEventFds.size) allEventFds[idx] else wakeRead
                events = OsConstants.POLLIN.toShort()
            }
        }

        try {
            while (running.get()) {
                for (i in allEventFds.indices) {
                    pollFds[i].revents = 0
                    if (i >= grabbedCount && !activeObserved[i - grabbedCount]) {
                        pollFds[i].events = 0
                    }
                }
                pollFds.last().revents = 0

                val ready = try {
                    Os.poll(pollFds, -1)
                } catch (_: Exception) {
                    if (!running.get()) break
                    continue
                }
                if (ready <= 0 || !running.get()) break

                if ((pollFds.last().revents.toInt() and OsConstants.POLLIN) != 0) {
                    break
                }

                var deadGrabbedCount = 0
                for (i in allEventFds.indices) {
                    val isGrabbed = i < grabbedCount
                    val revents = pollFds[i].revents.toInt()
                    if ((revents and (OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL)) != 0) {
                        if (isGrabbed) {
                            deadGrabbedCount++
                        } else {
                            activeObserved[i - grabbedCount] = false
                        }
                        continue
                    }
                    if ((revents and OsConstants.POLLIN) == 0) continue

                    val bytesRead = try {
                        Os.read(allEventFds[i], buf, 0, buf.size)
                    } catch (_: Exception) {
                        continue
                    }
                    if (bytesRead < eventSize) continue

                    var offset = 0
                    while (offset + eventSize <= bytesRead) {
                        val ev = PowerKeyDeviceScanner.parseRawInputEvent(buf, offset, is64Bit)
                        offset += eventSize

                        if (ev.type != PowerKeyDeviceScanner.EV_KEY) continue
                        if (ev.value != 0 && ev.value != 1) continue // Ignore key repeats (2)

                        val isDown = ev.value == 1
                        val now = SystemClock.elapsedRealtime()

                        if (ev.code == PowerKeyDeviceScanner.KEY_POWER) {
                            if (!isGrabbed) continue // Never act on Power from non-grabbed observer fds.
                            val decision = chordState.onPowerKey(isDown, now, isDisplayBlanked())
                            applyDecision(decision)
                        } else if (PowerKeyDeviceScanner.isOtherPhysicalButton(ev.code)) {
                            val decision = chordState.onOtherKey(
                                code = ev.code,
                                isDown = isDown,
                                fromExternal = false,
                                nowMs = now,
                                isDisplayBlanked = isDisplayBlanked()
                            )
                            applyDecision(decision)

                            // Only forward non-Power volume keys that came from a GRABBED shared node (e.g. qpnp_pon).
                            if (isGrabbed && !decision.triggerVolumeWake) {
                                val androidKey = when (ev.code) {
                                    PowerKeyDeviceScanner.KEY_VOLUMEDOWN -> KeyEvent.KEYCODE_VOLUME_DOWN
                                    PowerKeyDeviceScanner.KEY_VOLUMEUP -> KeyEvent.KEYCODE_VOLUME_UP
                                    else -> null
                                }
                                if (androidKey != null) {
                                    if (isDown) {
                                        if (!decision.suppressGrabbedKeyForward) {
                                            forwardedGrabbedKeys.add(androidKey)
                                            onForwardKey(androidKey, true)
                                        }
                                    } else if (forwardedGrabbedKeys.remove(androidKey)) {
                                        onForwardKey(androidKey, false)
                                    }
                                }
                            }
                        }
                    }
                }
                if (deadGrabbedCount >= grabbedCount) {
                    statusDetail = "fd_closed"
                    break
                }
            }
        } finally {
            cancelAllTimers()
            chordState.reset()
            synchronized(lock) {
                isActive = false
                running.set(false)
                closeAllFdsLocked()
            }
        }
    }

    companion object {
        // Linux _IOW('E', 0x90, int): grabs exclusive ownership of evdev node until fd closes.
        private const val EVIOCGRAB: Int = 0x40044590

        private val inputManagerService: Any? by lazy {
            runCatching {
                val sm = Class.forName("android.os.ServiceManager")
                val binder = sm.getMethod("getService", String::class.java).invoke(null, "input")
                    ?: return@runCatching null
                val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
                stub.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
            }.getOrNull()
        }

        private val injectInputEventMethod by lazy {
            runCatching {
                inputManagerService?.javaClass?.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.java
                )
            }.getOrNull()
        }

        /**
         * Forwards non-Power hardware keys (e.g. Vol Down if shared on Qualcomm qpnp_pon)
         * via IInputManager so normal volume adjustments stay seamless while Power is grabbed.
         */
        fun injectKeyEvent(keyCode: Int, isDown: Boolean) {
            val now = SystemClock.uptimeMillis()
            val action = if (isDown) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
            val event = KeyEvent(now, now, action, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
            val svc = inputManagerService
            val method = injectInputEventMethod
            if (svc != null && method != null) {
                val ok = runCatching { method.invoke(svc, event, 0) as? Boolean ?: false }.getOrDefault(false)
                if (ok) return
            }
            if (!isDown) {
                Thread({
                    RedEyeShizukuService.runCommand(4096, "input", "keyevent", keyCode.toString())
                }, "redeye-keyfwd").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        /**
         * Injects a full down+up key press (e.g. KEYCODE_SYSRQ for native screenshots on Power+VolDown)
         * without blocking the caller or ever injecting bare KEYCODE_POWER.
         */
        fun injectKeyPress(keyCode: Int) {
            Thread({
                val now = SystemClock.uptimeMillis()
                val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
                val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
                val svc = inputManagerService
                val method = injectInputEventMethod
                if (svc != null && method != null) {
                    val downOk = runCatching { method.invoke(svc, down, 0) as? Boolean ?: false }.getOrDefault(false)
                    val upOk = if (downOk) {
                        runCatching { method.invoke(svc, up, 0) as? Boolean ?: false }.getOrDefault(false)
                    } else {
                        false
                    }
                    if (downOk && upOk) return@Thread
                }
                RedEyeShizukuService.runCommand(4096, "input", "keyevent", keyCode.toString())
            }, "redeye-keychord").apply {
                isDaemon = true
                start()
            }
        }

        /**
         * Calls Linux `ioctl(fd, EVIOCGRAB, nonNullPtr)` via Android's `Os.ioctlInt`.
         * Returns `null` on success, or a short error label on failure.
         */
        @SuppressLint("PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
        internal fun grabEvdev(fd: FileDescriptor): String? {
            val osClass = Os::class.java

            // Android 12+ (API 31+): Os.ioctlInt(FileDescriptor, int)
            val twoArg = runCatching {
                osClass.getMethod("ioctlInt", FileDescriptor::class.java, Int::class.java)
            }.getOrNull()
            if (twoArg != null) {
                return try {
                    twoArg.invoke(null, fd, EVIOCGRAB)
                    null
                } catch (e: Throwable) {
                    val cause = e.cause ?: e
                    cause.javaClass.simpleName + ":" + (cause.message ?: "ioctl_failed")
                }
            }

            // Android 9-11: Os.ioctlInt(FileDescriptor, int, Int32Ref)
            val int32RefClass = runCatching { Class.forName("android.system.Int32Ref") }.getOrNull()
            if (int32RefClass != null) {
                val threeArg = runCatching {
                    osClass.getMethod(
                        "ioctlInt",
                        FileDescriptor::class.java,
                        Int::class.java,
                        int32RefClass
                    )
                }.getOrNull()
                if (threeArg != null) {
                    return try {
                        val ref = int32RefClass.getConstructor(Int::class.java).newInstance(1)
                        threeArg.invoke(null, fd, EVIOCGRAB, ref)
                        null
                    } catch (e: Throwable) {
                        val cause = e.cause ?: e
                        cause.javaClass.simpleName + ":" + (cause.message ?: "ioctl_failed")
                    }
                }
            }

            // Android 7-8: Os.ioctlInt(FileDescriptor, int, MutableInt)
            val mutableIntClass = runCatching { Class.forName("android.util.MutableInt") }.getOrNull()
            if (mutableIntClass != null) {
                val threeArg = runCatching {
                    osClass.getMethod(
                        "ioctlInt",
                        FileDescriptor::class.java,
                        Int::class.java,
                        mutableIntClass
                    )
                }.getOrNull()
                if (threeArg != null) {
                    return try {
                        val ref = mutableIntClass.getConstructor(Int::class.java).newInstance(1)
                        threeArg.invoke(null, fd, EVIOCGRAB, ref)
                        null
                    } catch (e: Throwable) {
                        val cause = e.cause ?: e
                        cause.javaClass.simpleName + ":" + (cause.message ?: "ioctl_failed")
                    }
                }
            }

            return "ioctlInt_missing"
        }
    }
}
