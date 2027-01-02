package com.iolmoapp.redeye

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Looper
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
import java.time.Duration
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
        RedEyeState.setAwakeDesired(app, false)
        RedEyeState.setTileAdded(app, false)
        RedEyeState.setTileAutoPrompted(app, false)
        RedEyeState.setKeepScreenOn(app, false)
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
        assertTrue("Expected Power-key EVIOCGRAB active", RedEyeState.isPowerKeyGrabbed)
        assertFalse("Normal start should not blank display", RedEyeState.isDisplayBlanked)
        assertEquals(listOf(app.packageName), fakeService.disableDozeCalls)
        assertEquals(listOf(false), fakeService.keepScreenOnCalls)
        assertEquals(1, fakeService.startPowerKeyGrabCalls)
        assertEquals(1, fakeService.startVolumeMonitorCalls)
        assertNotNull("Expected client token registered for DeathRecipient", fakeService.registeredToken)
        assertEquals(0, fakeService.enableDozeCalls)

        val wakeLock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull("Expected PARTIAL_WAKE_LOCK to be created", wakeLock)
        assertTrue("Expected WakeLock to be held", wakeLock!!.isHeld)
        assertEquals("Expected kernel-only CPU wake lock tag", "RedEye:CpuAwake", shadowOf(wakeLock).tag)
        assertEquals("Expected single wake lock acquire", 1, shadowOf(wakeLock).timesHeld)

        val shadowService = shadowOf(controller.get())
        val notification = shadowService.lastForegroundNotification
        assertNotNull("Expected foreground notification", notification)
        assertTrue("Expected Screen Off + Turn Off actions on notification", (notification.actions?.size ?: 0) >= 2)
        assertNotNull("Expected deleteIntent for dismiss recovery", notification.deleteIntent)
        assertTrue(
            "Expected FLAG_NO_CLEAR on persistent notification",
            (notification.flags and android.app.Notification.FLAG_NO_CLEAR) != 0
        )
        assertTrue("Expected awakeDesired persisted while active", RedEyeState.isAwakeDesired(app))

        val stopIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_STOP
        }
        controller.get().onStartCommand(stopIntent, 0, 2)

        assertFalse("Expected sleep enabled after ACTION_STOP", RedEyeState.isAwake)
        assertFalse("Expected awakeDesired cleared after ACTION_STOP", RedEyeState.isAwakeDesired(app))
        assertFalse("Expected Shizuku Doze restored after ACTION_STOP", RedEyeState.isShizukuDozeDisabled)
        assertFalse("Expected Power-key grab released after ACTION_STOP", RedEyeState.isPowerKeyGrabbed)
        assertFalse("Expected WakeLock to be released", wakeLock.isHeld)
        assertEquals(1, fakeService.stopPowerKeyGrabCalls)
        assertEquals(1, fakeService.stopVolumeMonitorCalls)
        assertEquals(1, fakeService.enableDozeCalls)
        assertEquals(1, fakeService.unregisterClientCalls)
        assertEquals(1, fakeBackend.unbindCount)
    }

    @Test
    fun keepScreenOnSettingHoldsAndReleasesScreenWakeLockAndShizukuFlag() {
        fakeBackend.binderAlive = true
        fakeBackend.permissionGranted = true
        RedEyeState.setKeepScreenOn(app, true)

        val startIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_START
        }
        val controller = Robolectric.buildService(RedEyeService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        assertTrue(RedEyeState.isAwake)
        assertTrue(RedEyeState.isKeepScreenOn(app))
        assertEquals(listOf(true), fakeService.keepScreenOnCalls)

        val screenWakeLock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull("Expected SCREEN_BRIGHT_WAKE_LOCK when Keep Screen On is enabled", screenWakeLock)
        assertEquals("RedEye:ScreenAwake", shadowOf(screenWakeLock!!).tag)
        assertTrue("Expected screen wake lock held", screenWakeLock.isHeld)

        // Turning Keep Screen On OFF mid-session releases screen wake lock while keeping CPU awake
        RedEyeState.setKeepScreenOn(app, false)
        controller.get().onStartCommand(
            Intent(app, RedEyeService::class.java).apply {
                action = RedEyeService.ACTION_UPDATE_KEEP_SCREEN_ON
            },
            0,
            2
        )
        assertFalse("Expected screen wake lock released when Keep Screen On disabled", screenWakeLock.isHeld)
        assertTrue("Expected RedEye to remain awake", RedEyeState.isAwake)
        assertEquals(listOf(true, false), fakeService.keepScreenOnCalls)

        // Turning Keep Screen On back ON mid-session re-acquires screen wake lock immediately
        RedEyeState.setKeepScreenOn(app, true)
        controller.get().onStartCommand(
            Intent(app, RedEyeService::class.java).apply {
                action = RedEyeService.ACTION_UPDATE_KEEP_SCREEN_ON
            },
            0,
            3
        )
        val reacquired = ShadowPowerManager.getLatestWakeLock()!!
        assertEquals("RedEye:ScreenAwake", shadowOf(reacquired).tag)
        assertTrue(reacquired.isHeld)
        assertEquals(listOf(true, false, true), fakeService.keepScreenOnCalls)

        // Stopping RedEye releases everything and resets Shizuku keepScreenOn to false
        controller.get().onStartCommand(
            Intent(app, RedEyeService::class.java).apply { action = RedEyeService.ACTION_STOP },
            0,
            4
        )
        assertFalse(reacquired.isHeld)
        assertEquals(listOf(true, false, true, false), fakeService.keepScreenOnCalls)
        // Persisted user preference must remain intact after turning RedEye off
        assertTrue(RedEyeState.isKeepScreenOn(app))
    }

    @Test
    fun shizukuControllerAutoRebindsAfterHyperOsUserServiceDisconnect() {
        fakeBackend.binderAlive = true
        fakeBackend.permissionGranted = true

        ShizukuController.applyAwake(app, true, keepScreenOn = true)
        assertTrue(RedEyeState.isShizukuDozeDisabled)
        assertEquals(1, fakeBackend.bindCount)
        assertEquals(listOf(true), fakeService.keepScreenOnCalls)

        // Simulate HyperOS 4 killing :shizuku UserService while RedEye is still ON
        fakeBackend.dispatchDisconnected()
        assertFalse(RedEyeState.isPowerKeyGrabbed)
        assertFalse(RedEyeState.isShizukuDozeDisabled)

        // Advance main looper past 1500ms backoff -> auto-rebinds and restores Doze + Keep Screen On
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000))
        assertEquals("Expected automatic rebind after disconnect", 2, fakeBackend.bindCount)
        assertTrue(RedEyeState.isShizukuDozeDisabled)
        assertTrue(RedEyeState.isPowerKeyGrabbed)
        assertEquals(listOf(true, true), fakeService.keepScreenOnCalls)

        ShizukuController.applyAwake(app, false, keepScreenOn = false)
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
    fun serviceBlanksHardwareDisplayAndWakesViaVolumeCallbackOrStop() {
        fakeBackend.binderAlive = true
        fakeBackend.permissionGranted = true

        val blankIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_BLANK_SCREEN
            putExtra(RedEyeService.EXTRA_COLLAPSE_SHADE, true)
            putExtra(RedEyeService.EXTRA_DELAY_MS, 0L)
        }
        val controller = Robolectric.buildService(RedEyeService::class.java, blankIntent)
            .create()
            .startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(RedEyeState.isAwake)
        assertTrue("Expected display blanked state", RedEyeState.isDisplayBlanked)
        assertEquals(1, fakeService.collapseStatusBarCalls)
        assertEquals(listOf(false), fakeService.displayPowerCalls)

        val screenWakeLock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull(screenWakeLock)
        assertEquals("RedEye:ScreenAwake", shadowOf(screenWakeLock!!).tag)
        assertTrue("Expected screen wake lock held while display blanked", screenWakeLock.isHeld)

        // Simulate hardware volume wake callback from Shizuku UserService
        fakeService.registeredCallback?.onVolumeWakeRequest()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Expected display awake after volume wake", RedEyeState.isDisplayBlanked)
        assertFalse("Expected screen wake lock released after wake", screenWakeLock.isHeld)
        assertTrue("Kernel stay-awake should remain ON after waking screen", RedEyeState.isAwake)

        // Simulate Vol Up + Vol Down chord blank request
        fakeService.registeredCallback?.onVolumeChordBlankRequest()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Expected display blanked after volume chord", RedEyeState.isDisplayBlanked)
        assertEquals(listOf(false, false), fakeService.displayPowerCalls)

        // Turning RedEye OFF restores hardware display power before stopping
        controller.get().onStartCommand(
            Intent(app, RedEyeService::class.java).apply { action = RedEyeService.ACTION_STOP },
            0,
            2
        )
        assertFalse(RedEyeState.isDisplayBlanked)
        assertFalse(RedEyeState.isAwake)
        assertEquals(listOf(false, false, true), fakeService.displayPowerCalls)
    }

    @Test
    fun systemPowerSleepResetsBlankedStateAndRestoresPanelOnScreenOn() {
        fakeBackend.binderAlive = true
        fakeBackend.permissionGranted = true

        val blankIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_BLANK_SCREEN
            putExtra(RedEyeService.EXTRA_DELAY_MS, 0L)
        }
        val controller = Robolectric.buildService(RedEyeService::class.java, blankIntent)
            .create()
            .startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(RedEyeState.isDisplayBlanked)
        val screenWakeLock = ShadowPowerManager.getLatestWakeLock()!!
        assertTrue(screenWakeLock.isHeld)

        // User presses physical Power button -> HyperOS broadcasts ACTION_SCREEN_OFF
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Blanked state must reset on system screen off", RedEyeState.isDisplayBlanked)
        assertFalse("Screen wake lock must release on system screen off", screenWakeLock.isHeld)
        assertEquals(1, fakeService.systemSleepResetCalls)

        // User wakes phone later -> ACTION_SCREEN_ON guarantees hardware POWER_MODE_NORMAL
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(false, true), fakeService.displayPowerCalls)

        controller.destroy()
    }

    @Test
    fun volumeChordDetectorBlanksOnSimultaneousChordAndWakesOnAnyVolumePress() {
        val detector = VolumeChordDetector(chordWindowMs = 400L, cooldownMs = 600L)

        // Single volume press does not blank display
        assertEquals(
            VolumeKeyAction.NONE,
            detector.onGetEventLine("/dev/input/event2: 0001 0073 00000001", 1000L, isDisplayBlanked = false)
        )
        assertEquals(
            VolumeKeyAction.NONE,
            detector.onGetEventLine("/dev/input/event2: 0001 0073 00000000", 1100L, isDisplayBlanked = false)
        )

        // Long gap (>400ms) between holding Vol Up and tapping Vol Down does not blank
        assertEquals(
            VolumeKeyAction.NONE,
            detector.onGetEventLine("/dev/input/event2: 0001 0073 00000001", 2000L, isDisplayBlanked = false)
        )
        assertEquals(
            VolumeKeyAction.NONE,
            detector.onGetEventLine("/dev/input/event2: 0001 0072 00000001", 2600L, isDisplayBlanked = false)
        )
        detector.onGetEventLine("/dev/input/event2: 0001 0073 00000000", 2650L, isDisplayBlanked = false)
        detector.onGetEventLine("/dev/input/event2: 0001 0072 00000000", 2660L, isDisplayBlanked = false)

        // Simultaneous Vol Up + Vol Down within 400ms blanks display
        assertEquals(
            VolumeKeyAction.NONE,
            detector.onGetEventLine("/dev/input/event2: 0001 0073 00000001", 4000L, isDisplayBlanked = false)
        )
        assertEquals(
            VolumeKeyAction.BLANK_DISPLAY,
            detector.onGetEventLine("/dev/input/event2: 0001 0072 00000001", 4120L, isDisplayBlanked = false)
        )

        // Key repeat (00000002) and releasing chord keys must not wake immediately
        assertEquals(
            VolumeKeyAction.NONE,
            detector.onGetEventLine("/dev/input/event2: 0001 0072 00000002", 4250L, isDisplayBlanked = true)
        )
        assertEquals(
            VolumeKeyAction.NONE,
            detector.onGetEventLine("/dev/input/event2: 0001 0073 00000000", 4300L, isDisplayBlanked = true)
        )
        assertEquals(
            VolumeKeyAction.NONE,
            detector.onGetEventLine("/dev/input/event2: 0001 0072 00000000", 4310L, isDisplayBlanked = true)
        )

        // Press inside 600ms cooldown is ignored; press after cooldown wakes immediately
        assertEquals(
            VolumeKeyAction.NONE,
            detector.onGetEventLine("/dev/input/event2: 0001 0073 00000001", 4500L, isDisplayBlanked = true)
        )
        detector.onGetEventLine("/dev/input/event2: 0001 0073 00000000", 4550L, isDisplayBlanked = true)

        assertEquals(
            VolumeKeyAction.WAKE_DISPLAY,
            detector.onGetEventLine("/dev/input/event2: EV_KEY KEY_VOLUMEDOWN DOWN", 5000L, isDisplayBlanked = true)
        )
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
    fun dashboardRequestsShizukuPermissionAndTogglesKeepScreenOnSetting() {
        fakeBackend.binderAlive = true
        fakeBackend.permissionGranted = false

        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .setup()
            .get()

        // MainActivity should automatically request Shizuku ADB permission when binder is alive
        assertEquals(listOf(ShizukuController.REQUEST_CODE_PERMISSION), fakeBackend.requestedPermissionCodes)
        assertEquals(View.VISIBLE, activity.shizukuButton.visibility)
        assertEquals(app.getString(R.string.shizuku_grant_button), activity.shizukuButton.text.toString())

        // Grant permission via callback -> auto-whitelists RedEye
        fakeBackend.permissionGranted = true
        fakeBackend.dispatchPermissionResult(
            ShizukuController.REQUEST_CODE_PERMISSION,
            PackageManager.PERMISSION_GRANTED
        )

        assertEquals(View.GONE, activity.shizukuButton.visibility)
        assertEquals(View.GONE, activity.wakeScreenButton.visibility)
        assertEquals(app.getString(R.string.shizuku_status_adb_ready), activity.shizukuStatusText.text.toString())
        assertEquals(listOf(app.packageName), fakeService.whitelistCalls)

        // 3-step mode selector defaults to Off (0)
        assertEquals(RedEyeSwitchView.MODE_OFF, activity.modeSelector.selectedMode)
        assertFalse(RedEyeState.isKeepScreenOn(app))

        // Select Step 1: Kernel Awake -> starts RedEyeService with keepScreenOn=false, no FLAG_KEEP_SCREEN_ON
        activity.modeSelector.selectMode(RedEyeSwitchView.MODE_KERNEL)
        val started = shadowOf(app).nextStartedService
        assertNotNull(started)
        assertEquals(RedEyeService.ACTION_START, started.action)
        assertFalse(RedEyeState.isKeepScreenOn(app))

        RedEyeState.setAwake(app, true)
        assertEquals(RedEyeSwitchView.MODE_KERNEL, activity.modeSelector.selectedMode)
        assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Select Step 2: Kernel + Screen -> updates keepScreenOn=true and dispatches ACTION_UPDATE_KEEP_SCREEN_ON
        activity.modeSelector.selectMode(RedEyeSwitchView.MODE_SCREEN)
        val updateIntent = shadowOf(app).nextStartedService
        assertNotNull(updateIntent)
        assertEquals(RedEyeService.ACTION_UPDATE_KEEP_SCREEN_ON, updateIntent.action)
        assertTrue(RedEyeState.isKeepScreenOn(app))
        assertEquals(RedEyeSwitchView.MODE_SCREEN, activity.modeSelector.selectedMode)

        // Select Step 0: Off -> stops RedEyeService and resets keepScreenOn=false
        activity.modeSelector.selectMode(RedEyeSwitchView.MODE_OFF)
        val stopped = shadowOf(app).nextStoppedService
        assertNotNull(stopped)
        assertFalse(RedEyeState.isKeepScreenOn(app))

        RedEyeState.setAwake(app, false)
        assertEquals(RedEyeSwitchView.MODE_OFF, activity.modeSelector.selectedMode)
    }

    @Test
    fun tileServiceCyclesThreeStepsAndUpdatesQuickSettingsTile() {
        val tileService = Robolectric.buildService(RedEyeTileService::class.java)
            .create()
            .get()

        tileService.onTileAdded()
        tileService.onStartListening()

        assertTrue(RedEyeState.isTileAdded(app))
        assertEquals(Tile.STATE_INACTIVE, tileService.qsTile.state)
        assertEquals("Sleep Enabled", tileService.qsTile.subtitle?.toString())

        // Step 1: Off -> Kernel Awake
        tileService.onClick()
        assertEquals(Tile.STATE_ACTIVE, tileService.qsTile.state)
        assertEquals("Kernel Awake", tileService.qsTile.subtitle?.toString())
        assertFalse(RedEyeState.isKeepScreenOn(app))

        val startedIntent = shadowOf(app).nextStartedService
        assertNotNull("Tile tap 1 should start RedEyeService", startedIntent)
        assertEquals(RedEyeService::class.java.name, startedIntent.component?.className)
        assertEquals(RedEyeService.ACTION_START, startedIntent.action)
        RedEyeState.setAwake(app, true)

        // Step 2: Kernel Awake -> Kernel + Screen
        tileService.onClick()
        assertEquals(Tile.STATE_ACTIVE, tileService.qsTile.state)
        assertEquals("Kernel + Screen", tileService.qsTile.subtitle?.toString())
        assertTrue(RedEyeState.isKeepScreenOn(app))

        val keepScreenIntent = shadowOf(app).nextStartedService
        assertNotNull("Tile tap 2 should update Keep Screen On", keepScreenIntent)
        assertEquals(RedEyeService.ACTION_UPDATE_KEEP_SCREEN_ON, keepScreenIntent.action)

        // Step 3: Kernel + Screen -> Off
        tileService.onClick()
        assertEquals(Tile.STATE_INACTIVE, tileService.qsTile.state)
        assertEquals("Sleep Enabled", tileService.qsTile.subtitle?.toString())
        assertFalse(RedEyeState.isKeepScreenOn(app))

        val stoppedIntent = shadowOf(app).nextStoppedService
        assertNotNull("Tile tap 3 should stop RedEyeService", stoppedIntent)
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
    fun powerKeyDeviceScannerSelectsDedicatedPmicAndRejectsXiaomiTouchscreen() {
        val sampleGetEventP = """
            add device 1: /dev/input/event0
              name:     "xiaomi-touch"
              events:
                KEY (0001): 0074  008f  014a
                ABS (0003): 002f  : value 0, min 0, max 9, fuzz 0, flat 0, resolution 0
                            0035  : value 0, min 0, max 1280, fuzz 0, flat 0, resolution 0
              input props:
                INPUT_PROP_DIRECT
            add device 2: /dev/input/event1
              name:     "pmic_pwrkey"
              events:
                KEY (0001): 0074
              input props:
                <none>
            add device 3: /dev/input/event2
              name:     "pmic_resin"
              events:
                KEY (0001): 0072
              input props:
                <none>
            add device 4: /dev/input/event3
              name:     "gpio-keys"
              events:
                KEY (0001): 0073  0074
              input props:
                <none>
            add device 5: /dev/input/event4
              name:     "uinput-goodix"
              events:
                KEY (0001): 0074
              input props:
                <none>
            add device 6: /dev/input/event10
              name:     "redeye_pwr_passthrough"
              events:
                KEY (0001): 0074
              input props:
                <none>
        """.trimIndent()

        val parsed = PowerKeyDeviceScanner.parseGetEventCapabilities(sampleGetEventP)
        assertEquals(6, parsed.size)

        val selected = PowerKeyDeviceScanner.selectSafePowerKeyDevices(parsed)
        assertEquals(listOf("/dev/input/event1"), selected.map { it.path })

        // Verify touchscreen, fingerprint uinput, and RedEye's own uinput passthrough are rejected even without pmic_pwrkey
        val withoutPmic = parsed.filterNot { it.path == "/dev/input/event1" }
        val fallbackSelected = PowerKeyDeviceScanner.selectSafePowerKeyDevices(withoutPmic)
        assertEquals(listOf("/dev/input/event3"), fallbackSelected.map { it.path })

        // Verify auxiliary hardware button nodes (pmic_resin VolDown, gpio-keys VolUp) are selected
        // for read-only chord observation while grabbed pmic_pwrkey, touchscreen, and uinput are excluded.
        val auxSelected = PowerKeyDeviceScanner.selectAuxiliaryKeyDevices(parsed, setOf("/dev/input/event1"))
        assertEquals(listOf("/dev/input/event2", "/dev/input/event3"), auxSelected.map { it.path })

        assertTrue(PowerKeyDeviceScanner.isOtherPhysicalButton(PowerKeyDeviceScanner.KEY_VOLUMEDOWN))
        assertTrue(PowerKeyDeviceScanner.isOtherPhysicalButton(PowerKeyDeviceScanner.KEY_VOLUMEUP))
        assertTrue(PowerKeyDeviceScanner.isOtherPhysicalButton(212)) // KEY_CAMERA
        assertFalse(PowerKeyDeviceScanner.isOtherPhysicalButton(PowerKeyDeviceScanner.KEY_POWER))
        assertFalse(PowerKeyDeviceScanner.isOtherPhysicalButton(0x14a)) // BTN_TOUCH
        assertFalse(PowerKeyDeviceScanner.isOtherPhysicalButton(0x145)) // BTN_TOOL_FINGER

        assertEquals(
            PowerKeyDeviceScanner.KEY_VOLUMEDOWN to true,
            PowerKeyDeviceScanner.parseGetEventKeyLine("/dev/input/event2: 0001 0072 00000001")
        )
        assertEquals(
            PowerKeyDeviceScanner.KEY_VOLUMEUP to false,
            PowerKeyDeviceScanner.parseGetEventKeyLine("/dev/input/event3: EV_KEY KEY_VOLUMEUP UP")
        )
        assertEquals(
            212 to true,
            PowerKeyDeviceScanner.parseGetEventKeyLine("/dev/input/event5: 0001 00d4 00000001")
        )
        assertNull(PowerKeyDeviceScanner.parseGetEventKeyLine("/dev/input/event2: 0001 0072 00000002"))
        assertNull(PowerKeyDeviceScanner.parseGetEventKeyLine("/dev/input/event0: 0003 0035 00000200"))
    }

    @Test
    fun powerKeyStateMachineRemapsOnlyStandaloneShortClickAndForwardsChordsAndLongPress() {
        val sm = PowerKeyChordStateMachine()

        // 1. Standalone short Power press -> NOT forwarded to OS, blanks after post-release grace window
        val d1Down = sm.onPowerKey(isDown = true, nowMs = 1000L, isDisplayBlanked = false)
        assertNotNull("Expected hold-passthrough timer armed on Power DOWN", d1Down.scheduleHoldPassthroughSeq)
        assertFalse("Standalone Power DOWN must not immediately forward to OS", d1Down.emitOsPowerDown)
        val d1Up = sm.onPowerKey(isDown = false, nowMs = 1120L, isDisplayBlanked = false)
        assertTrue(d1Up.cancelHoldPassthrough)
        assertFalse(d1Up.emitOsPowerUp)
        assertNotNull("Expected standalone short Power press to schedule blank", d1Up.scheduleShortBlankSeq)
        assertTrue(sm.onShortBlankTimerFired(d1Up.scheduleShortBlankSeq!!, nowMs = 1230L, isDisplayBlanked = false))

        // 2. VolDown held first, then Power -> immediately forwards KEY_POWER DOWN & UP to OS (native screenshot animation), NO blank
        val v2Down = sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = true, fromExternal = false, nowMs = 2000L, isDisplayBlanked = false)
        assertFalse(v2Down.emitOsPowerDown)
        val p2Down = sm.onPowerKey(isDown = true, nowMs = 2040L, isDisplayBlanked = false)
        assertTrue("VolDown + Power must immediately emit OS KEY_POWER DOWN", p2Down.emitOsPowerDown)
        assertNull("Should not arm hold timer when already forwarded as chord", p2Down.scheduleHoldPassthroughSeq)
        val p2Up = sm.onPowerKey(isDown = false, nowMs = 2150L, isDisplayBlanked = false)
        assertTrue("Releasing chorded Power must emit OS KEY_POWER UP immediately", p2Up.emitOsPowerUp)
        assertNull("Must NOT blank screen after VolDown + Power chord", p2Up.scheduleShortBlankSeq)
        sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = false, fromExternal = false, nowMs = 2180L, isDisplayBlanked = false)

        // 3. Power pressed first, then VolDown -> cancels hold timer, immediately forwards KEY_POWER DOWN & UP to OS, NO blank
        val p3Down = sm.onPowerKey(isDown = true, nowMs = 3000L, isDisplayBlanked = false)
        assertNotNull(p3Down.scheduleHoldPassthroughSeq)
        assertFalse(p3Down.emitOsPowerDown)
        val v3Down = sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = true, fromExternal = false, nowMs = 3050L, isDisplayBlanked = false)
        assertTrue(v3Down.cancelHoldPassthrough)
        assertTrue("Power then VolDown must immediately emit OS KEY_POWER DOWN", v3Down.emitOsPowerDown)
        // Duplicate external getevent stream must NOT emit a second DOWN
        val v3Ext = sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = true, fromExternal = true, nowMs = 3060L, isDisplayBlanked = false)
        assertFalse(v3Ext.emitOsPowerDown)
        val p3Up = sm.onPowerKey(isDown = false, nowMs = 3160L, isDisplayBlanked = false)
        assertTrue(p3Up.emitOsPowerUp)
        assertNull("Must NOT blank screen after Power + VolDown chord", p3Up.scheduleShortBlankSeq)
        sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = false, fromExternal = false, nowMs = 3190L, isDisplayBlanked = false)
        sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = false, fromExternal = true, nowMs = 3195L, isDisplayBlanked = false)

        // 4. Staggered screenshot: Power released 50ms BEFORE VolDown arrives (within grace window) -> cancels blank & pulses OS KEY_POWER
        sm.onPowerKey(isDown = true, nowMs = 4000L, isDisplayBlanked = false)
        val p4Up = sm.onPowerKey(isDown = false, nowMs = 4070L, isDisplayBlanked = false)
        assertNotNull(p4Up.scheduleShortBlankSeq)
        val v4Late = sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = true, fromExternal = false, nowMs = 4120L, isDisplayBlanked = false)
        assertTrue("Late VolDown within grace window must cancel pending blank", v4Late.cancelPendingBlank)
        assertTrue("Late VolDown within grace window must pulse OS KEY_POWER for native combo", v4Late.emitOsPowerPulse)
        assertFalse("Cancelled blank timer must not fire", sm.onShortBlankTimerFired(p4Up.scheduleShortBlankSeq!!, nowMs = 4200L, isDisplayBlanked = false))
        sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = false, fromExternal = false, nowMs = 4230L, isDisplayBlanked = false)

        // 5. Long press Power alone (released early at 500ms after 260ms hold passthrough) -> delays OS UP so OS/Tasker sees >=600ms long press (never sleeps)
        val p5Down = sm.onPowerKey(isDown = true, nowMs = 5000L, isDisplayBlanked = false)
        val holdSeq5 = p5Down.scheduleHoldPassthroughSeq!!
        val holdFired5 = sm.onHoldPassthroughTimerFired(holdSeq5, nowMs = 5260L)
        assertTrue("Holding Power past 260ms must emit OS KEY_POWER DOWN", holdFired5.emitOsPowerDown)
        val p5EarlyUp = sm.onPowerKey(isDown = false, nowMs = 5500L, isDisplayBlanked = false)
        assertFalse("Early release after hold passthrough must delay OS UP so Android doesn't sleep", p5EarlyUp.emitOsPowerUp)
        assertEquals(360L, p5EarlyUp.scheduleOsPowerUpDelayMs)
        assertNotNull(p5EarlyUp.scheduleOsPowerUpSeq)
        assertNull("Long press must NEVER blank screen", p5EarlyUp.scheduleShortBlankSeq)
        assertTrue(sm.onDelayedOsPowerUpTimerFired(p5EarlyUp.scheduleOsPowerUpSeq!!))

        // 6. Very long press Power alone (held 1200ms) -> emits OS UP immediately on release
        val p6Down = sm.onPowerKey(isDown = true, nowMs = 7000L, isDisplayBlanked = false)
        assertTrue(sm.onHoldPassthroughTimerFired(p6Down.scheduleHoldPassthroughSeq!!, nowMs = 7260L).emitOsPowerDown)
        val p6Up = sm.onPowerKey(isDown = false, nowMs = 8200L, isDisplayBlanked = false)
        assertTrue("Release after >=600ms OS hold should emit OS KEY_POWER UP immediately", p6Up.emitOsPowerUp)
        assertNull(p6Up.scheduleOsPowerUpDelayMs)
        assertNull(p6Up.scheduleShortBlankSeq)

        // 7. Power + VolUp or Power + arbitrary hardware button (KEY_CAMERA) -> forwards to OS, no blank
        sm.onPowerKey(isDown = true, nowMs = 9000L, isDisplayBlanked = false)
        val vu7 = sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEUP, isDown = true, fromExternal = false, nowMs = 9040L, isDisplayBlanked = false)
        assertTrue(vu7.emitOsPowerDown)
        val p7Up = sm.onPowerKey(isDown = false, nowMs = 9150L, isDisplayBlanked = false)
        assertTrue(p7Up.emitOsPowerUp)
        assertNull(p7Up.scheduleShortBlankSeq)
        sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEUP, isDown = false, fromExternal = false, nowMs = 9180L, isDisplayBlanked = false)

        sm.onOtherKey(212, isDown = true, fromExternal = false, nowMs = 10_000L, isDisplayBlanked = false) // KEY_CAMERA
        val p8Down = sm.onPowerKey(isDown = true, nowMs = 10_030L, isDisplayBlanked = false)
        assertTrue(p8Down.emitOsPowerDown)
        val p8Up = sm.onPowerKey(isDown = false, nowMs = 10_120L, isDisplayBlanked = false)
        assertTrue(p8Up.emitOsPowerUp)
        assertNull(p8Up.scheduleShortBlankSeq)
        sm.onOtherKey(212, isDown = false, fromExternal = false, nowMs = 10_160L, isDisplayBlanked = false)

        // 8. Touchscreen BTN_TOUCH (0x14a) during Power press must NOT forward Power or suppress blanking
        sm.onOtherKey(0x14a, isDown = true, fromExternal = false, nowMs = 11_000L, isDisplayBlanked = false)
        val p9Down = sm.onPowerKey(isDown = true, nowMs = 11_020L, isDisplayBlanked = false)
        assertFalse(p9Down.emitOsPowerDown)
        val p9Up = sm.onPowerKey(isDown = false, nowMs = 11_100L, isDisplayBlanked = false)
        assertNotNull("Touchscreen contact must not block standalone Power blank", p9Up.scheduleShortBlankSeq)
        assertTrue(sm.onShortBlankTimerFired(p9Up.scheduleShortBlankSeq!!, nowMs = 11_210L, isDisplayBlanked = false))
        sm.onOtherKey(0x14a, isDown = false, fromExternal = false, nowMs = 11_250L, isDisplayBlanked = false)

        // 9. While display is already blanked, Power ALWAYS wakes even if another key is held
        sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = true, fromExternal = true, nowMs = 12_000L, isDisplayBlanked = true)
        val wakeDecision = sm.onPowerKey(isDown = true, nowMs = 12_050L, isDisplayBlanked = true)
        assertTrue("Power must always wake a blanked display", wakeDecision.triggerPowerWake)
        assertFalse(wakeDecision.emitOsPowerDown)
        assertNull(sm.onPowerKey(isDown = false, nowMs = 12_150L, isDisplayBlanked = false).scheduleShortBlankSeq)
        sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = false, fromExternal = true, nowMs = 12_180L, isDisplayBlanked = false)

        // 10. Pre-press grace window: VolDown released 40ms before Power suppresses blank without forwarding short press to OS
        sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = true, fromExternal = false, nowMs = 20_000L, isDisplayBlanked = false)
        sm.onOtherKey(PowerKeyDeviceScanner.KEY_VOLUMEDOWN, isDown = false, fromExternal = false, nowMs = 20_060L, isDisplayBlanked = false)
        val p10Down = sm.onPowerKey(isDown = true, nowMs = 20_100L, isDisplayBlanked = false)
        assertFalse("Must not forward standalone Power to OS after VolDown already released", p10Down.emitOsPowerDown)
        assertNull("Power pressed 40ms after VolDown release should not blank", sm.onPowerKey(isDown = false, nowMs = 20_180L, isDisplayBlanked = false).scheduleShortBlankSeq)

        sm.onPowerKey(isDown = true, nowMs = 20_400L, isDisplayBlanked = false)
        val p11Up = sm.onPowerKey(isDown = false, nowMs = 20_480L, isDisplayBlanked = false)
        assertNotNull("Standalone Power 340ms after VolDown release should blank normally", p11Up.scheduleShortBlankSeq)
        assertTrue(sm.onShortBlankTimerFired(p11Up.scheduleShortBlankSeq!!, nowMs = 20_600L, isDisplayBlanked = false))
    }

    @Test
    fun rawInputEventParserDecodes64BitAnd32BitStructs() {
        // 64-bit struct input_event (24 bytes): type=1 (EV_KEY), code=116 (0x0074 KEY_POWER), value=1 (DOWN)
        val buf64 = ByteArray(24)
        buf64[16] = 0x01; buf64[17] = 0x00
        buf64[18] = 0x74; buf64[19] = 0x00
        buf64[20] = 0x01; buf64[21] = 0x00; buf64[22] = 0x00; buf64[23] = 0x00
        val ev64 = PowerKeyDeviceScanner.parseRawInputEvent(buf64, 0, is64Bit = true)
        assertEquals(RawInputEvent(1, 116, 1), ev64)

        // 32-bit struct input_event (16 bytes): type=1 (EV_KEY), code=116 (KEY_POWER), value=0 (UP)
        val buf32 = ByteArray(16)
        buf32[8] = 0x01; buf32[9] = 0x00
        buf32[10] = 0x74; buf32[11] = 0x00
        buf32[12] = 0x00; buf32[13] = 0x00; buf32[14] = 0x00; buf32[15] = 0x00
        val ev32 = PowerKeyDeviceScanner.parseRawInputEvent(buf32, 0, is64Bit = false)
        assertEquals(RawInputEvent(1, 116, 0), ev32)
    }

    @Test
    fun powerKeyCallbacksBlankAndWakeDisplayAndHandoffOnRealSystemSleep() {
        fakeBackend.binderAlive = true
        fakeBackend.permissionGranted = true

        val startIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_START
        }
        val controller = Robolectric.buildService(RedEyeService::class.java, startIntent)
            .create()
            .startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(RedEyeState.isPowerKeyGrabbed)
        assertEquals(1, fakeService.startPowerKeyGrabCalls)

        // Short Power click while RedEye is ON -> blanks hardware display without sleeping
        fakeService.registeredCallback?.onPowerKeyBlankRequest()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(RedEyeState.isDisplayBlanked)
        assertEquals(listOf(false), fakeService.displayPowerCalls)

        // Second Power click -> wakes hardware display
        fakeService.registeredCallback?.onPowerKeyWakeRequest()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(RedEyeState.isDisplayBlanked)

        // If phone enters real OS sleep (e.g. timeout), release EVIOCGRAB so physical Power wakes OS
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(RedEyeState.isPowerKeyGrabbed)
        assertEquals(1, fakeService.stopPowerKeyGrabCalls)

        // When OS wakes back up while RedEye is still ON, re-acquire EVIOCGRAB
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(RedEyeState.isPowerKeyGrabbed)
        assertEquals(2, fakeService.startPowerKeyGrabCalls)

        controller.destroy()
        assertFalse(RedEyeState.isPowerKeyGrabbed)
    }

    @Test
    fun appWidgetProviderCyclesThreeModesAndBuildsRemoteViews() {
        val provider = RedEyeAppWidgetProvider()

        // Step 1: Off -> Kernel Awake
        provider.onReceive(app, Intent(app, RedEyeAppWidgetProvider::class.java).apply {
            action = RedEyeAppWidgetProvider.ACTION_TOGGLE
        })
        val started = shadowOf(app).nextStartedService
        assertNotNull("Expected widget tap 1 to start RedEyeService", started)
        assertEquals(RedEyeService.ACTION_START, started.action)
        assertFalse(RedEyeState.isKeepScreenOn(app))
        RedEyeState.setAwake(app, true)

        // Step 2: Kernel Awake -> Kernel + Screen
        provider.onReceive(app, Intent(app, RedEyeAppWidgetProvider::class.java).apply {
            action = RedEyeAppWidgetProvider.ACTION_TOGGLE
        })
        val screenOnIntent = shadowOf(app).nextStartedService
        assertNotNull("Expected widget tap 2 to enable Keep Screen On", screenOnIntent)
        assertEquals(RedEyeService.ACTION_UPDATE_KEEP_SCREEN_ON, screenOnIntent.action)
        assertTrue(RedEyeState.isKeepScreenOn(app))

        // Step 3: Kernel + Screen -> Off
        provider.onReceive(app, Intent(app, RedEyeAppWidgetProvider::class.java).apply {
            action = RedEyeAppWidgetProvider.ACTION_TOGGLE
        })
        val stopped = shadowOf(app).nextStoppedService
        assertNotNull("Expected widget tap 3 to stop RedEyeService", stopped)
        assertFalse(RedEyeState.isKeepScreenOn(app))

        // Verify RemoteViews inflate cleanly in all 3 modes
        val sleepViews = RedEyeAppWidgetProvider.buildRemoteViews(app, awake = false, keepScreenOn = false)
        assertEquals("Sleep Enabled", sleepViews.apply(app, android.widget.FrameLayout(app)).findViewById<android.widget.TextView>(R.id.widget_status).text.toString())

        val kernelViews = RedEyeAppWidgetProvider.buildRemoteViews(app, awake = true, keepScreenOn = false)
        assertEquals("Kernel Awake", kernelViews.apply(app, android.widget.FrameLayout(app)).findViewById<android.widget.TextView>(R.id.widget_status).text.toString())

        val screenViews = RedEyeAppWidgetProvider.buildRemoteViews(app, awake = true, keepScreenOn = true)
        assertEquals("Kernel + Screen", screenViews.apply(app, android.widget.FrameLayout(app)).findViewById<android.widget.TextView>(R.id.widget_status).text.toString())
    }

    @Test
    fun mainActivityAutoPromptsQuickSettingsTileOnce() {
        assertFalse(RedEyeState.wasTileAutoPrompted(app))
        Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertTrue("Expected first launch to auto-prompt QS tile once", RedEyeState.wasTileAutoPrompted(app))
    }

    @Test
    fun persistentServiceRecoversFromUnexpectedDestroyAndStickyRestartWhileAwakeDesired() {
        fakeBackend.binderAlive = true
        fakeBackend.permissionGranted = true

        val startIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_START
        }
        val controller = Robolectric.buildService(RedEyeService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        assertTrue(RedEyeState.isAwakeDesired(app))

        // Task swipe keeps awakeDesired=true and never shuts off Shizuku
        controller.get().onTaskRemoved(Intent())
        assertTrue(RedEyeState.isAwakeDesired(app))
        assertEquals(0, fakeService.enableDozeCalls)

        // Unexpected OS kill (onDestroy without ACTION_STOP) preserves awakeDesired and does not disable Shizuku Doze
        controller.destroy()
        assertTrue("Unexpected kill must keep awakeDesired=true for recovery", RedEyeState.isAwakeDesired(app))
        assertEquals("Unexpected kill must not call enableDoze", 0, fakeService.enableDozeCalls)

        // START_STICKY null-intent restart brings RedEyeService right back up
        val restarted = Robolectric.buildService(RedEyeService::class.java, null)
            .create()
            .startCommand(0, 2)
        assertTrue("START_STICKY restart should restore awake state", RedEyeState.isAwake)
        assertNotNull(shadowOf(restarted.get()).lastForegroundNotification)

        // Recovery receiver ensures service when awakeDesired=true
        RedEyeRecoveryReceiver().onReceive(app, Intent(RedEyeService.ACTION_ENSURE_SERVICE))
        val ensured = shadowOf(app).nextStartedService
        assertNotNull(ensured)
        assertEquals(RedEyeService.ACTION_ENSURE_SERVICE, ensured.action)

        // Explicit ACTION_STOP clears awakeDesired and shuts down Shizuku cleanly
        restarted.get().onStartCommand(
            Intent(app, RedEyeService::class.java).apply { action = RedEyeService.ACTION_STOP },
            0,
            3
        )
        assertFalse(RedEyeState.isAwakeDesired(app))
        assertFalse(RedEyeState.isAwake)
        assertEquals(1, fakeService.enableDozeCalls)
    }

    @Test
    fun uinputEmitterFormatsValidRegisterAndInjectCommands() {
        assertTrue(UinputPowerEmitter.REGISTER_COMMAND.contains("\"name\":\"redeye_pwr_passthrough\""))
        assertTrue(UinputPowerEmitter.REGISTER_COMMAND.contains("\"type\":101,\"data\":[116]"))
        assertTrue(UinputPowerEmitter.INJECT_POWER_DOWN.contains("[1,116,1,0,0,0]"))
        assertTrue(UinputPowerEmitter.INJECT_POWER_UP.contains("[1,116,0,0,0,0]"))
    }

    @Test
    fun shizukuServiceSanitizesPackageName() {
        assertEquals("com.iolmoapp.redeye", RedEyeShizukuService.sanitizePackageName("com.iolmoapp.redeye"))
        assertNull(RedEyeShizukuService.sanitizePackageName(null))
        assertNull(RedEyeShizukuService.sanitizePackageName(""))
        assertNull(RedEyeShizukuService.sanitizePackageName("com.iolmoapp.redeye; rm -rf /"))
        assertNull(RedEyeShizukuService.sanitizePackageName("invalid"))
    }

    @Test
    fun ensureServiceStartedAsFgsWhileOffPromotesBeforeStoppingToPreventCrash() {
        RedEyeState.setAwakeDesired(app, false)
        val ensureIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_ENSURE_SERVICE
            putExtra(RedEyeService.EXTRA_STARTED_AS_FGS, true)
        }
        val controller = Robolectric.buildService(RedEyeService::class.java, ensureIntent)
            .create()
            .startCommand(0, 1)

        val shadowService = shadowOf(controller.get())
        // stopForeground(STOP_FOREGROUND_REMOVE) clears lastForegroundNotification in Robolectric;
        // isForegroundStopped == true proves startForeground() succeeded before stopForegroundNotification().
        assertTrue(
            "Expected startForeground() -> stopForeground() before stopSelf() to satisfy Android FGS contract",
            shadowService.isForegroundStopped
        )
        assertTrue("Expected service to stop itself when awakeDesired is false", shadowService.isStoppedBySelf)
        assertFalse("Expected RedEye to remain asleep", RedEyeState.isAwake)

        // Contrast: non-FGS ensure intent while OFF stops without entering foreground.
        val nonFgsIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_ENSURE_SERVICE
            putExtra(RedEyeService.EXTRA_STARTED_AS_FGS, false)
        }
        val nonFgsController = Robolectric.buildService(RedEyeService::class.java, nonFgsIntent)
            .create()
            .startCommand(0, 2)
        val nonFgsShadow = shadowOf(nonFgsController.get())
        assertFalse("Non-FGS stop should not enter foreground unnecessarily", nonFgsShadow.isForegroundStopped)
        assertTrue(nonFgsShadow.isStoppedBySelf)
    }

    @Test
    fun stopCancelsPendingRecoveryAlarmAndBatchesExemptionCommand() {
        val startIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_START
        }
        val controller = Robolectric.buildService(RedEyeService::class.java, startIntent)
            .create()
            .startCommand(0, 1)
        // Simulate task swipe scheduling a recovery alarm, then user stopping before it fires.
        controller.get().onTaskRemoved(Intent())
        val alarmManager = app.getSystemService(android.app.AlarmManager::class.java)
        val shadowAlarm = shadowOf(alarmManager)
        assertFalse("Expected recovery alarm scheduled on task removal", shadowAlarm.scheduledAlarms.isEmpty())

        controller.get().onStartCommand(
            Intent(app, RedEyeService::class.java).apply { action = RedEyeService.ACTION_STOP },
            0,
            2
        )
        assertTrue("Expected pending recovery alarm cancelled on ACTION_STOP", shadowAlarm.scheduledAlarms.isEmpty())

        val cmd = RedEyeShizukuService.buildBatchedRollingExemptionCommand(
            listOf("com.iolmoapp.redeye", "moe.shizuku.privileged.api", "bad; rm -rf /", "com.iolmoapp.redeye"),
            300_000L
        )
        assertEquals(
            "cmd deviceidle tempwhitelist -d 300000 com.iolmoapp.redeye; am set-standby-bucket com.iolmoapp.redeye active; " +
                "cmd deviceidle tempwhitelist -d 300000 moe.shizuku.privileged.api; am set-standby-bucket moe.shizuku.privileged.api active",
            cmd
        )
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
        val displayPowerCalls = mutableListOf<Boolean>()
        val keepScreenOnCalls = mutableListOf<Boolean>()
        var enableDozeCalls = 0
        var dozeDisabled = false
        var displayPowerSupported = true
        var startVolumeMonitorCalls = 0
        var stopVolumeMonitorCalls = 0
        var startPowerKeyGrabCalls = 0
        var stopPowerKeyGrabCalls = 0
        var powerKeyGrabSupported = true
        var systemSleepResetCalls = 0
        var collapseStatusBarCalls = 0
        var unregisterClientCalls = 0
        var registeredToken: IBinder? = null
        var registeredCallback: IRedEyeShizukuCallback? = null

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

        override fun setDisplayPower(on: Boolean): Boolean {
            displayPowerCalls.add(on)
            return displayPowerSupported
        }

        override fun isDisplayPowerSupported(): Boolean = displayPowerSupported

        override fun registerClient(clientToken: IBinder?, callback: IRedEyeShizukuCallback?) {
            registeredToken = clientToken
            registeredCallback = callback
        }

        override fun unregisterClient() {
            unregisterClientCalls++
            registeredToken = null
            registeredCallback = null
        }

        override fun startVolumeKeyMonitor(): Boolean {
            startVolumeMonitorCalls++
            return true
        }

        override fun stopVolumeKeyMonitor() {
            stopVolumeMonitorCalls++
        }

        override fun notifySystemSleepReset() {
            systemSleepResetCalls++
        }

        override fun collapseStatusBar(): Boolean {
            collapseStatusBarCalls++
            return true
        }

        override fun startPowerKeyGrab(): Boolean {
            startPowerKeyGrabCalls++
            return powerKeyGrabSupported
        }

        override fun stopPowerKeyGrab() {
            stopPowerKeyGrabCalls++
        }

        override fun getPowerKeyGrabStatus(): String =
            if (powerKeyGrabSupported) "ok:/dev/input/event1" else "err:EACCES"

        override fun setKeepScreenOn(keepScreenOn: Boolean) {
            keepScreenOnCalls.add(keepScreenOn)
        }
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
        var bindCount = 0
        var unbindCount = 0

        private var onBinderReceived: (() -> Unit)? = null
        private var onBinderDead: (() -> Unit)? = null
        private var onPermissionResult: ((Int, Int) -> Unit)? = null
        private var onDisconnectedCallback: (() -> Unit)? = null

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
            bindCount++
            onDisconnectedCallback = onDisconnected
            onConnected(service)
        }

        override fun unbindUserService(packageName: String, remove: Boolean) {
            unbindCount++
        }

        fun dispatchBinderReceived() {
            onBinderReceived?.invoke()
        }

        fun dispatchDisconnected() {
            onDisconnectedCallback?.invoke()
        }

        fun dispatchPermissionResult(code: Int, result: Int) {
            onPermissionResult?.invoke(code, result)
        }
    }
}
