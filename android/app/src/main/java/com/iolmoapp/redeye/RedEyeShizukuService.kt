package com.iolmoapp.redeye

import android.content.Context
import android.os.Process
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running under ADB (UID 2000) or Root (UID 0).
 * Disables Android Doze / Device Idle while RedEye is active and restores it on turn-off.
 */
class RedEyeShizukuService : IRedEyeShizukuService.Stub {

    constructor() : super()

    // Shizuku v13+ looks up the Context constructor first when starting UserService.
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    override fun destroy() {
        exitProcess(0)
    }

    override fun exit() {
        destroy()
    }

    override fun getUid(): Int = Process.myUid()

    override fun whitelistPackage(packageName: String?): Boolean {
        val pkg = sanitizePackageName(packageName) ?: return false
        val wl = runCommand("dumpsys", "deviceidle", "whitelist", "+$pkg")
        // Best-effort standby bucket & appops allowlist for aggressive OEM skins (e.g. HyperOS)
        runCommand("am", "set-standby-bucket", pkg, "active")
        runCommand("cmd", "appops", "set", pkg, "RUN_IN_BACKGROUND", "allow")
        runCommand("cmd", "appops", "set", pkg, "RUN_ANY_IN_BACKGROUND", "allow")
        runCommand("cmd", "appops", "set", pkg, "WAKE_LOCK", "allow")
        return wl.ok && !wl.hasPermissionDenial
    }

    override fun disableDoze(packageName: String?): Boolean {
        sanitizePackageName(packageName)?.let { whitelistPackage(it) }
        val res = runCommand("dumpsys", "deviceidle", "disable")
        if (!res.ok || res.hasPermissionDenial) return false
        return isDozeDisabled() || !res.output.contains("Unknown command", ignoreCase = true)
    }

    override fun enableDoze(): Boolean {
        val res = runCommand("dumpsys", "deviceidle", "enable")
        return res.ok && !res.hasPermissionDenial
    }

    override fun isDozeDisabled(): Boolean {
        val res = runCommand("dumpsys", "deviceidle", "enabled")
        if (!res.ok || res.hasPermissionDenial) return false
        val trimmed = res.output.trim()
        return trimmed == "0" || trimmed.equals("false", ignoreCase = true)
    }

    internal data class CommandResult(val exitCode: Int, val output: String) {
        val ok: Boolean get() = exitCode == 0
        val hasPermissionDenial: Boolean
            get() = output.contains("Permission Denial", ignoreCase = true)
    }

    internal companion object {
        private val PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

        fun sanitizePackageName(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            return raw.takeIf { PACKAGE_REGEX.matches(it) }
        }

        fun runCommand(vararg args: String): CommandResult {
            return try {
                val process = ProcessBuilder(*args)
                    .redirectErrorStream(true)
                    .start()
                val outBuf = StringBuilder()
                val readerThread = Thread {
                    runCatching {
                        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                            var line = reader.readLine()
                            while (line != null && outBuf.length < 4096) {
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
