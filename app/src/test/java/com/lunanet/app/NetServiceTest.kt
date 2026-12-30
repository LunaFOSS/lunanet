package com.lunanet.app

import android.app.AppOpsManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.os.Looper
import android.os.Process
import android.provider.Settings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NetServiceTest {
    @Before fun prepareRecovery() {
        val app = RuntimeEnvironment.getApplication() as NetApplication
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 17)
        app.vault.useTestKey()
        assertNull(app.vault.read("update-session"))
    }

    @Test fun triggerReadingsAloneDoNotReplaceTheEngineNetwork() {
        val network = doc("network" to "wifi", "handle" to "7", "metered" to false, "roaming" to false,
            "trusted" to doc("lab" to "match"))
        val observed = network.change("wifiEvidence" to doc("ssid" to "Lab"),
            "foreground" to JSONArray(listOf("example.reader")), "backgroundApps" to JSONArray(),
            "screenOn" to true, "locked" to false, "charging" to true)
        val expected = network.toString()
        assertEquals(expected, observed.routingEnvironment().toString())
        assertTrue(observed.has("foreground"))
        assertNotEquals(expected, observed.change("trusted" to doc("lab" to "unknown")).routingEnvironment().toString())
        assertNotEquals(expected, observed.change("metered" to true).routingEnvironment().toString())
    }

    @Suppress("DEPRECATION")
    @Test fun rulesObserveOnlySelectedAppsWithBothPermissions() {
        val app = RuntimeEnvironment.getApplication() as NetApplication
        val cfg = runBlocking { withTimeout(10_000) { app.settings.filterNotNull().first() } }
        val ops = shadowOf(app.getSystemService(AppOpsManager::class.java))
        fun permission(mode: Int) = ops.setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.packageName, mode)
        val usage = shadowOf(app.getSystemService(UsageStatsManager::class.java))
        val now = System.currentTimeMillis()
        val pkg = "example.player"
        val rule = newRule().change("observedApp" to pkg, "observedPhase" to "foreground")
        val profile = cfg.profiles.single().change("rules" to JSONArray().put(rule)
            .put(rule.change("observedApp" to "example.unseen"))
            .put(rule.change("observedApp" to "example.expired", "expires" to now - 10_000))
            .put(rule.change("observedApp" to "example.disabled", "enabled" to false)))
        fun sample() = app.deviceReadings.sample(profile.observedApps()).optJSONObject("appForeground")
        usage.addEvent(pkg, now - 1000, UsageEvents.Event.ACTIVITY_RESUMED)
        usage.addEvent("example.disabled", now - 500, UsageEvents.Event.ACTIVITY_RESUMED)
        usage.addEvent("example.expired", now - 250, UsageEvents.Event.ACTIVITY_RESUMED)
        permission(AppOpsManager.MODE_ALLOWED)
        assertNull(sample())
        app.settings.value = cfg.change("importance" to true)
        val allowed = requireNotNull(sample())
        assertEquals(setOf(pkg), allowed.keys().asSequence().toSet())
        assertTrue(allowed.getBoolean(pkg))
        permission(AppOpsManager.MODE_IGNORED)
        assertNull(sample())
        usage.addEvent(pkg, now - 100, UsageEvents.Event.ACTIVITY_PAUSED)
        permission(AppOpsManager.MODE_ALLOWED)
        assertFalse(sample()!!.getBoolean(pkg))
    }

    @Suppress("DEPRECATION")
    @Test fun restoringUsageAccessRefreshesForegroundTriggersImmediately() {
        val app = RuntimeEnvironment.getApplication() as NetApplication
        val ops = shadowOf(app.getSystemService(AppOpsManager::class.java))
        fun permission(mode: Int) = ops.setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.packageName, mode)
        val usage = shadowOf(app.getSystemService(UsageStatsManager::class.java))
        val now = System.currentTimeMillis()
        val pkg = "example.reader"
        val cfg = initial().change("automatic" to true, "importance" to true)
            .replace(AUTOMATIONS, doc("id" to newId(), "enabled" to true, "foreground" to pkg))
        fun sample() = Doc().withTriggerReadings(app, cfg)
        permission(AppOpsManager.MODE_ALLOWED)
        usage.addEvent(pkg, now - 1000, UsageEvents.Event.ACTIVITY_RESUMED)
        assertEquals(listOf(pkg), sample().values("foreground"))
        permission(AppOpsManager.MODE_IGNORED)
        assertFalse(sample().has("foreground"))
        usage.addEvent(pkg, now - 100, UsageEvents.Event.ACTIVITY_PAUSED)
        permission(AppOpsManager.MODE_ALLOWED)
        assertEquals(listOf(pkg), sample().values("backgroundApps"))
    }

    private suspend fun assertSessionSaved(app: NetApplication) {
        withTimeout(5_000) {
            while (app.vault.read("update-session") == null) delay(10)
        }
        val session = Doc(requireNotNull(app.vault.read("update-session")))
        assertEquals(17, session.getInt("boot"))
        assertEquals(Process.myPid(), session.getInt("pid"))
    }

    @Test fun repeatedStopDuringStartupShutsDownBeforeDestroy() = checkShutdown { service ->
        val stop = Intent(service, NetService::class.java).setAction(NetService.STOP)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(stop, 0, 2))
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(stop, 0, 3))
    }

    @Test fun revocationFromAnotherThreadShutsDownBeforeDestroy() = checkShutdown { service ->
        withContext(Dispatchers.IO) { service.onRevoke() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun reconnectBeforeTheServiceIsUnbound() = runBlocking {
        val controller = Robolectric.buildService(NetService::class.java).create()
        val service = controller.get()
        val app = service.application as NetApplication
        try {
            repeat(2) { i ->
                val release = CountDownLatch(1)
                app.control.launch { release.await(10, TimeUnit.SECONDS) }
                fun start() {
                    assertEquals(Service.START_STICKY, service.onStartCommand(Intent(), 0, 2 * i + 1))
                    assertEquals(Phase.STARTING, app.phase.value)
                }
                fun stop() {
                    service.onStartCommand(Intent().setAction(NetService.STOP), 0, 2 * i + 2)
                }
                try {
                    if (i == 0) {
                        start()
                        assertSessionSaved(app)
                        stop()
                    } else synchronized(app.vault) {
                        // Hold the vault so Stop arrives before the session can reach disk.
                        start()
                        stop()
                    }
                } finally {
                    release.countDown()
                }
                withTimeout(10_000) { app.control.coroutineContext.job.children.toList().joinAll() }
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(Phase.OFF, app.phase.value)
                assertNull(app.vault.read("update-session"))
                withTimeout(10_000) { app.worker.coroutineContext.job.children.toList().joinAll() }
                assertNull(app.vault.read("update-session"))
            }
        } finally {
            controller.destroy()
        }
    }

    private fun checkShutdown(request: suspend (NetService) -> Unit) = runBlocking {
        val controller = Robolectric.buildService(NetService::class.java).create()
        val service = controller.get()
        val app = service.application as NetApplication
        val shadow = shadowOf(service)
        // Hold the serial controller so a stop can arrive before Android opens the VPN.
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        app.control.launch {
            ready.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        try {
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            assertEquals(Service.START_STICKY, service.onStartCommand(Intent(), 0, 1))
            assertEquals(Phase.STARTING, app.phase.value)
            assertSessionSaved(app)
            val notification = requireNotNull(shadow.lastForegroundNotification)
            assertEquals(CONNECTION_CHANNEL, notification.channelId)
            assertTrue(notification.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
            app.links.value = listOf(doc("State" to "Starting"))
            app.serviceFault.value = "Previous error"
            app.history.drain(eventPage(doc("id" to "sample", "status" to "active", "up" to 12)))
            withTimeout(10_000) { app.history.totals.first { it.up == 12L } }

            request(service)
            assertEquals(Phase.STOPPING, app.phase.value)
            assertFalse(shadow.isStoppedBySelf)
            release.countDown()
            // A service task can suspend to flush the last history page on its own dispatcher.
            withTimeout(10_000) { app.control.coroutineContext.job.children.toList().joinAll() }
            assertEquals(Phase.STOPPING, app.phase.value)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(Phase.OFF, app.phase.value)
            assertNull(app.vault.read("update-session"))
            assertTrue(shadow.isStoppedBySelf)
            assertTrue(shadow.isForegroundStopped)
            assertNull(shadow.lastForegroundNotification)
            assertTrue(app.links.value.isEmpty())
            assertEquals("", app.serviceFault.value)
            withTimeout(10_000) { app.history.totals.first { it == TrafficTotals() } }
            assertTrue(app.history.state.value.events.isEmpty())
        } finally {
            release.countDown()
            controller.destroy()
        }
    }
}
