package com.iolmoapp.redeye

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder
import android.system.Os
import java.lang.reflect.Method

/**
 * Reflection bridge for SurfaceControl / DisplayControl display power toggling inside
 * Shizuku's privileged UserService (ADB UID 2000 or Root UID 0).
 *
 * Cuts hardware panel power & HWC display scanout (POWER_MODE_OFF) without calling
 * PowerManager.goToSleep(), so foreground apps stay resumed and recording/active.
 */
@SuppressLint("PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal object DisplayPowerBridge {
    const val POWER_MODE_OFF = 0
    const val POWER_MODE_NORMAL = 2

    private val surfaceControlClass: Class<*>? by lazy {
        runCatching { Class.forName("android.view.SurfaceControl") }.getOrNull()
    }

    private val setDisplayPowerModeMethod: Method? by lazy {
        runCatching {
            surfaceControlClass?.getMethod(
                "setDisplayPowerMode",
                IBinder::class.java,
                Int::class.java
            )
        }.getOrNull()
    }

    private val scGetPhysicalDisplayIdsMethod: Method? by lazy {
        runCatching { surfaceControlClass?.getMethod("getPhysicalDisplayIds") }.getOrNull()
    }

    private val scGetPhysicalDisplayTokenMethod: Method? by lazy {
        runCatching {
            surfaceControlClass?.getMethod("getPhysicalDisplayToken", Long::class.java)
        }.getOrNull()
    }

    private val scGetInternalDisplayTokenMethod: Method? by lazy {
        runCatching { surfaceControlClass?.getMethod("getInternalDisplayToken") }.getOrNull()
    }

    private val scGetBuiltInDisplayMethod: Method? by lazy {
        runCatching {
            surfaceControlClass?.getMethod("getBuiltInDisplay", Int::class.java)
        }.getOrNull()
    }

    // Android 14+ moved getPhysicalDisplayIds/Token into com.android.server.display.DisplayControl
    private val displayControlClass: Class<*>? by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return@lazy null
        runCatching {
            val factoryClass = Class.forName("com.android.internal.os.ClassLoaderFactory")
            val createClassLoader = factoryClass.getDeclaredMethod(
                "createClassLoader",
                String::class.java,
                String::class.java,
                String::class.java,
                ClassLoader::class.java,
                Int::class.java,
                Boolean::class.java,
                String::class.java
            )
            val classpath = runCatching { Os.getenv("SYSTEMSERVERCLASSPATH") }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: "/system/framework/services.jar"
            val cl = createClassLoader.invoke(
                null,
                classpath,
                null,
                null,
                ClassLoader.getSystemClassLoader(),
                0,
                true,
                null
            ) as ClassLoader

            cl.loadClass("com.android.server.display.DisplayControl").also { cls ->
                val loadLibrary0 = Runtime::class.java.getDeclaredMethod(
                    "loadLibrary0",
                    Class::class.java,
                    String::class.java
                )
                loadLibrary0.isAccessible = true
                loadLibrary0.invoke(Runtime.getRuntime(), cls, "android_servers")
            }
        }.getOrNull()
    }

    private val dcGetPhysicalDisplayIdsMethod: Method? by lazy {
        runCatching { displayControlClass?.getMethod("getPhysicalDisplayIds") }.getOrNull()
    }

    private val dcGetPhysicalDisplayTokenMethod: Method? by lazy {
        runCatching {
            displayControlClass?.getMethod("getPhysicalDisplayToken", Long::class.java)
        }.getOrNull()
    }

    fun isSupported(): Boolean {
        if (setDisplayPowerModeMethod == null) return false
        return resolveDisplayTokens().isNotEmpty()
    }

    fun setDisplayPower(on: Boolean): Boolean {
        val setter = setDisplayPowerModeMethod ?: return false
        val tokens = resolveDisplayTokens()
        if (tokens.isEmpty()) return false

        val mode = if (on) POWER_MODE_NORMAL else POWER_MODE_OFF
        var appliedAny = false
        for (token in tokens) {
            val ok = runCatching {
                setter.invoke(null, token, mode)
                true
            }.getOrDefault(false)
            if (ok) appliedAny = true
        }
        return appliedAny
    }

    private fun resolveDisplayTokens(): List<IBinder> {
        val tokens = mutableListOf<IBinder>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val useDisplayControl =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    scGetPhysicalDisplayIdsMethod == null

            val idsMethod = if (useDisplayControl) dcGetPhysicalDisplayIdsMethod else scGetPhysicalDisplayIdsMethod
            val tokenMethod = if (useDisplayControl) dcGetPhysicalDisplayTokenMethod else scGetPhysicalDisplayTokenMethod

            val ids = runCatching { idsMethod?.invoke(null) as? LongArray }.getOrNull()
            if (ids != null && tokenMethod != null) {
                for (id in ids) {
                    val token = runCatching { tokenMethod.invoke(null, id) as? IBinder }.getOrNull()
                    if (token != null) tokens.add(token)
                }
            }
            if (tokens.isNotEmpty()) return tokens

            // Fallback for Android 10-13 or OEM builds retaining getInternalDisplayToken()
            val internal = runCatching { scGetInternalDisplayTokenMethod?.invoke(null) as? IBinder }.getOrNull()
            if (internal != null) return listOf(internal)
        } else {
            val builtIn = runCatching { scGetBuiltInDisplayMethod?.invoke(null, 0) as? IBinder }.getOrNull()
            if (builtIn != null) return listOf(builtIn)
        }

        return tokens
    }
}
