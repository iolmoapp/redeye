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

/**
 * Grabs dedicated hardware Power-key evdev node(s) via Linux `EVIOCGRAB` inside Shizuku (UID 2000)
 * so Android / HyperOS PhoneWindowManager does not put the phone to sleep on short Power clicks.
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
    private val onForwardKey: (androidKeyCode: Int, isDown: Boolean) -> Unit
) {
    private val lock = Any()
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null
    private var wakePipeRead: FileDescriptor? = null
    private var wakePipeWrite: FileDescriptor? = null
    private var grabbedFds: MutableList<FileDescriptor> = mutableListOf()

    @Volatile
    var isActive: Boolean = false
        private set

    @Volatile
    var statusDetail: String = "inactive"
        private set

    private val longPressScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "redeye-pwr-longpress").apply { isDaemon = true }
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

        val opened = mutableListOf<FileDescriptor>()
        val grabbedPaths = mutableListOf<String>()
        var lastError = "grab_failed"

        for (target in targets) {
            try {
                val fd = Os.open(target.path, OsConstants.O_RDONLY, 0)
                val grabErr = grabEvdev(fd)
                if (grabErr == null) {
                    opened.add(fd)
                    grabbedPaths.add(target.path)
                } else {
                    lastError = "$grabErr:${target.path}"
                    runCatching { Os.close(fd) }
                }
            } catch (e: Exception) {
                lastError = "${e.javaClass.simpleName}:${target.path}"
            }
        }

        if (opened.isEmpty()) {
            statusDetail = lastError
            return false
        }

        val pipe = try {
            Os.pipe()
        } catch (_: Exception) {
            for (fd in opened) runCatching { Os.close(fd) }
            statusDetail = "pipe_failed"
            return false
        }

        synchronized(lock) {
            grabbedFds = opened
            wakePipeRead = pipe[0]
            wakePipeWrite = pipe[1]
            running.set(true)
            isActive = true
            statusDetail = "ok:${grabbedPaths.joinToString(",")}"

            val fdsSnapshot = opened.toList()
            val wakeReadSnapshot = pipe[0]
            val thread = Thread(
                { runEventLoop(fdsSnapshot, wakeReadSnapshot) },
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
        wakePipeRead?.let { runCatching { Os.close(it) } }
        wakePipeRead = null
    }

    private fun runEventLoop(eventFds: List<FileDescriptor>, wakeRead: FileDescriptor) {
        val is64Bit = Process.is64Bit()
        val eventSize = if (is64Bit) 24 else 16
        val buf = ByteArray(eventSize * 16)

        val pollFds = Array(eventFds.size + 1) { idx ->
            StructPollfd().apply {
                fd = if (idx < eventFds.size) eventFds[idx] else wakeRead
                events = OsConstants.POLLIN.toShort()
            }
        }

        var powerDown = false
        var wokeOnPowerDown = false
        var longPressTriggered = false
        var longPressTask: ScheduledFuture<*>? = null
        var lastToggleAtMs = 0L

        fun cancelLongPress() {
            longPressTask?.cancel(false)
            longPressTask = null
        }

        try {
            while (running.get()) {
                for (pfd in pollFds) pfd.revents = 0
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

                var deadFdCount = 0
                for (i in eventFds.indices) {
                    val revents = pollFds[i].revents.toInt()
                    if ((revents and (OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL)) != 0) {
                        deadFdCount++
                        continue
                    }
                    if ((revents and OsConstants.POLLIN) == 0) continue

                    val bytesRead = try {
                        Os.read(eventFds[i], buf, 0, buf.size)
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

                        when (ev.code) {
                            PowerKeyDeviceScanner.KEY_POWER -> {
                                if (isDown) {
                                    if (powerDown) continue
                                    powerDown = true
                                    longPressTriggered = false
                                    wokeOnPowerDown = false
                                    cancelLongPress()

                                    if (isDisplayBlanked()) {
                                        if (now - lastToggleAtMs >= TOGGLE_COOLDOWN_MS) {
                                            lastToggleAtMs = now
                                            wokeOnPowerDown = true
                                            onPowerWake()
                                        }
                                    }

                                    // Keep long-press Power menu / Assistant accessible while grabbed.
                                    longPressTask = longPressScheduler.schedule({
                                        if (running.get() && powerDown) {
                                            longPressTriggered = true
                                            runCatching { onLongPowerPress() }
                                        }
                                    }, LONG_PRESS_MS, TimeUnit.MILLISECONDS)
                                } else {
                                    powerDown = false
                                    cancelLongPress()
                                    if (!wokeOnPowerDown && !longPressTriggered && !isDisplayBlanked()) {
                                        if (now - lastToggleAtMs >= TOGGLE_COOLDOWN_MS) {
                                            lastToggleAtMs = now
                                            onShortPowerBlank()
                                        }
                                    }
                                    wokeOnPowerDown = false
                                    longPressTriggered = false
                                }
                            }
                            PowerKeyDeviceScanner.KEY_VOLUMEDOWN -> {
                                if (isDown && isDisplayBlanked() && now - lastToggleAtMs >= TOGGLE_COOLDOWN_MS) {
                                    lastToggleAtMs = now
                                    onVolumeWake()
                                } else {
                                    onForwardKey(KeyEvent.KEYCODE_VOLUME_DOWN, isDown)
                                }
                            }
                            PowerKeyDeviceScanner.KEY_VOLUMEUP -> {
                                if (isDown && isDisplayBlanked() && now - lastToggleAtMs >= TOGGLE_COOLDOWN_MS) {
                                    lastToggleAtMs = now
                                    onVolumeWake()
                                } else {
                                    onForwardKey(KeyEvent.KEYCODE_VOLUME_UP, isDown)
                                }
                            }
                        }
                    }
                }
                if (deadFdCount >= eventFds.size) {
                    statusDetail = "fd_closed"
                    break
                }
            }
        } finally {
            cancelLongPress()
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
        private const val LONG_PRESS_MS = 650L
        private const val TOGGLE_COOLDOWN_MS = 350L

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
