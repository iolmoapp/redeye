package com.iolmoapp.redeye

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class ShizukuStatus {
    NOT_INSTALLED,
    NOT_RUNNING,
    UNSUPPORTED_VERSION,
    PERMISSION_REQUIRED,
    PERMISSION_DENIED,
    GRANTED
}

internal interface ShizukuBackend {
    fun pingBinder(): Boolean
    fun isPreV11(): Boolean
    fun getVersion(): Int
    fun getUid(): Int
    fun checkSelfPermission(): Int
    fun shouldShowRequestPermissionRationale(): Boolean
    fun requestPermission(requestCode: Int)
    fun registerListeners(
        onBinderReceived: () -> Unit,
        onBinderDead: () -> Unit,
        onPermissionResult: (requestCode: Int, grantResult: Int) -> Unit
    )
    fun bindUserService(
        packageName: String,
        onConnected: (IRedEyeShizukuService) -> Unit,
        onDisconnected: () -> Unit
    )
    fun unbindUserService(packageName: String, remove: Boolean)
}

internal class LiveShizukuBackend : ShizukuBackend {

    private var activeConnection: ServiceConnection? = null
    private var activeArgs: Shizuku.UserServiceArgs? = null

    override fun pingBinder(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    override fun isPreV11(): Boolean = runCatching { Shizuku.isPreV11() }.getOrDefault(true)

    override fun getVersion(): Int = runCatching { Shizuku.getVersion() }.getOrDefault(-1)

    override fun getUid(): Int = runCatching { Shizuku.getUid() }.getOrDefault(-1)

    override fun checkSelfPermission(): Int =
        runCatching { Shizuku.checkSelfPermission() }.getOrDefault(PackageManager.PERMISSION_DENIED)

    override fun shouldShowRequestPermissionRationale(): Boolean =
        runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(false)

    override fun requestPermission(requestCode: Int) {
        runCatching { Shizuku.requestPermission(requestCode) }
    }

    override fun registerListeners(
        onBinderReceived: () -> Unit,
        onBinderDead: () -> Unit,
        onPermissionResult: (requestCode: Int, grantResult: Int) -> Unit
    ) {
        Shizuku.addBinderReceivedListenerSticky { onBinderReceived() }
        Shizuku.addBinderDeadListener { onBinderDead() }
        Shizuku.addRequestPermissionResultListener { code, result ->
            onPermissionResult(code, result)
        }
    }

    override fun bindUserService(
        packageName: String,
        onConnected: (IRedEyeShizukuService) -> Unit,
        onDisconnected: () -> Unit
    ) {
        val args = buildArgs(packageName)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder != null && binder.pingBinder()) {
                    onConnected(IRedEyeShizukuService.Stub.asInterface(binder))
                } else {
                    onDisconnected()
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                onDisconnected()
            }
        }
        activeArgs = args
        activeConnection = conn
        runCatching { Shizuku.bindUserService(args, conn) }
            .onFailure { onDisconnected() }
    }

    override fun unbindUserService(packageName: String, remove: Boolean) {
        val args = activeArgs ?: buildArgs(packageName)
        val conn = activeConnection
        activeConnection = null
        activeArgs = null
        runCatching { Shizuku.unbindUserService(args, conn, remove) }
    }

    private fun buildArgs(packageName: String): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(ComponentName(packageName, RedEyeShizukuService::class.java.name))
            .daemon(false)
            .tag(USER_SERVICE_TAG)
            .processNameSuffix("shizuku")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

    companion object {
        const val USER_SERVICE_TAG = "redeye_shizuku_adb"
    }
}

object ShizukuController {
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/download/"
    const val REQUEST_CODE_PERMISSION = 4001

    private val REBIND_BACKOFF_MS = longArrayOf(1500L, 4000L, 10_000L)
    private const val SCREENSHOT_CHUNK_BYTES = 256 * 1024
    private const val MAX_SCREENSHOT_BYTES = 32 * 1024 * 1024

    interface HardwareKeyListener {
        fun onVolumeChordBlankRequest()
        fun onVolumeWakeRequest()
        fun onPowerKeyBlankRequest()
        fun onPowerKeyWakeRequest()
        fun onScreenshotReady(shotId: Long, totalBytes: Int, error: String?) = Unit
    }

    private val lock = Any()
    private val initialized = AtomicBoolean(false)
    private val whitelistedOnce = AtomicBoolean(false)
    private val statusListeners = CopyOnWriteArraySet<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val defaultExecutor: Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "redeye-shizuku").apply { isDaemon = true }
    }

    // Live token handed to RedEyeShizukuService so DeathRecipient restores Power + display + Doze if we die.
    private val clientToken: Binder = Binder()

    internal var backend: ShizukuBackend = LiveShizukuBackend()
    internal var executor: Executor = defaultExecutor

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var desiredAwake: Boolean = false
    @Volatile
    private var desiredKeepScreenOn: Boolean = false
    @Volatile
    private var dozeDisabledByUs: Boolean = false
    @Volatile
    private var displayBlankedByUs: Boolean = false
    @Volatile
    private var hardwareKeyListener: HardwareKeyListener? = null

    private var boundService: IRedEyeShizukuService? = null
    private var bindingInProgress: Boolean = false
    private var rebindAttempts: Int = 0
    private var pendingRebindRunnable: Runnable? = null
    private val pendingActions = ArrayDeque<(IRedEyeShizukuService) -> Unit>()

    private val remoteCallback = object : IRedEyeShizukuCallback.Stub() {
        override fun onVolumeChordBlankRequest() {
            mainHandler.post { hardwareKeyListener?.onVolumeChordBlankRequest() }
        }

        override fun onVolumeWakeRequest() {
            mainHandler.post { hardwareKeyListener?.onVolumeWakeRequest() }
        }

        override fun onPowerKeyBlankRequest() {
            mainHandler.post { hardwareKeyListener?.onPowerKeyBlankRequest() }
        }

        override fun onPowerKeyWakeRequest() {
            mainHandler.post { hardwareKeyListener?.onPowerKeyWakeRequest() }
        }

        override fun onScreenshotReady(shotId: Long, totalBytes: Int, error: String?) {
            hardwareKeyListener?.onScreenshotReady(shotId, totalBytes, error)
        }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        if (initialized.compareAndSet(false, true)) {
            runCatching {
                backend.registerListeners(
                    onBinderReceived = { onBinderReceived() },
                    onBinderDead = { onBinderDead() },
                    onPermissionResult = { code, grantResult ->
                        if (code == REQUEST_CODE_PERMISSION) {
                            onPermissionResult(grantResult)
                        }
                    }
                )
            }
        }
    }

    fun setHardwareKeyListener(listener: HardwareKeyListener?) {
        hardwareKeyListener = listener
    }

    fun addStatusListener(listener: () -> Unit) {
        statusListeners.add(listener)
    }

    fun removeStatusListener(listener: () -> Unit) {
        statusListeners.remove(listener)
    }

    fun isShizukuAppInstalled(context: Context): Boolean {
        return try {
            val pm = context.applicationContext.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(SHIZUKU_PACKAGE, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(SHIZUKU_PACKAGE, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun getStatus(context: Context): ShizukuStatus {
        val binderAlive = backend.pingBinder()
        if (!binderAlive) {
            return if (isShizukuAppInstalled(context)) {
                ShizukuStatus.NOT_RUNNING
            } else {
                ShizukuStatus.NOT_INSTALLED
            }
        }
        if (backend.isPreV11()) {
            return ShizukuStatus.UNSUPPORTED_VERSION
        }
        return when {
            backend.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> ShizukuStatus.GRANTED
            backend.shouldShowRequestPermissionRationale() -> ShizukuStatus.PERMISSION_DENIED
            else -> ShizukuStatus.PERMISSION_REQUIRED
        }
    }

    fun isRootMode(): Boolean = backend.pingBinder() && backend.getUid() == 0

    fun requestPermission(context: Context): Boolean {
        init(context)
        if (getStatus(context) != ShizukuStatus.PERMISSION_REQUIRED) return false
        backend.requestPermission(REQUEST_CODE_PERMISSION)
        return true
    }

    fun applyAwake(
        context: Context,
        awake: Boolean,
        keepScreenOn: Boolean = RedEyeState.isKeepScreenOn(context)
    ) {
        init(context)
        val ctx = context.applicationContext
        desiredAwake = awake
        desiredKeepScreenOn = keepScreenOn

        if (awake) {
            cancelPendingRebind()
            if (getStatus(ctx) != ShizukuStatus.GRANTED) {
                RedEyeState.setShizukuDozeDisabled(ctx, false)
                RedEyeState.setPowerKeyGrabbed(ctx, false)
                notifyStatusListeners()
                return
            }
            withService(ctx) { service ->
                runCatching { service.registerClient(clientToken, remoteCallback) }
                runCatching { service.setKeepScreenOn(desiredKeepScreenOn) }
                val disabled = runCatching { service.disableDoze(ctx.packageName) }.getOrDefault(false)
                if (desiredAwake) {
                    dozeDisabledByUs = disabled
                    RedEyeState.setShizukuDozeDisabled(ctx, disabled)
                    val pm = ctx.getSystemService(PowerManager::class.java)
                    val interactive = pm?.isInteractive != false
                    val grabbed = if (interactive) {
                        runCatching { service.startPowerKeyGrab() }.getOrDefault(false)
                    } else {
                        false
                    }
                    RedEyeState.setPowerKeyGrabbed(ctx, grabbed)
                    runCatching { service.startVolumeKeyMonitor() }
                } else {
                    // User toggled OFF while disableDoze was in flight; restore immediately.
                    runCatching { service.setKeepScreenOn(false) }
                    runCatching { service.stopPowerKeyGrab() }
                    runCatching { service.stopVolumeKeyMonitor() }
                    if (displayBlankedByUs) {
                        runCatching { service.setDisplayPower(true) }
                    }
                    if (disabled) {
                        runCatching { service.enableDoze() }
                    }
                    runCatching { service.unregisterClient() }
                    dozeDisabledByUs = false
                    displayBlankedByUs = false
                    RedEyeState.setPowerKeyGrabbed(ctx, false)
                    RedEyeState.setShizukuDozeDisabled(ctx, false)
                    RedEyeState.setDisplayBlanked(ctx, false)
                    unbindLocked(ctx.packageName)
                }
                notifyStatusListeners()
            }
        } else {
            cancelPendingRebind()
            val needRestoreDisplay = displayBlankedByUs || RedEyeState.isDisplayBlanked
            val shouldRestore = dozeDisabledByUs || needRestoreDisplay ||
                RedEyeState.isPowerKeyGrabbed || synchronized(lock) { boundService != null }
            RedEyeState.setPowerKeyGrabbed(ctx, false)
            RedEyeState.setShizukuDozeDisabled(ctx, false)
            RedEyeState.setDisplayBlanked(ctx, false)
            if (shouldRestore && getStatus(ctx) == ShizukuStatus.GRANTED) {
                withService(ctx) { service ->
                    if (!desiredAwake) {
                        runCatching { service.setKeepScreenOn(false) }
                        runCatching { service.stopPowerKeyGrab() }
                        runCatching { service.stopVolumeKeyMonitor() }
                        if (needRestoreDisplay || displayBlankedByUs) {
                            runCatching { service.setDisplayPower(true) }
                        }
                        runCatching { service.enableDoze() }
                        runCatching { service.unregisterClient() }
                        dozeDisabledByUs = false
                        displayBlankedByUs = false
                        unbindLocked(ctx.packageName)
                    }
                    notifyStatusListeners()
                }
            } else {
                dozeDisabledByUs = false
                displayBlankedByUs = false
                unbindLocked(ctx.packageName)
                notifyStatusListeners()
            }
        }
    }

    fun setKeepScreenOn(context: Context, keepScreenOn: Boolean) {
        init(context)
        desiredKeepScreenOn = keepScreenOn
        val ctx = context.applicationContext
        if (!desiredAwake || getStatus(ctx) != ShizukuStatus.GRANTED) return
        val current = synchronized(lock) { boundService }
        if (current != null) {
            executor.execute {
                runCatching { current.setKeepScreenOn(keepScreenOn) }
            }
        } else {
            withService(ctx) { service ->
                if (desiredAwake) {
                    runCatching { service.setKeepScreenOn(desiredKeepScreenOn) }
                }
            }
        }
    }

    fun setPowerKeyGrabEnabled(context: Context, enabled: Boolean) {
        init(context)
        val ctx = context.applicationContext
        if (getStatus(ctx) != ShizukuStatus.GRANTED) {
            RedEyeState.setPowerKeyGrabbed(ctx, false)
            return
        }
        val current = synchronized(lock) { boundService }
        if (current == null) {
            if (!enabled) {
                RedEyeState.setPowerKeyGrabbed(ctx, false)
                return
            }
            if (!desiredAwake) return
            withService(ctx) { service ->
                val grabbed = if (desiredAwake) {
                    runCatching { service.startPowerKeyGrab() }.getOrDefault(false)
                } else {
                    false
                }
                RedEyeState.setPowerKeyGrabbed(ctx, grabbed)
                notifyStatusListeners()
            }
            return
        }
        executor.execute {
            if (enabled && desiredAwake) {
                val grabbed = runCatching { current.startPowerKeyGrab() }.getOrDefault(false)
                RedEyeState.setPowerKeyGrabbed(ctx, grabbed)
            } else {
                runCatching { current.stopPowerKeyGrab() }
                RedEyeState.setPowerKeyGrabbed(ctx, false)
            }
            notifyStatusListeners()
        }
    }

    fun setDisplayPower(context: Context, on: Boolean, onResult: ((Boolean) -> Unit)? = null) {
        init(context)
        val ctx = context.applicationContext
        if (getStatus(ctx) != ShizukuStatus.GRANTED) {
            if (on) displayBlankedByUs = false
            postResult(onResult, false)
            return
        }
        withService(ctx) { service ->
            if (!on) {
                runCatching { service.registerClient(clientToken, remoteCallback) }
                runCatching { service.startVolumeKeyMonitor() }
            }
            val ok = runCatching { service.setDisplayPower(on) }.getOrDefault(false)
            if (!on && ok) {
                displayBlankedByUs = true
            } else if (on) {
                displayBlankedByUs = false
            }
            postResult(onResult, ok)
        }
    }

    fun readScreenshotBytes(shotId: Long, totalBytes: Int): ByteArray? {
        if (shotId <= 0L || totalBytes <= 0 || totalBytes > MAX_SCREENSHOT_BYTES) return null
        val service = synchronized(lock) { boundService } ?: return null
        return runCatching {
            val out = ByteArrayOutputStream(totalBytes)
            var offset = 0
            while (offset < totalBytes) {
                val chunkLen = minOf(SCREENSHOT_CHUNK_BYTES, totalBytes - offset)
                val chunk = service.readScreenshotChunk(shotId, offset, chunkLen) ?: return@runCatching null
                if (chunk.isEmpty()) break
                out.write(chunk)
                offset += chunk.size
            }
            val bytes = out.toByteArray()
            if (bytes.size == totalBytes) bytes else null
        }.getOrNull()
    }

    fun clearScreenshotBuffer(shotId: Long) {
        val service = synchronized(lock) { boundService } ?: return
        runCatching { service.clearScreenshotBuffer(shotId) }
    }

    fun saveScreenshotDirect(shotId: Long): String? {
        val service = synchronized(lock) { boundService } ?: return null
        return runCatching { service.saveScreenshotDirect(shotId) }.getOrNull()
    }

    fun markDisplayAwakeLocally() {
        displayBlankedByUs = false
    }

    fun collapseStatusBar(context: Context, onComplete: (() -> Unit)? = null) {
        init(context)
        val ctx = context.applicationContext
        if (getStatus(ctx) != ShizukuStatus.GRANTED) {
            if (onComplete != null) mainHandler.post(onComplete)
            return
        }
        withService(ctx) { service ->
            runCatching { service.collapseStatusBar() }
            if (onComplete != null) mainHandler.post(onComplete)
        }
    }

    fun notifySystemSleepReset(context: Context) {
        init(context)
        displayBlankedByUs = false
        val ctx = context.applicationContext
        val current = synchronized(lock) { boundService } ?: return
        if (getStatus(ctx) != ShizukuStatus.GRANTED) return
        executor.execute {
            runCatching { current.stopPowerKeyGrab() }
            runCatching { current.notifySystemSleepReset() }
            RedEyeState.setPowerKeyGrabbed(ctx, false)
        }
    }

    fun ensureWhitelisted(context: Context) {
        init(context)
        val ctx = context.applicationContext
        if (getStatus(ctx) != ShizukuStatus.GRANTED) return
        if (desiredAwake) {
            applyAwake(ctx, true, desiredKeepScreenOn)
            return
        }
        if (!whitelistedOnce.compareAndSet(false, true)) return
        withService(ctx) { service ->
            val ok = runCatching { service.whitelistPackage(ctx.packageName) }.getOrDefault(false)
            if (!ok) {
                whitelistedOnce.set(false)
            }
            if (!desiredAwake) {
                unbindLocked(ctx.packageName)
            }
            notifyStatusListeners()
        }
    }

    private fun onBinderReceived() {
        val ctx = appContext
        if (ctx != null && desiredAwake && getStatus(ctx) == ShizukuStatus.GRANTED && !dozeDisabledByUs) {
            applyAwake(ctx, true, desiredKeepScreenOn)
        }
        notifyStatusListeners()
    }

    private fun onBinderDead() {
        cancelPendingRebind()
        synchronized(lock) {
            boundService = null
            bindingInProgress = false
            pendingActions.clear()
        }
        dozeDisabledByUs = false
        displayBlankedByUs = false
        appContext?.let { ctx ->
            RedEyeState.setPowerKeyGrabbed(ctx, false)
            RedEyeState.setShizukuDozeDisabled(ctx, false)
            RedEyeState.setDisplayBlanked(ctx, false)
        }
        mainHandler.post { hardwareKeyListener?.onPowerKeyWakeRequest() }
        notifyStatusListeners()
    }

    private fun onPermissionResult(grantResult: Int) {
        val ctx = appContext
        if (ctx != null && grantResult == PackageManager.PERMISSION_GRANTED) {
            if (desiredAwake) {
                applyAwake(ctx, true, desiredKeepScreenOn)
            } else {
                ensureWhitelisted(ctx)
            }
        }
        notifyStatusListeners()
    }

    private fun scheduleRebindIfAwake(ctx: Context) {
        val delayMs: Long
        synchronized(lock) {
            if (!desiredAwake || pendingRebindRunnable != null) return
            if (getStatus(ctx) != ShizukuStatus.GRANTED) return
            val idx = rebindAttempts.coerceAtMost(REBIND_BACKOFF_MS.lastIndex)
            delayMs = REBIND_BACKOFF_MS[idx]
            rebindAttempts++
            val task = Runnable {
                synchronized(lock) { pendingRebindRunnable = null }
                if (desiredAwake && getStatus(ctx) == ShizukuStatus.GRANTED) {
                    applyAwake(ctx, true, desiredKeepScreenOn)
                }
            }
            pendingRebindRunnable = task
            mainHandler.postDelayed(task, delayMs)
        }
    }

    private fun cancelPendingRebind() {
        val task: Runnable?
        synchronized(lock) {
            task = pendingRebindRunnable
            pendingRebindRunnable = null
            rebindAttempts = 0
        }
        if (task != null) {
            mainHandler.removeCallbacks(task)
        }
    }

    private fun withService(context: Context, action: (IRedEyeShizukuService) -> Unit) {
        val existing: IRedEyeShizukuService?
        val needBind: Boolean
        synchronized(lock) {
            val current = boundService
            if (current != null && runCatching { current.asBinder().pingBinder() }.getOrDefault(true)) {
                existing = current
                needBind = false
            } else {
                boundService = null
                existing = null
                pendingActions.addLast(action)
                needBind = !bindingInProgress
                if (needBind) {
                    bindingInProgress = true
                }
            }
        }

        if (existing != null) {
            executor.execute { action(existing) }
            return
        }

        if (needBind) {
            val pkg = context.packageName
            backend.bindUserService(
                packageName = pkg,
                onConnected = { service ->
                    val drained: List<(IRedEyeShizukuService) -> Unit>
                    synchronized(lock) {
                        boundService = service
                        bindingInProgress = false
                        rebindAttempts = 0
                        pendingRebindRunnable?.let { mainHandler.removeCallbacks(it) }
                        pendingRebindRunnable = null
                        drained = pendingActions.toList()
                        pendingActions.clear()
                    }
                    for (pending in drained) {
                        executor.execute { pending(service) }
                    }
                },
                onDisconnected = {
                    synchronized(lock) {
                        boundService = null
                        bindingInProgress = false
                        pendingActions.clear()
                    }
                    dozeDisabledByUs = false
                    displayBlankedByUs = false
                    val ctx = appContext
                    if (ctx != null) {
                        RedEyeState.setPowerKeyGrabbed(ctx, false)
                        RedEyeState.setShizukuDozeDisabled(ctx, false)
                        RedEyeState.setDisplayBlanked(ctx, false)
                    }
                    mainHandler.post { hardwareKeyListener?.onPowerKeyWakeRequest() }
                    notifyStatusListeners()
                    // HyperOS 4 may kill the :shizuku UserService while RedEye is still ON; auto-rebind.
                    if (ctx != null && desiredAwake) {
                        scheduleRebindIfAwake(ctx)
                    }
                }
            )
        }
    }

    private fun unbindLocked(packageName: String) {
        val hadConnection: Boolean
        synchronized(lock) {
            hadConnection = boundService != null || bindingInProgress
            boundService = null
            bindingInProgress = false
            pendingActions.clear()
        }
        if (hadConnection) {
            backend.unbindUserService(packageName, remove = true)
        }
    }

    private fun postResult(onResult: ((Boolean) -> Unit)?, value: Boolean) {
        if (onResult == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onResult(value)
        } else {
            mainHandler.post { onResult(value) }
        }
    }

    private fun notifyStatusListeners() {
        val notify = {
            for (listener in statusListeners) {
                listener()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            notify()
        } else {
            mainHandler.post(notify)
        }
    }

    internal fun resetForTest(
        testBackend: ShizukuBackend = LiveShizukuBackend(),
        testExecutor: Executor = defaultExecutor
    ) {
        cancelPendingRebind()
        synchronized(lock) {
            boundService = null
            bindingInProgress = false
            pendingActions.clear()
        }
        initialized.set(false)
        whitelistedOnce.set(false)
        statusListeners.clear()
        appContext = null
        desiredAwake = false
        desiredKeepScreenOn = false
        dozeDisabledByUs = false
        displayBlankedByUs = false
        hardwareKeyListener = null
        backend = testBackend
        executor = testExecutor
    }
}
