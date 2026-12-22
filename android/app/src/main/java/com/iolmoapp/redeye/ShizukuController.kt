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
import rikka.shizuku.Shizuku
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

    interface VolumeKeyListener {
        fun onVolumeChordBlankRequest()
        fun onVolumeWakeRequest()
    }

    private val lock = Any()
    private val initialized = AtomicBoolean(false)
    private val whitelistedOnce = AtomicBoolean(false)
    private val statusListeners = CopyOnWriteArraySet<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val defaultExecutor: Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "redeye-shizuku").apply { isDaemon = true }
    }

    // Live token handed to RedEyeShizukuService so DeathRecipient restores display + Doze if we die.
    private val clientToken: Binder = Binder()

    internal var backend: ShizukuBackend = LiveShizukuBackend()
    internal var executor: Executor = defaultExecutor

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var desiredAwake: Boolean = false
    @Volatile
    private var dozeDisabledByUs: Boolean = false
    @Volatile
    private var displayBlankedByUs: Boolean = false
    @Volatile
    private var volumeKeyListener: VolumeKeyListener? = null

    private var boundService: IRedEyeShizukuService? = null
    private var bindingInProgress: Boolean = false
    private val pendingActions = ArrayDeque<(IRedEyeShizukuService) -> Unit>()

    private val remoteCallback = object : IRedEyeShizukuCallback.Stub() {
        override fun onVolumeChordBlankRequest() {
            mainHandler.post { volumeKeyListener?.onVolumeChordBlankRequest() }
        }

        override fun onVolumeWakeRequest() {
            mainHandler.post { volumeKeyListener?.onVolumeWakeRequest() }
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

    fun setVolumeKeyListener(listener: VolumeKeyListener?) {
        volumeKeyListener = listener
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

    fun applyAwake(context: Context, awake: Boolean) {
        init(context)
        val ctx = context.applicationContext
        desiredAwake = awake

        if (awake) {
            if (getStatus(ctx) != ShizukuStatus.GRANTED) {
                RedEyeState.setShizukuDozeDisabled(ctx, false)
                notifyStatusListeners()
                return
            }
            withService(ctx) { service ->
                runCatching { service.registerClient(clientToken, remoteCallback) }
                val disabled = runCatching { service.disableDoze(ctx.packageName) }.getOrDefault(false)
                if (desiredAwake) {
                    dozeDisabledByUs = disabled
                    RedEyeState.setShizukuDozeDisabled(ctx, disabled)
                    runCatching { service.startVolumeKeyMonitor() }
                } else {
                    // User toggled OFF while disableDoze was in flight; restore immediately.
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
                    RedEyeState.setShizukuDozeDisabled(ctx, false)
                    RedEyeState.setDisplayBlanked(ctx, false)
                    unbindLocked(ctx.packageName)
                }
                notifyStatusListeners()
            }
        } else {
            val needRestoreDisplay = displayBlankedByUs || RedEyeState.isDisplayBlanked
            val shouldRestore = dozeDisabledByUs || needRestoreDisplay ||
                synchronized(lock) { boundService != null }
            RedEyeState.setShizukuDozeDisabled(ctx, false)
            RedEyeState.setDisplayBlanked(ctx, false)
            if (shouldRestore && getStatus(ctx) == ShizukuStatus.GRANTED) {
                withService(ctx) { service ->
                    if (!desiredAwake) {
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
            runCatching { current.notifySystemSleepReset() }
        }
    }

    fun ensureWhitelisted(context: Context) {
        init(context)
        val ctx = context.applicationContext
        if (getStatus(ctx) != ShizukuStatus.GRANTED) return
        if (desiredAwake) {
            applyAwake(ctx, true)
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
            applyAwake(ctx, true)
        }
        notifyStatusListeners()
    }

    private fun onBinderDead() {
        synchronized(lock) {
            boundService = null
            bindingInProgress = false
            pendingActions.clear()
        }
        dozeDisabledByUs = false
        displayBlankedByUs = false
        appContext?.let { ctx ->
            RedEyeState.setShizukuDozeDisabled(ctx, false)
            RedEyeState.setDisplayBlanked(ctx, false)
        }
        mainHandler.post { volumeKeyListener?.onVolumeWakeRequest() }
        notifyStatusListeners()
    }

    private fun onPermissionResult(grantResult: Int) {
        val ctx = appContext
        if (ctx != null && grantResult == PackageManager.PERMISSION_GRANTED) {
            if (desiredAwake) {
                applyAwake(ctx, true)
            } else {
                ensureWhitelisted(ctx)
            }
        }
        notifyStatusListeners()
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
                    appContext?.let { RedEyeState.setDisplayBlanked(it, false) }
                    mainHandler.post { volumeKeyListener?.onVolumeWakeRequest() }
                    notifyStatusListeners()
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
        dozeDisabledByUs = false
        displayBlankedByUs = false
        volumeKeyListener = null
        backend = testBackend
        executor = testExecutor
    }
}
