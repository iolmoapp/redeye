package com.iolmoapp.redeye

import android.annotation.SuppressLint
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.WorkSource
import java.lang.reflect.Method

/**
 * Reflection bridge for android.os.IPowerManager inside Shizuku (UID 2000 shell / UID 0 root).
 *
 * Holding wake locks and sending userActivity pings from the shell/system domain bypasses
 * aggressive OEM background managers (e.g. HyperOS 4 PowerKeeper/Millet) that revoke or freeze
 * third-party app wake locks, while Binder death automatically releases every lock if this
 * process ever exits.
 */
@SuppressLint("PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal object ShizukuPowerBridge {
    private const val PARTIAL_WAKE_LOCK = PowerManager.PARTIAL_WAKE_LOCK
    @Suppress("DEPRECATION")
    private const val SCREEN_BRIGHT_WAKE_LOCK = PowerManager.SCREEN_BRIGHT_WAKE_LOCK
    private const val DEFAULT_DISPLAY = 0
    private const val USER_ACTIVITY_EVENT_OTHER = 0
    private const val USER_ACTIVITY_FLAG_NO_CHANGE_LIGHTS = 1

    private val lock = Any()
    private val cpuToken = Binder()
    private val screenToken = Binder()
    private var cpuHeld = false
    private var screenHeld = false

    private val powerService: Any? by lazy {
        runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "power")
                ?: return@runCatching null
            val stub = Class.forName("android.os.IPowerManager\$Stub")
            stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }.getOrNull()
    }

    private val acquireWakeLockMethod: Method? by lazy {
        val methods = powerService?.javaClass?.methods ?: return@lazy null
        // Match acquireWakeLock across Android 7-17 (6, 7, or 8 params).
        methods.firstOrNull { m ->
            m.name == "acquireWakeLock" &&
                m.parameterTypes.size >= 6 &&
                IBinder::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                m.parameterTypes[2] == String::class.java &&
                m.parameterTypes[3] == String::class.java
        }
    }

    private val releaseWakeLockMethod: Method? by lazy {
        runCatching {
            powerService?.javaClass?.getMethod(
                "releaseWakeLock",
                IBinder::class.java,
                Int::class.javaPrimitiveType
            )
        }.getOrNull()
    }

    private val userActivity4ArgMethod: Method? by lazy {
        runCatching {
            powerService?.javaClass?.getMethod(
                "userActivity",
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
        }.getOrNull()
    }

    private val userActivity3ArgMethod: Method? by lazy {
        runCatching {
            powerService?.javaClass?.getMethod(
                "userActivity",
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
        }.getOrNull()
    }

    private fun attributionPackage(): String =
        if (Process.myUid() == Process.ROOT_UID) "android" else "com.android.shell"

    fun acquireCpuWakeLock(): Boolean = synchronized(lock) {
        if (cpuHeld) return true
        val ok = invokeAcquire(cpuToken, PARTIAL_WAKE_LOCK, "RedEye:ShellCpuAwake")
        if (ok) cpuHeld = true
        ok
    }

    fun releaseCpuWakeLock() = synchronized(lock) {
        if (!cpuHeld) return
        invokeRelease(cpuToken)
        cpuHeld = false
    }

    fun acquireScreenWakeLock(): Boolean = synchronized(lock) {
        if (screenHeld) return true
        val ok = invokeAcquire(screenToken, SCREEN_BRIGHT_WAKE_LOCK, "RedEye:ShellScreenAwake")
        if (ok) screenHeld = true
        ok
    }

    fun releaseScreenWakeLock() = synchronized(lock) {
        if (!screenHeld) return
        invokeRelease(screenToken)
        screenHeld = false
    }

    fun releaseAll() = synchronized(lock) {
        if (screenHeld) {
            invokeRelease(screenToken)
            screenHeld = false
        }
        if (cpuHeld) {
            invokeRelease(cpuToken)
            cpuHeld = false
        }
    }

    fun pingUserActivity(noChangeLights: Boolean): Boolean {
        val svc = powerService ?: return false
        val now = SystemClock.uptimeMillis()
        val flags = if (noChangeLights) USER_ACTIVITY_FLAG_NO_CHANGE_LIGHTS else 0

        userActivity4ArgMethod?.let { m ->
            val ok = runCatching {
                m.invoke(svc, DEFAULT_DISPLAY, now, USER_ACTIVITY_EVENT_OTHER, flags)
                true
            }.getOrDefault(false)
            if (ok) return true
        }

        userActivity3ArgMethod?.let { m ->
            return runCatching {
                m.invoke(svc, now, USER_ACTIVITY_EVENT_OTHER, flags)
                true
            }.getOrDefault(false)
        }

        return false
    }

    private fun invokeAcquire(token: IBinder, flags: Int, tag: String): Boolean {
        val svc = powerService ?: return false
        val method = acquireWakeLockMethod ?: return false
        val pkg = attributionPackage()
        val paramTypes = method.parameterTypes
        val args = Array<Any?>(paramTypes.size) { idx ->
            when (idx) {
                0 -> token
                1 -> flags
                2 -> tag
                3 -> pkg
                4 -> null as WorkSource?
                5 -> null as String?
                6 -> if (paramTypes[6] == Int::class.javaPrimitiveType) DEFAULT_DISPLAY else defaultForType(paramTypes[6])
                else -> defaultForType(paramTypes[idx])
            }
        }
        return runCatching {
            method.invoke(svc, *args)
            true
        }.getOrDefault(false)
    }

    private fun defaultForType(type: Class<*>): Any? = when (type) {
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Boolean::class.javaPrimitiveType -> false
        else -> null
    }

    private fun invokeRelease(token: IBinder) {
        val svc = powerService ?: return
        val method = releaseWakeLockMethod ?: return
        runCatching { method.invoke(svc, token, 0) }
    }
}
