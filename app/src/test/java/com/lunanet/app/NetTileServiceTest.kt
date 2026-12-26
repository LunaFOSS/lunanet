package com.lunanet.app

import android.app.Activity
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NetTileServiceTest {
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication
    private val tile = ComponentName("com.lunanet.app", NetTileService::class.java.name)

    @Before fun prepare() {
        runBlocking { withTimeout(10_000) { app.settings.filterNotNull().first() } }
        val cfg = initial()
        app.settings.value = cfg.commitMode(cfg.profiles.single(), ModeChoice(NetMode.FIREWALL))
        ShadowVpnService.setPrepareResult(null)
    }

    // Robolectric omits System UI's binder and only shadows the pre-34 launch API.
    private fun bindSystemUi(target: Any) {
        val binder = Class.forName("android.service.quicksettings.IQSService")
        val ui = Proxy.newProxyInstance(binder.classLoader, arrayOf(binder)) { _, method, args ->
            if (method.name == "startActivity") (args.last() as PendingIntent).send()
            null
        }
        ReflectionHelpers.setField(target, "mService", ui)
    }

    private fun <T> withTile(block: (NetTileService) -> T): T {
        val service = Robolectric.buildService(NetTileService::class.java).create().get()
        bindSystemUi(service)
        try {
            return block(service)
        } finally {
            // ShadowTileService doesn't inherit ShadowService in Robolectric 4.16.
            // Stop the subscription without triggering its broken onDestroy cast.
            service.onStopListening()
        }
    }

    @Test fun onlyAndroidCanBindAndTheConsentActivityIsPrivate() {
        val service = app.packageManager.getServiceInfo(tile, PackageManager.GET_META_DATA)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", service.permission)
        assertTrue(service.exported)
        assertTrue(service.metaData.getBoolean(TileService.META_DATA_TOGGLEABLE_TILE))
        val consent = app.packageManager.getActivityInfo(ComponentName(app, TileStartActivity::class.java), 0)
        assertFalse(consent.exported)
    }

    @Test fun visibleTileTracksTheServiceAndRefreshesAfterReopening() = withTile { service ->
        val view = requireNotNull(service.qsTile)
        bindSystemUi(view)
        fun check(phase: Phase, state: Int, label: String) {
            app.phase.value = phase
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(state, view.state)
            assertEquals("Luna Net", view.label)
            assertEquals(label, view.subtitle)
            assertEquals(label, view.stateDescription)
        }
        service.onStartListening()
        // A pre-existing tile doesn't get another onTileAdded after an update.
        assertEquals(TileSetup.State.ADDED, app.tileSetup.state.value)
        check(Phase.OFF, Tile.STATE_INACTIVE, "Off")
        check(Phase.STARTING, Tile.STATE_UNAVAILABLE, "Starting…")
        check(Phase.ON, Tile.STATE_ACTIVE, "On")
        check(Phase.ERROR, Tile.STATE_ACTIVE, "On · Error")
        check(Phase.STOPPING, Tile.STATE_UNAVAILABLE, "Stopping…")
        service.onStopListening()
        app.phase.value = Phase.OFF
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Stopping…", view.subtitle)
        service.onStartListening()
        check(Phase.OFF, Tile.STATE_INACTIVE, "Off")
    }

    @Test fun startsSavedPlanAfterUnlockAndStopsWithoutGuessingTheState() = withTile { service ->
        shadowOf(service).setLocked(true)
        service.onClick()
        assertFalse(service.isLocked)
        val start = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals(NetService::class.java.name, start.component?.className)
        assertNull(start.action)
        assertEquals(Phase.OFF, app.phase.value)
        for (phase in listOf(Phase.STARTING, Phase.STOPPING)) {
            app.phase.value = phase
            service.onClick()
            assertNull(shadowOf(app).nextStartedService)
        }
        for (phase in listOf(Phase.ON, Phase.ERROR)) {
            app.phase.value = phase
            service.onClick()
            assertEquals(NetService.STOP, shadowOf(app).nextStartedService.action)
            assertEquals(phase, app.phase.value)
        }
    }

    @Test fun setupAndSensitiveDecisionsOpenLunaNet() = withTile { service ->
        fun opensHome() {
            service.onClick()
            assertEquals(MainActivity::class.java.name, shadowOf(app).nextStartedActivity.component?.className)
            assertNull(shadowOf(app).nextStartedService)
        }
        val cfg = requireNotNull(app.settings.value)
        app.settings.value = initial()
        opensHome()
        app.settings.value = cfg.change("lock" to true)
        opensHome()
        app.phase.value = Phase.ON
        opensHome()
        app.settings.value = cfg
        app.alwaysOn.value = true
        opensHome()
        app.alwaysOn.value = false
        app.lockdown.value = true
        opensHome()
    }

    @Test fun vpnConsentStartsOnlyTheSameProfileAndHonorsCancellation() {
        fun consent(approved: Boolean, changed: Boolean) {
            val request = Intent("test.vpn.CONSENT")
            ShadowVpnService.setPrepareResult(request)
            val launch = withTile { service ->
                service.onClick()
                requireNotNull(shadowOf(app).nextStartedActivity)
            }
            assertEquals(TileStartActivity::class.java.name, launch.component?.className)
            val controller = Robolectric.buildActivity(TileStartActivity::class.java, launch).setup()
            try {
                val activity = controller.get()
                assertEquals(request.action, shadowOf(activity).nextStartedActivityForResult.intent.action)
                assertNull(shadowOf(app).nextStartedService)
                if (approved) ShadowVpnService.setPrepareResult(null)
                if (changed) {
                    val cfg = initial()
                    app.settings.value = cfg.commitMode(cfg.profiles.single(), ModeChoice(NetMode.FIREWALL))
                }
                shadowOf(activity).receiveResult(request, if (approved) Activity.RESULT_OK else Activity.RESULT_CANCELED, null)
                val start = shadowOf(app).nextStartedService
                if (approved && !changed) assertEquals(NetService::class.java.name, start.component?.className)
                else assertNull(start)
                assertTrue(activity.isFinishing)
            } finally {
                controller.pause().stop().destroy()
            }
        }
        consent(false, false)
        consent(true, false)
        consent(true, true)
    }
}
