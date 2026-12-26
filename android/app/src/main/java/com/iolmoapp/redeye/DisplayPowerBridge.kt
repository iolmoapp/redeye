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
        findStaticMethod(surfaceControlClass, "setDisplayPowerMode", IBinder::class.java, Int::class.java)
    }

    private val scGetPhysicalDisplayIdsMethod: Method? by lazy {
        findStaticMethod(surfaceControlClass, "getPhysicalDisplayIds")
    }

    private val scGetPhysicalDisplayTokenMethod: Method? by lazy {
        findStaticMethod(surfaceControlClass, "getPhysicalDisplayToken", Long::class.java)
    }

    private val scGetInternalDisplayTokenMethod: Method? by lazy {
        findStaticMethod(surfaceControlClass, "getInternalDisplayToken")
    }

    private val scGetBuiltInDisplayMethod: Method? by lazy {
        findStaticMethod(surfaceControlClass, "getBuiltInDisplay", Int::class.java)
    }

    // Android 14-17 moved getPhysicalDisplayIds/Token into com.android.server.display.DisplayControl
    private val displayControlClass: Class<*>? by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return@lazy null
        val candidates = buildList {
            runCatching { Os.getenv("SYSTEMSERVERCLASSPATH") }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { add(it) }
            add("/system/framework/services.jar")
        }.distinct()

        for (classpath in candidates) {
            val loaded = runCatching {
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
            if (loaded != null) return@lazy loaded
        }
        null
    }

    private val dcGetPhysicalDisplayIdsMethod: Method? by lazy {
        findStaticMethod(displayControlClass, "getPhysicalDisplayIds")
    }

    private val dcGetPhysicalDisplayTokenMethod: Method? by lazy {
        findStaticMethod(displayControlClass, "getPhysicalDisplayToken", Long::class.java)
    }

    fun isSupported(): Boolean {
        if (setDisplayPowerModeMethod == null) return false
        return resolveDisplayTokens().isNotEmpty()
    }

    fun getPrimaryPhysicalDisplayId(): Long? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val scIds = runCatching { scGetPhysicalDisplayIdsMethod?.invoke(null) as? LongArray }.getOrNull()
        if (scIds != null && scIds.isNotEmpty()) return scIds[0]
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val dcIds = runCatching { dcGetPhysicalDisplayIdsMethod?.invoke(null) as? LongArray }.getOrNull()
            if (dcIds != null && dcIds.isNotEmpty()) return dcIds[0]
        }
        return null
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Try SurfaceControl first (Android 10-13 + OEM forks), then DisplayControl (Android 14-17).
            val scTokens = resolveTokensFrom(scGetPhysicalDisplayIdsMethod, scGetPhysicalDisplayTokenMethod)
            if (scTokens.isNotEmpty()) return scTokens

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val dcTokens = resolveTokensFrom(dcGetPhysicalDisplayIdsMethod, dcGetPhysicalDisplayTokenMethod)
                if (dcTokens.isNotEmpty()) return dcTokens
            }

            // Fallback for OEM builds retaining getInternalDisplayToken()
            val internal = runCatching { scGetInternalDisplayTokenMethod?.invoke(null) as? IBinder }.getOrNull()
            if (internal != null) return listOf(internal)
        } else {
            val builtIn = runCatching { scGetBuiltInDisplayMethod?.invoke(null, 0) as? IBinder }.getOrNull()
            if (builtIn != null) return listOf(builtIn)
        }

        return emptyList()
    }

    private fun resolveTokensFrom(idsMethod: Method?, tokenMethod: Method?): List<IBinder> {
        if (idsMethod == null || tokenMethod == null) return emptyList()
        val ids = runCatching { idsMethod.invoke(null) as? LongArray }.getOrNull() ?: return emptyList()
        val tokens = mutableListOf<IBinder>()
        for (id in ids) {
            val token = runCatching { tokenMethod.invoke(null, id) as? IBinder }.getOrNull()
            if (token != null) tokens.add(token)
        }
        return tokens
    }

    private fun findStaticMethod(cls: Class<*>?, name: String, vararg params: Class<*>): Method? {
        if (cls == null) return null
        return runCatching { cls.getMethod(name, *params) }.getOrNull()
            ?: runCatching {
                cls.getDeclaredMethod(name, *params).apply { isAccessible = true }
            }.getOrNull()
    }
}
