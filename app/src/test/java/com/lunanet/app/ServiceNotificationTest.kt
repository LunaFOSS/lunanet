package com.lunanet.app

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import java.time.Duration
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
internal class ServiceNotificationTest {
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val receiverPermission get() = "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
    private val main get() = shadowOf(Looper.getMainLooper())
    private val current get() = shadowOf(manager).getNotification(CONNECTION_NOTICE)
    private val notice get() = requireNotNull(current)
    private var stops = 0
    private val service by lazy { ServiceNotification(app) { stops++ } }

    @Before fun start() {
        val settings = runBlocking { withTimeout(10_000) { app.settings.filterNotNull().first() } }
        app.settings.value = settings.change("lock" to false)
        // AndroidX's private receiver permission is signature-granted at install on pre-33 devices.
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, receiverPermission)
        shadowOf(manager).setNotificationsEnabled(true)
        service.listen()
        service.starting()
        app.phase.value = Phase.ON
    }

    @After fun close() = service.close()

    @Test fun showsRatesAndSessionTotalsWithoutRepostingForEveryNetworkCallback() {
        val totals = TrafficTotals(down = 4096, up = 1024, downSpeed = 128, upSpeed = 32)
        service.update("VPN connected", totals)
        val first = notice
        assertEquals("VPN connected", first.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("↓ 128 B/s    ↑ 32 B/s", first.extras.getString(Notification.EXTRA_TEXT))
        assertEquals("↓ 4.0 KiB downloaded · 128 B/s\n↑ 1.0 KiB uploaded · 32 B/s",
            first.extras.getString(Notification.EXTRA_BIG_TEXT))
        assertEquals(Notification.VISIBILITY_PRIVATE, first.visibility)
        assertTrue(first.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(first.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        val idle = totals.copy(downSpeed = 0, upSpeed = 0)
        service.update("VPN connected", idle)
        assertEquals(first.extras.getString(Notification.EXTRA_TEXT), notice.extras.getString(Notification.EXTRA_TEXT))
        main.idleFor(Duration.ofSeconds(1))
        service.update("VPN connected", idle)
        assertEquals("↓ 0 B/s    ↑ 0 B/s", notice.extras.getString(Notification.EXTRA_TEXT))
        app.captureFiles.live.value = Recording()
        service.update("VPN connected", idle)
        assertEquals("Recording PCAP · VPN connected", notice.extras.getString(Notification.EXTRA_TITLE))
        app.phase.value = Phase.ERROR
        service.update("Connection error")
        assertNull(notice.extras.getString(Notification.EXTRA_BIG_TEXT))
    }

    @Test @Config(sdk = [29, 35])
    fun dismissalRestoresIdleStatsOnNextPollButCannotRestartAStoppedService() {
        fun poll() = service.update("VPN connected", TrafficTotals())
        poll()
        val dismiss = notice.deleteIntent
        manager.cancel(CONNECTION_NOTICE)
        main.idleFor(Duration.ofSeconds(1))
        service.update("VPN connected", TrafficTotals(active = 5, blocked = 8, failed = 1))
        assertNull(current)
        dismiss.send()
        main.idle()
        poll()
        assertNotNull(current)
        assertEquals(0, stops)
        app.phase.value = Phase.STOPPING
        manager.cancel(CONNECTION_NOTICE)
        dismiss.send()
        main.idle()
        poll()
        assertNull(current)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test @Config(sdk = [29])
    fun aMissingPrivateReceiverStillAllowsLiveUpdatesAndSafeTeardown() {
        service.close()
        shadowOf(app).denyPermissions(receiverPermission)
        service.listen()
        service.update("VPN connected", TrafficTotals())
        assertTrue(notice.actions.isNullOrEmpty())
        assertNull(notice.deleteIntent)
        manager.cancel(CONNECTION_NOTICE)
        main.idleFor(Duration.ofSeconds(1))
        service.update("VPN connected", TrafficTotals())
        assertNotNull(current)
        assertEquals(Phase.ON, app.phase.value)
    }

    @Test fun aSwipeCannotOverrideNotificationPermission() {
        service.update("Firewall on", TrafficTotals())
        notice.deleteIntent.send()
        manager.cancel(CONNECTION_NOTICE)
        main.idle()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        service.update("Firewall on", TrafficTotals())
        assertNull(current)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        service.update("Firewall on", TrafficTotals())
        assertNotNull(current)
    }

    @Test fun stopActionRechecksDeviceAndAppLocksAndSystemPolicyAtTapTime() {
        service.update("VPN connected", TrafficTotals())
        val stop = notice.actions.single()
        assertTrue(stop.isAuthenticationRequired)
        fun tap() {
            stop.actionIntent.send()
            main.idle()
        }
        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
        keyguard.setIsDeviceLocked(true)
        tap()
        keyguard.setIsDeviceLocked(false)
        val cfg = requireNotNull(app.settings.value)
        app.settings.value = cfg.change("lock" to true)
        tap()
        app.settings.value = cfg
        app.alwaysOn.value = true
        tap()
        app.alwaysOn.value = false
        app.lockdown.value = true
        tap()
        service.update("VPN connected", TrafficTotals())
        assertTrue(notice.actions.isNullOrEmpty())
        assertEquals(0, stops)
        app.lockdown.value = false
        tap()
        assertEquals(1, stops)
    }
}
