package com.iolmoapp.redeye

import android.view.KeyEvent
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Persistent kernel `/dev/uinput` passthrough emitter backed by Android's built-in `/system/bin/uinput`
 * CLI (runs under Shizuku UID 2000 / group `uhid`). Injects real `EV_KEY KEY_POWER` kernel events into
 * Android's `EventHub`/`InputReader` so chords (Power + VolDown native screenshot animation, Power + VolUp)
 * and long presses (Tasker / Button Mapper / Power menu) behave identically to physical `pmic_pwrkey`.
 */
internal class UinputPowerEmitter(
    private val fallbackInject: (androidKeyCode: Int, isDown: Boolean) -> Unit = PowerKeyGrabber::injectKeyEvent
) {
    private val lock = Any()
    private var process: java.lang.Process? = null
    private var stdin: OutputStream? = null
    private var powerDownInOs = false

    val isUsingKernelUinput: Boolean
        get() = synchronized(lock) { process?.isAlive == true && stdin != null }

    fun start(): Boolean = synchronized(lock) {
        if (process?.isAlive == true && stdin != null) return true
        stopInternal(releaseKeyFirst = false)

        val bin = resolveUinputBinary() ?: return false
        return try {
            val proc = ProcessBuilder(bin, "-")
                .redirectErrorStream(true)
                .start()
            // Drain stdout/stderr asynchronously so pipe buffers never stall command writes.
            Thread({
                runCatching {
                    proc.inputStream.use { input ->
                        val sink = ByteArray(1024)
                        while (input.read(sink) >= 0) {
                            // discard
                        }
                    }
                }
            }, "redeye-uinput-out").apply {
                isDaemon = true
                start()
            }

            val out = BufferedOutputStream(proc.outputStream, 1024)
            out.write(REGISTER_COMMAND.toByteArray(StandardCharsets.UTF_8))
            out.flush()
            process = proc
            stdin = out
            powerDownInOs = false
            true
        } catch (_: Exception) {
            stopInternal(releaseKeyFirst = false)
            false
        }
    }

    fun emitPowerKey(isDown: Boolean) {
        val useFallback: Boolean
        synchronized(lock) {
            if (isDown && powerDownInOs) return
            if (!isDown && !powerDownInOs) return

            val proc = process
            val out = stdin
            if (proc != null && proc.isAlive && out != null) {
                val cmd = if (isDown) INJECT_POWER_DOWN else INJECT_POWER_UP
                val wrote = runCatching {
                    out.write(cmd.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    true
                }.getOrDefault(false)
                if (wrote) {
                    powerDownInOs = isDown
                    return
                }
                stopInternal(releaseKeyFirst = false)
            }
            powerDownInOs = isDown
            useFallback = true
        }
        if (useFallback) {
            fallbackInject(KeyEvent.KEYCODE_POWER, isDown)
        }
    }

    fun stop() {
        synchronized(lock) {
            stopInternal(releaseKeyFirst = true)
        }
    }

    private fun stopInternal(releaseKeyFirst: Boolean) {
        val proc = process
        val out = stdin
        if (releaseKeyFirst && powerDownInOs) {
            if (proc != null && proc.isAlive && out != null) {
                runCatching {
                    out.write(INJECT_POWER_UP.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
            } else {
                runCatching { fallbackInject(KeyEvent.KEYCODE_POWER, false) }
            }
        }
        powerDownInOs = false
        stdin = null
        process = null

        runCatching { out?.close() }
        if (proc != null) {
            runCatching {
                if (!proc.waitFor(250, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }
    }

    companion object {
        const val DEVICE_NAME = "redeye_pwr_passthrough"

        // type 100 = UI_SET_EVBIT (1 = EV_KEY), type 101 = UI_SET_KEYBIT (116 = KEY_POWER)
        internal const val REGISTER_COMMAND =
            """{"id":1,"type":"uinput","command":"register","name":"$DEVICE_NAME","vid":1,"pid":1,"bus":"virtual","configuration":[{"type":100,"data":[1]},{"type":101,"data":[116]}]}""" + "\n"
        internal const val INJECT_POWER_DOWN =
            """{"id":1,"type":"uinput","command":"inject","events":[1,116,1,0,0,0]}""" + "\n"
        internal const val INJECT_POWER_UP =
            """{"id":1,"type":"uinput","command":"inject","events":[1,116,0,0,0,0]}""" + "\n"

        private fun resolveUinputBinary(): String? {
            if (File("/system/bin/uinput").canExecute()) return "/system/bin/uinput"
            return null
        }
    }
}
