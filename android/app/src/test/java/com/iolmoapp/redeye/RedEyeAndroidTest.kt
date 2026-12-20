package com.iolmoapp.redeye

import android.app.Application
import android.content.Intent
import android.service.quicksettings.Tile
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RedEyeAndroidTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        RedEyeState.resetForTest()
        RedEyeState.setTileAdded(app, false)
        ShadowPowerManager.reset()
    }

    @Test
    fun serviceAcquiresAndReleasesWakeLocksWithNotification() {
        val startIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_START
        }
        val controller = Robolectric.buildService(RedEyeService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        assertTrue("Expected awake state after service start", RedEyeState.isAwake)

        val wakeLock = ShadowPowerManager.getLatestWakeLock()
        assertNotNull("Expected WakeLock to be created", wakeLock)
        assertTrue("Expected WakeLock to be held", wakeLock!!.isHeld)

        val shadowService = shadowOf(controller.get())
        val notification = shadowService.lastForegroundNotification
        assertNotNull("Expected foreground notification", notification)
        assertTrue("Expected Turn Off action on notification", (notification.actions?.size ?: 0) >= 1)

        val stopIntent = Intent(app, RedEyeService::class.java).apply {
            action = RedEyeService.ACTION_STOP
        }
        controller.get().onStartCommand(stopIntent, 0, 2)

        assertFalse("Expected sleep enabled after ACTION_STOP", RedEyeState.isAwake)
        assertFalse("Expected WakeLock to be released", wakeLock.isHeld)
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
    fun dashboardSwitchTogglesServiceAndWindowKeepScreenOn() {
        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .setup()
            .get()

        assertFalse(activity.toggleSwitch.isChecked)
        assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Click switch ON
        activity.toggleSwitch.performClick()
        val started = shadowOf(app).nextStartedService
        assertNotNull(started)
        assertEquals(RedEyeService.ACTION_START, started.action)

        RedEyeState.setAwake(app, true)
        assertTrue(activity.toggleSwitch.isChecked)
        assertTrue(
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        )

        // Click switch OFF
        activity.toggleSwitch.performClick()
        val stopped = shadowOf(app).nextStoppedService
        assertNotNull(stopped)

        RedEyeState.setAwake(app, false)
        assertFalse(activity.toggleSwitch.isChecked)
        assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
}
