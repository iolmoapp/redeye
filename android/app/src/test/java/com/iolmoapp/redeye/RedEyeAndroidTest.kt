package com.iolmoapp.redeye

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.service.quicksettings.Tile
import android.view.View
import android.view.WindowManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RedEyeAndroidTest {

    private lateinit var app: Application
    private lateinit var fakeBackend: FakeShizukuBackend
    private lateinit var fakeService: FakeRemoteShizukuService
    private val directExecutor = Executor { runnable -> runnable.run() }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        RedEyeState.resetForTest()
        RedEyeState.setTileAdded(app, false)
        ShadowPowerManager.reset()
        fakeService = FakeRemoteShizukuService()
        fakeBackend = FakeShizukuBackend(fakeService)
        ShizukuController.resetForTest(fakeBackend, directExecutor)
    }

    @After
    fun tearDown() {
        ShizukuController.resetForTest()
    }

    @Test
    fun serviceAcquiresKernelOnlyPartialWakeLockAndTogglesShizukuDoze() {
        fakeBackend.binderAlive = true
        fakeBackend.permissionGranted = true

        val startIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_START
        }
        val controller = Robolectric.buildService(RedEyeService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        assertTrue("Expected awake state after service start", RedEyeState.isAwake)
        assertTrue("Expected Shizuku Doze disable active", RedEyeState.isShizukuDozeDisabled)
        assertEquals(listOf(app.packageName), fakeService.disableDozeCalls)
        assertEquals(0, fakeService.enableDozeCalls)

        val wakeLock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull("Expected PARTIAL_WAKE_LOCK to be created", wakeLock)
        assertTrue("Expected WakeLock to be held", wakeLock!!.isHeld)
        assertEquals("Expected kernel-only CPU wake lock tag", "RedEye:CpuAwake", shadowOf(wakeLock).tag)
        assertEquals("Expected single wake lock acquire", 1, shadowOf(wakeLock).timesHeld)

        val shadowService = shadowOf(controller.get())
        val notification = shadowService.lastForegroundNotification
        assertNotNull("Expected foreground notification", notification)
        assertTrue("Expected Turn Off action on notification", (notification.actions?.size ?: 0) >= 1)

        val stopIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_STOP
        }
        controller.get().onStartCommand(stopIntent, 0, 2)

        assertFalse("Expected sleep enabled after ACTION_STOP", RedEyeState.isAwake)
        assertFalse("Expected Shizuku Doze restored after ACTION_STOP", RedEyeState.isShizukuDozeDisabled)
        assertFalse("Expected WakeLock to be released", wakeLock.isHeld)
        assertEquals(1, fakeService.enableDozeCalls)
        assertEquals(1, fakeBackend.unbindCount)
    }

    @Test
    fun serviceWorksWithoutShizukuUsingPartialWakeLockFallback() {
        fakeBackend.binderAlive = false
        fakeBackend.permissionGranted = false

        val startIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_START
        }
        val controller = Robolectric.buildService(RedEyeService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        assertTrue(RedEyeState.isAwake)
        assertFalse(RedEyeState.isShizukuDozeDisabled)
        assertTrue(fakeService.disableDozeCalls.isEmpty())

        val wakeLock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull(wakeLock)
        assertTrue(wakeLock!!.isHeld)

        controller.destroy()
        assertFalse(RedEyeState.isAwake)
        assertFalse(wakeLock.isHeld)
    }

    @Test
    fun coldBinderArrivalWhileAwakeAppliesShizukuDozeLock() {
        fakeBackend.binderAlive = false
        fakeBackend.permissionGranted = true

        ShizukuController.applyAwake(app, true)
        assertFalse(RedEyeState.isShizukuDozeDisabled)
        assertTrue(fakeService.disableDozeCalls.isEmpty())

        // Shizuku binder arrives asynchronously right after cold QS tile launch
        fakeBackend.binderAlive = true
        fakeBackend.dispatchBinderReceived()

        assertTrue(RedEyeState.isShizukuDozeDisabled)
        assertEquals(listOf(app.packageName), fakeService.disableDozeCalls)
    }

    @Test
    fun dashboardRequestsShizukuPermissionAndDoesNotForceScreenOn() {
        fakeBackend.binderAlive = true
        fakeBackend.permissionGranted = false

        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .setup()
            .get()

        // MainActivity should automatically request Shizuku ADB permission when binder is alive
        assertEquals(listOf(ShizukuController.REQUEST_CODE_PERMISSION), fakeBackend.requestedPermissionCodes)
        assertEquals(View.VISIBLE, activity.shizukuButton.visibility)
        assertEquals(app.getString(R.string.shizuku_grant_button), activity.shizukuButton.text.toString())

        // Grant permission via callback -> auto-whitelists RedEye and updates UI to ready state
        fakeBackend.permissionGranted = true
        fakeBackend.dispatchPermissionResult(
            ShizukuController.REQUEST_CODE_PERMISSION,
            PackageManager.PERMISSION_GRANTED
        )

        assertEquals(View.GONE, activity.shizukuButton.visibility)
        assertEquals(app.getString(R.string.shizuku_status_adb_ready), activity.shizukuStatusText.text.toString())
        assertEquals(listOf(app.packageName), fakeService.whitelistCalls)

        // Screen must still be allowed to enter standby (no FLAG_KEEP_SCREEN_ON)
        assertFalse(activity.toggleSwitch.isChecked)
        activity.toggleSwitch.performClick()
        val started = shadowOf(app).nextStartedService
        assertNotNull(started)
        assertEquals(RedEyeService.ACTION_START, started.action)

        RedEyeState.setAwake(app, true)
        assertTrue(activity.toggleSwitch.isChecked)
        assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        activity.toggleSwitch.performClick()
        val stopped = shadowOf(app).nextStoppedService
        assertNotNull(stopped)

        RedEyeState.setAwake(app, false)
        assertFalse(activity.toggleSwitch.isChecked)
    }

    @Test
    fun tileServiceTogglesAwakeStateAndUpdatesQuickSettingsTile() {
        val tileService = Robolectric.buildService(RedEyeTileService::class.java)
            .create()
            .get()

        tileService.onTileAdded()
        tileService.onStartListening()

        assertTrue(RedEyeState.isTileAdded(app))
        assertEquals(Tile.STATE_INACTIVE, tileService.qsTile.state)
        assertEquals("Sleep Enabled", tileService.qsTile.subtitle?.toString())

        // Tap tile ON
        tileService.onClick()
        assertEquals(Tile.STATE_ACTIVE, tileService.qsTile.state)
        assertEquals("Staying Awake", tileService.qsTile.subtitle?.toString())

        val startedIntent = shadowOf(app).nextStartedService
        assertNotNull("Tile ON click should start RedEyeService", startedIntent)
        assertEquals(RedEyeService::class.java.name, startedIntent.component?.className)
        assertEquals(RedEyeService.ACTION_START, startedIntent.action)

        // Simulate service running, then tap tile OFF
        RedEyeState.setAwake(app, true)
        tileService.onClick()
        assertEquals(Tile.STATE_INACTIVE, tileService.qsTile.state)
        assertEquals("Sleep Enabled", tileService.qsTile.subtitle?.toString())

        val stoppedIntent = shadowOf(app).nextStoppedService
        assertNotNull("Tile OFF click should stop RedEyeService", stoppedIntent)
        assertEquals(RedEyeService::class.java.name, stoppedIntent.component?.className)

        tileService.onTileRemoved()
        assertFalse(RedEyeState.isTileAdded(app))
    }

    @Test
    fun tileServiceFallsBackToTrampolineWhenDirectFgsStartBlocked() {
        val tileService = Robolectric.buildService(FallbackTileService::class.java)
            .create()
            .get()

        tileService.onClick()
        assertTrue("Expected trampoline fallback on blocked FGS start", tileService.trampolineUsed)

        val trampoline = Robolectric.buildActivity(TileTrampolineActivity::class.java)
            .create()
            .get()
        assertTrue("Trampoline activity should finish immediately", trampoline.isFinishing)

        val startedIntent = shadowOf(app).nextStartedService
        assertNotNull("Trampoline should start RedEyeService", startedIntent)
        assertEquals(RedEyeService.ACTION_START, startedIntent.action)
    }

    @Test
    fun shizukuServiceSanitizesPackageName() {
        assertEquals("com.iolmoapp.redeye", RedEyeShizukuService.sanitizePackageName("com.iolmoapp.redeye"))
        assertNull(RedEyeShizukuService.sanitizePackageName(null))
        assertNull(RedEyeShizukuService.sanitizePackageName(""))
        assertNull(RedEyeShizukuService.sanitizePackageName("com.iolmoapp.redeye; rm -rf /"))
        assertNull(RedEyeShizukuService.sanitizePackageName("invalid"))
    }

    class FallbackTileService : RedEyeTileService() {
        var trampolineUsed = false

        override fun startServiceDirectly() {
            throw IllegalStateException("Simulated Android 14/15 FGS background restriction")
        }

        override fun launchTrampoline() {
            trampolineUsed = true
        }
    }

    private class FakeRemoteShizukuService : IRedEyeShizukuService.Stub() {
        val disableDozeCalls = mutableListOf<String>()
        val whitelistCalls = mutableListOf<String>()
        var enableDozeCalls = 0
        var dozeDisabled = false

        override fun destroy() = Unit
        override fun exit() = Unit

        override fun disableDoze(packageName: String?): Boolean {
            if (packageName != null) disableDozeCalls.add(packageName)
            dozeDisabled = true
            return true
        }

        override fun enableDoze(): Boolean {
            enableDozeCalls++
            dozeDisabled = false
            return true
        }

        override fun whitelistPackage(packageName: String?): Boolean {
            if (packageName != null) whitelistCalls.add(packageName)
            return true
        }

        override fun isDozeDisabled(): Boolean = dozeDisabled
        override fun getUid(): Int = 2000
    }

    private class FakeShizukuBackend(
        private val service: FakeRemoteShizukuService
    ) : ShizukuBackend {
        var binderAlive = false
        var preV11 = false
        var fakeVersion = 13
        var fakeUid = 2000
        var permissionGranted = false
        var showRationale = false
        val requestedPermissionCodes = mutableListOf<Int>()
        var unbindCount = 0

        private var onBinderReceived: (() -> Unit)? = null
        private var onBinderDead: (() -> Unit)? = null
        private var onPermissionResult: ((Int, Int) -> Unit)? = null

        override fun pingBinder(): Boolean = binderAlive
        override fun isPreV11(): Boolean = preV11
        override fun getVersion(): Int = fakeVersion
        override fun getUid(): Int = fakeUid
        override fun checkSelfPermission(): Int =
            if (permissionGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        override fun shouldShowRequestPermissionRationale(): Boolean = showRationale

        override fun requestPermission(requestCode: Int) {
            requestedPermissionCodes.add(requestCode)
        }

        override fun registerListeners(
            onBinderReceived: () -> Unit,
            onBinderDead: () -> Unit,
            onPermissionResult: (requestCode: Int, grantResult: Int) -> Unit
        ) {
            this.onBinderReceived = onBinderReceived
            this.onBinderDead = onBinderDead
            this.onPermissionResult = onPermissionResult
        }

        override fun bindUserService(
            packageName: String,
            onConnected: (IRedEyeShizukuService) -> Unit,
            onDisconnected: () -> Unit
        ) {
            onConnected(service)
        }

        override fun unbindUserService(packageName: String, remove: Boolean) {
            unbindCount++
        }

        fun dispatchBinderReceived() {
            onBinderReceived?.invoke()
        }

        fun dispatchPermissionResult(code: Int, result: Int) {
            onPermissionResult?.invoke(code, result)
        }
    }
}
