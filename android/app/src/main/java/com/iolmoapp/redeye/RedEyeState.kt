package com.iolmoapp.redeye

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

object RedEyeState {
    private const val PREFS_NAME = "redeye_prefs"
    private const val KEY_TILE_ADDED = "tile_added"
    private const val KEY_TILE_AUTO_PROMPTED = "tile_auto_prompted"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    private const val KEY_AWAKE_DESIRED = "awake_desired"

    private val awakeFlag = AtomicBoolean(false)
    private val shizukuDozeDisabledFlag = AtomicBoolean(false)
    private val displayBlankedFlag = AtomicBoolean(false)
    private val powerKeyGrabbedFlag = AtomicBoolean(false)
    private val keepScreenOnFlag = AtomicBoolean(false)
    private val keepScreenOnLoaded = AtomicBoolean(false)

    private val listeners = CopyOnWriteArraySet<(Boolean) -> Unit>()
    private val shizukuListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()
    private val displayBlankListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()
    private val keepScreenOnListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    val isAwake: Boolean
        get() = awakeFlag.get()

    val isShizukuDozeDisabled: Boolean
        get() = shizukuDozeDisabledFlag.get()

    val isDisplayBlanked: Boolean
        get() = displayBlankedFlag.get()

    val isPowerKeyGrabbed: Boolean
        get() = powerKeyGrabbedFlag.get()

    fun isKeepScreenOn(context: Context): Boolean {
        if (!keepScreenOnLoaded.get()) {
            val saved = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_KEEP_SCREEN_ON, false)
            keepScreenOnFlag.set(saved)
            keepScreenOnLoaded.set(true)
        }
        return keepScreenOnFlag.get()
    }

    fun setKeepScreenOn(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_KEEP_SCREEN_ON, enabled)
            .apply()
        keepScreenOnLoaded.set(true)
        val changed = keepScreenOnFlag.getAndSet(enabled) != enabled
        if (changed) {
            dispatchOnMain {
                for (listener in keepScreenOnListeners) {
                    listener(enabled)
                }
            }
            requestTileSync(context)
        }
    }

    fun setAwake(context: Context, awake: Boolean) {
        val changed = awakeFlag.getAndSet(awake) != awake
        if (changed) {
            dispatchOnMain {
                for (listener in listeners) {
                    listener(awake)
                }
            }
        }
        requestTileSync(context)
    }

    fun setShizukuDozeDisabled(context: Context, disabled: Boolean) {
        val changed = shizukuDozeDisabledFlag.getAndSet(disabled) != disabled
        if (changed) {
            dispatchOnMain {
                for (listener in shizukuListeners) {
                    listener(disabled)
                }
            }
            requestTileSync(context)
        }
    }

    fun setDisplayBlanked(context: Context, blanked: Boolean) {
        val changed = displayBlankedFlag.getAndSet(blanked) != blanked
        if (changed) {
            dispatchOnMain {
                for (listener in displayBlankListeners) {
                    listener(blanked)
                }
            }
            requestTileSync(context)
        }
    }

    fun setPowerKeyGrabbed(context: Context, grabbed: Boolean) {
        val changed = powerKeyGrabbedFlag.getAndSet(grabbed) != grabbed
        if (changed) {
            dispatchOnMain {
                for (listener in shizukuListeners) {
                    listener(shizukuDozeDisabledFlag.get())
                }
            }
            requestTileSync(context)
        }
    }

    fun addListener(listener: (Boolean) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (Boolean) -> Unit) {
        listeners.remove(listener)
    }

    fun addShizukuListener(listener: (Boolean) -> Unit) {
        shizukuListeners.add(listener)
    }

    fun removeShizukuListener(listener: (Boolean) -> Unit) {
        shizukuListeners.remove(listener)
    }

    fun addDisplayBlankListener(listener: (Boolean) -> Unit) {
        displayBlankListeners.add(listener)
    }

    fun removeDisplayBlankListener(listener: (Boolean) -> Unit) {
        displayBlankListeners.remove(listener)
    }

    fun addKeepScreenOnListener(listener: (Boolean) -> Unit) {
        keepScreenOnListeners.add(listener)
    }

    fun removeKeepScreenOnListener(listener: (Boolean) -> Unit) {
        keepScreenOnListeners.remove(listener)
    }

    fun isAwakeDesired(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AWAKE_DESIRED, false)

    fun setAwakeDesired(context: Context, desired: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AWAKE_DESIRED, desired)
            .apply()
    }

    fun isTileAdded(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TILE_ADDED, false)

    fun setTileAdded(context: Context, added: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TILE_ADDED, added)
            .apply()
    }

    fun wasTileAutoPrompted(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TILE_AUTO_PROMPTED, false)

    fun setTileAutoPrompted(context: Context, prompted: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TILE_AUTO_PROMPTED, prompted)
            .apply()
    }

    fun requestTileSync(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            TileService.requestListeningState(
                appCtx,
                ComponentName(appCtx, RedEyeTileService::class.java)
            )
        }
        runCatching {
            RedEyeAppWidgetProvider.updateAllWidgets(appCtx)
        }
    }

    private fun dispatchOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    internal fun resetForTest() {
        awakeFlag.set(false)
        shizukuDozeDisabledFlag.set(false)
        displayBlankedFlag.set(false)
        powerKeyGrabbedFlag.set(false)
        keepScreenOnFlag.set(false)
        keepScreenOnLoaded.set(false)
        listeners.clear()
        shizukuListeners.clear()
        displayBlankListeners.clear()
        keepScreenOnListeners.clear()
    }
}
