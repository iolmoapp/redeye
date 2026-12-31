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
    val scheduleHoldPassthroughSeq: Long? = null,
    val cancelHoldPassthrough: Boolean = false,
    val scheduleShortBlankSeq: Long? = null,
    val cancelPendingBlank: Boolean = false,
    val emitOsPowerDown: Boolean = false,
    val emitOsPowerUp: Boolean = false,
    val scheduleOsPowerUpDelayMs: Long? = null,
    val scheduleOsPowerUpSeq: Long? = null,
    val cancelDelayedOsPowerUp: Boolean = false,
    val emitOsPowerPulse: Boolean = false
)

/**
 * Deterministic state machine that remaps ONLY a standalone short Power press (when the display is
 * on) into Screen-Off Awake, while transparently forwarding every multi-button chord (e.g. native
 * Power + Volume Down screenshot, Power + Volume Up) and every Power long press (e.g. Tasker /
 * Button Mapper / Power menu) directly to Android via kernel `/dev/uinput`.
 */
internal class PowerKeyChordStateMachine(
    private val toggleCooldownMs: Long = TOGGLE_COOLDOWN_MS,
    private val holdPassthroughMs: Long = HOLD_PASSTHROUGH_MS,
    private val minOsLongPressHoldMs: Long = MIN_OS_LONG_PRESS_HOLD_MS,
    private val prePressChordGraceMs: Long = PRE_PRESS_CHORD_GRACE_MS,
    private val postReleaseChordGraceMs: Long = POST_RELEASE_CHORD_GRACE_MS,
    private val staleKeyTimeoutMs: Long = STALE_KEY_TIMEOUT_MS
) {
    private val lock = Any()
    private var powerDown = false
    private var powerUpAtMs = Long.MIN_VALUE / 4
    private var wokeOnPowerDown = false
    private var powerChorded = false
    private var powerForwardedToOs = false
    private var forwardedAsLongPress = false
    private var forwardedDownAtMs = Long.MIN_VALUE / 4
    private var osPowerKeyCurrentlyDown = false
    private var holdPassthroughSeq = 0L
    private var delayedOsUpSeq = 0L
    private var pendingBlankActive = false
    private var pendingBlankSeq = 0L
    private var lastToggleAtMs = Long.MIN_VALUE / 4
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
                wokeOnPowerDown = false
                powerChorded = false
                powerForwardedToOs = false
                forwardedAsLongPress = false

                val hadPendingBlank = pendingBlankActive
                pendingBlankActive = false

                // If a previous long-press release tail is still finishing, flush UP before a new press.
                val flushStaleUp = osPowerKeyCurrentlyDown
                if (flushStaleUp) {
                    osPowerKeyCurrentlyDown = false
                    delayedOsUpSeq += 1L
                }

                if (isDisplayBlanked) {
                    var wake = false
                    if (nowMs - lastToggleAtMs >= toggleCooldownMs) {
                        lastToggleAtMs = nowMs
                        wokeOnPowerDown = true
                        wake = true
                    }
                    val otherDown = hasOtherKeyDownLocked()
                    powerChorded = otherDown
                    val holdSeq = if (!otherDown) {
                        holdPassthroughSeq += 1L
                        holdPassthroughSeq
                    } else {
                        null
                    }
                    return PowerChordDecision(
                        triggerPowerWake = wake,
                        scheduleHoldPassthroughSeq = holdSeq,
                        cancelHoldPassthrough = true,
                        cancelPendingBlank = hadPendingBlank,
                        emitOsPowerUp = flushStaleUp,
                        cancelDelayedOsPowerUp = flushStaleUp
                    )
                }

                val otherDown = hasOtherKeyDownLocked()
                if (otherDown) {
                    // Another hardware button is already held: forward KEY_POWER immediately for native combos.
                    powerChorded = true
                    powerForwardedToOs = true
                    forwardedAsLongPress = false
                    forwardedDownAtMs = nowMs
                    osPowerKeyCurrentlyDown = true
                    return PowerChordDecision(
                        cancelHoldPassthrough = true,
                        cancelPendingBlank = hadPendingBlank,
                        emitOsPowerUp = flushStaleUp,
                        cancelDelayedOsPowerUp = flushStaleUp,
                        emitOsPowerDown = true
                    )
                }

                // Suppress blanking if another key just released, while still allowing long-press passthrough.
                val recentOtherRelease = (nowMs - lastOtherKeyUpAtMs) <= prePressChordGraceMs
                if (recentOtherRelease) {
                    powerChorded = true
                }
                holdPassthroughSeq += 1L
                return PowerChordDecision(
                    scheduleHoldPassthroughSeq = holdPassthroughSeq,
                    cancelHoldPassthrough = true,
                    cancelPendingBlank = hadPendingBlank,
                    emitOsPowerUp = flushStaleUp,
                    cancelDelayedOsPowerUp = flushStaleUp
                )
            } else {
                if (!powerDown) return PowerChordDecision()
                powerDown = false
                powerUpAtMs = nowMs
                holdPassthroughSeq += 1L

                if (powerForwardedToOs) {
                    val wasLongPress = forwardedAsLongPress
                    val heldInOs = nowMs - forwardedDownAtMs
                    powerForwardedToOs = false
                    forwardedAsLongPress = false
                    powerChorded = false
                    wokeOnPowerDown = false

                    // Ensure OS sees at least Android's long-press threshold so an early release never sleeps the phone.
                    if (wasLongPress && heldInOs < minOsLongPressHoldMs) {
                        val remainingMs = minOsLongPressHoldMs - heldInOs
                        delayedOsUpSeq += 1L
                        return PowerChordDecision(
                            cancelHoldPassthrough = true,
                            scheduleOsPowerUpDelayMs = remainingMs,
                            scheduleOsPowerUpSeq = delayedOsUpSeq
                        )
                    }

                    osPowerKeyCurrentlyDown = false
                    return PowerChordDecision(
                        cancelHoldPassthrough = true,
                        emitOsPowerUp = true
                    )
                }

                val otherDown = hasOtherKeyDownLocked()
                val shouldScheduleBlank = !wokeOnPowerDown &&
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
                powerChorded = false

                return PowerChordDecision(
                    cancelHoldPassthrough = true,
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
                if (!powerForwardedToOs) {
                    // Power was held locally waiting to see if it's a short tap; another button arrived -> pass Power to OS now.
                    holdPassthroughSeq += 1L
                    powerForwardedToOs = true
                    forwardedAsLongPress = false
                    forwardedDownAtMs = nowMs
                    osPowerKeyCurrentlyDown = true
                    return PowerChordDecision(
                        cancelHoldPassthrough = true,
                        emitOsPowerDown = true
                    )
                }
                if (forwardedAsLongPress && (nowMs - forwardedDownAtMs) <= COMBO_WINDOW_MS) {
                    forwardedAsLongPress = false
                }
                return PowerChordDecision()
            }

            if (pendingBlankActive) {
                pendingBlankActive = false
                val withinGrace = (nowMs - powerUpAtMs) <= postReleaseChordGraceMs
                return PowerChordDecision(
                    cancelPendingBlank = true,
                    emitOsPowerPulse = withinGrace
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

    fun onHoldPassthroughTimerFired(seq: Long, nowMs: Long): PowerChordDecision =
        synchronized(lock) {
            pruneStaleKeysLocked(nowMs)
            if (seq != holdPassthroughSeq || !powerDown || powerForwardedToOs) {
                return PowerChordDecision()
            }
            powerForwardedToOs = true
            forwardedAsLongPress = true
            forwardedDownAtMs = nowMs
            osPowerKeyCurrentlyDown = true
            return PowerChordDecision(emitOsPowerDown = true)
        }

    fun onShortBlankTimerFired(seq: Long, nowMs: Long, isDisplayBlanked: Boolean): Boolean =
        synchronized(lock) {
            pruneStaleKeysLocked(nowMs)
            if (!pendingBlankActive || seq != pendingBlankSeq) return false
            pendingBlankActive = false
            if (powerDown || powerChorded || powerForwardedToOs || isDisplayBlanked || hasOtherKeyDownLocked()) {
                return false
            }
            if (nowMs - lastToggleAtMs < toggleCooldownMs) return false
            lastToggleAtMs = nowMs
            return true
        }

    fun onDelayedOsPowerUpTimerFired(seq: Long): Boolean = synchronized(lock) {
        if (seq != delayedOsUpSeq || !osPowerKeyCurrentlyDown) return false
        osPowerKeyCurrentlyDown = false
        return true
    }

    fun reset() = synchronized(lock) {
        powerDown = false
        wokeOnPowerDown = false
        powerChorded = false
        powerForwardedToOs = false
        forwardedAsLongPress = false
        osPowerKeyCurrentlyDown = false
        holdPassthroughSeq += 1L
        delayedOsUpSeq += 1L
        pendingBlankActive = false
        pendingBlankSeq += 1L
        pollOtherKeysDown.clear()
        externalOtherKeysDown.clear()
    }

    private fun pruneStaleKeysLocked(nowMs: Long) {
        pollOtherKeysDown.entries.removeAll { (_, downAt) -> (nowMs - downAt) > staleKeyTimeoutMs }
        externalOtherKeysDown.entries.removeAll { (_, downAt) -> (nowMs - downAt) > staleKeyTimeoutMs }
    }

    private fun hasOtherKeyDownLocked(): Boolean =
        pollOtherKeysDown.isNotEmpty() || externalOtherKeysDown.isNotEmpty()

    companion object {
        const val HOLD_PASSTHROUGH_MS = 260L
        const val MIN_OS_LONG_PRESS_HOLD_MS = 600L
        const val COMBO_WINDOW_MS = 140L
        const val TOGGLE_COOLDOWN_MS = 350L
        const val PRE_PRESS_CHORD_GRACE_MS = 80L
        const val POST_RELEASE_CHORD_GRACE_MS = 100L
        const val PULSE_DURATION_MS = 40L
        const val STALE_KEY_TIMEOUT_MS = 10_000L
    }
}

/**
 * Grabs dedicated hardware Power-key evdev node(s) via Linux `EVIOCGRAB` inside Shizuku (UID 2000)
 * so Android / HyperOS PhoneWindowManager does not put the phone to sleep on standalone short Power
 * clicks, while transparently forwarding Power chords and long presses via kernel `/dev/uinput`.
 *
 * Kernel safety guarantee: `EVIOCGRAB` is bound strictly to the open file descriptor; Linux
 * `evdev_release()` automatically releases the grab the instant `fd` closes or the process dies.
 */
internal class PowerKeyGrabber(
    private val isDisplayBlanked: () -> Boolean,
    private val onShortPowerBlank: () -> Unit,
    private val onPowerWake: () -> Unit,
    private val onVolumeWake: () -> Unit,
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
    private val uinputEmitter = UinputPowerEmitter(onForwardKey)
    private val timerLock = Any()
    private var holdPassthroughTask: ScheduledFuture<*>? = null
    private var shortBlankTask: ScheduledFuture<*>? = null
    private var delayedOsUpTask: ScheduledFuture<*>? = null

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

        // Start persistent kernel uinput passthrough before entering poll loop so forwarding is <1ms.
        uinputEmitter.start()

        chordState.reset()
        synchronized(lock) {
            grabbedFds = openedGrabbed
            observedFds = openedObserved
            wakePipeRead = pipe[0]
            wakePipeWrite = pipe[1]
            running.set(true)
            isActive = true
            val uinputTag = if (uinputEmitter.isUsingKernelUinput) "+uinput" else ""
            statusDetail = "ok:${grabbedPaths.joinToString(",")}$uinputTag"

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

        uinputEmitter.stop()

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
            holdPassthroughTask?.cancel(false)
            holdPassthroughTask = null
            shortBlankTask?.cancel(false)
            shortBlankTask = null
            delayedOsUpTask?.cancel(false)
            delayedOsUpTask = null
        }
    }

    private fun applyDecision(decision: PowerChordDecision) {
        if (decision.cancelHoldPassthrough) {
            synchronized(timerLock) {
                holdPassthroughTask?.cancel(false)
                holdPassthroughTask = null
            }
        }
        if (decision.cancelPendingBlank) {
            synchronized(timerLock) {
                shortBlankTask?.cancel(false)
                shortBlankTask = null
            }
        }
        if (decision.cancelDelayedOsPowerUp) {
            synchronized(timerLock) {
                delayedOsUpTask?.cancel(false)
                delayedOsUpTask = null
            }
        }
        // Always flush any pending UP before emitting a new DOWN.
        if (decision.emitOsPowerUp) {
            uinputEmitter.emitPowerKey(isDown = false)
        }
        if (decision.emitOsPowerDown) {
            uinputEmitter.emitPowerKey(isDown = true)
        }
        if (decision.emitOsPowerPulse) {
            uinputEmitter.emitPowerKey(isDown = true)
            timerScheduler.schedule({
                uinputEmitter.emitPowerKey(isDown = false)
            }, PowerKeyChordStateMachine.PULSE_DURATION_MS, TimeUnit.MILLISECONDS)
        }
        if (decision.triggerPowerWake) {
            runCatching { onPowerWake() }
        }
        if (decision.triggerVolumeWake) {
            runCatching { onVolumeWake() }
        }

        val holdSeq = decision.scheduleHoldPassthroughSeq
        if (holdSeq != null) {
            synchronized(timerLock) {
                holdPassthroughTask?.cancel(false)
                holdPassthroughTask = timerScheduler.schedule({
                    if (running.get()) {
                        val timerDecision = chordState.onHoldPassthroughTimerFired(
                            holdSeq,
                            SystemClock.elapsedRealtime()
                        )
                        applyDecision(timerDecision)
                    }
                }, PowerKeyChordStateMachine.HOLD_PASSTHROUGH_MS, TimeUnit.MILLISECONDS)
            }
        }

        val blankSeq = decision.scheduleShortBlankSeq
        if (blankSeq != null) {
            synchronized(timerLock) {
                shortBlankTask?.cancel(false)
                shortBlankTask = timerScheduler.schedule({
                    if (running.get() &&
                        chordState.onShortBlankTimerFired(blankSeq, SystemClock.elapsedRealtime(), isDisplayBlanked())
                    ) {
                        runCatching { onShortPowerBlank() }
                    }
                }, PowerKeyChordStateMachine.POST_RELEASE_CHORD_GRACE_MS, TimeUnit.MILLISECONDS)
            }
        }

        val upDelayMs = decision.scheduleOsPowerUpDelayMs
        val upSeq = decision.scheduleOsPowerUpSeq
        if (upDelayMs != null && upSeq != null) {
            synchronized(timerLock) {
                delayedOsUpTask?.cancel(false)
                delayedOsUpTask = timerScheduler.schedule({
                    if (chordState.onDelayedOsPowerUpTimerFired(upSeq)) {
                        uinputEmitter.emitPowerKey(isDown = false)
                    }
                }, upDelayMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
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

                            // Forward non-Power volume keys that came from a GRABBED shared node (e.g. qpnp_pon).
                            if (isGrabbed && !decision.triggerVolumeWake) {
                                val androidKey = when (ev.code) {
                                    PowerKeyDeviceScanner.KEY_VOLUMEDOWN -> KeyEvent.KEYCODE_VOLUME_DOWN
                                    PowerKeyDeviceScanner.KEY_VOLUMEUP -> KeyEvent.KEYCODE_VOLUME_UP
                                    else -> null
                                }
                                if (androidKey != null) {
                                    if (isDown) {
                                        forwardedGrabbedKeys.add(androidKey)
                                        onForwardKey(androidKey, true)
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
            uinputEmitter.stop()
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
         * Fallback key injector (used for shared grabbed qpnp_pon volume keys or Android 7-10
         * devices without `/system/bin/uinput`).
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
