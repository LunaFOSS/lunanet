package com.lunanet.app

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.net.NetworkCapabilities
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import org.robolectric.shadows.ShadowVpnService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication
    private val receiver get() = ComponentName(app, AppUpdatedReceiver::class.java)
    private val session = doc("boot" to 7, "pid" to 1111, "since" to 1000L)

    @Before fun prepare() {
        runBlocking { withTimeout(10_000) { app.settings.filterNotNull().first() } }
        app.vault.useTestKey()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        ShadowVpnService.setPrepareResult(null)
    }

    private fun runningBeforeUpdate() = app.vault.write("update-session", session.toString())

    private fun deliver(action: String = Intent.ACTION_MY_PACKAGE_REPLACED) {
        AppUpdatedReceiver().onReceive(app, Intent(action).setComponent(receiver))
        runBlocking {
            withTimeout(5_000) {
                while (app.worker.coroutineContext.job.children.any()) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(5)
                }
            }
        }
        assertNull(shadowOf(app).nextStartedActivity)
    }

    private fun assertOneStart() {
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertEquals(ComponentName(app, NetService::class.java), intent.component)
        assertNull(intent.action)
        assertNull(shadowOf(app).nextStartedService)
        assertNull(app.vault.read("update-session"))
    }

    private fun exit(reason: Int, time: Long) {
        shadowOf(app.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(
            ApplicationExitInfoBuilder.newBuilder().setProcessName(app.packageName)
                .setPid(1111).setTimestamp(time).setReason(reason).build())
    }

    @Test fun receiverIsPrivateAndOnlyHandlesOurOwnUpdate() {
        val pm = app.packageManager
        assertFalse(pm.getReceiverInfo(receiver, 0).exported)
        fun receives(action: String) = pm.queryBroadcastReceivers(Intent(action).setPackage(app.packageName), 0)
            .any { it.activityInfo.name == receiver.className }
        assertTrue(receives(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertFalse(receives(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(receives(Intent.ACTION_PACKAGE_REPLACED))
        runningBeforeUpdate()
        deliver(Intent.ACTION_BOOT_COMPLETED)
        deliver(Intent.ACTION_PACKAGE_REPLACED)
        assertNull(shadowOf(app).nextStartedService)
        assertNotNull(app.vault.read("update-session"))
    }

    @Test fun coldStartResumesOnceWithoutWaitingForProfileLoadOrOpeningTheApp() {
        runningBeforeUpdate()
        app.settings.value = null
        exit(ApplicationExitInfo.REASON_PACKAGE_UPDATED, 2000L)
        deliver()
        deliver()
        assertOneStart()
    }

    @Test @Config(sdk = [29])
    fun androidTenRestoresWithoutProcessExitHistory() {
        runningBeforeUpdate()
        deliver()
        assertOneStart()
    }

    @Test fun aSavedPlanAloneNeverStartsTheService() {
        val cfg = initial()
        app.settings.value = cfg.commitMode(cfg.profiles.single(), ModeChoice(NetMode.FIREWALL))
        deliver()
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun updateDoesNotStartAnEarlierBootOrAnUnreadableSession() {
        runningBeforeUpdate()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 8)
        deliver()
        assertNull(app.vault.read("update-session"))
        app.vault.write("update-session", "broken")
        deliver()
        assertNull(app.vault.read("update-session"))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun taskManagerStopWithoutAnAndroidCallbackWinsOverRecovery() {
        runningBeforeUpdate()
        exit(ApplicationExitInfo.REASON_USER_REQUESTED, 2000L)
        deliver()
        assertNull(shadowOf(app).nextStartedService)
        assertNull(app.vault.read("update-session"))
    }

    @Test fun aStopFromBeforeTheSessionDoesNotCancelTheNewRun() {
        runningBeforeUpdate()
        exit(ApplicationExitInfo.REASON_USER_REQUESTED, 500L)
        deliver()
        assertOneStart()
    }

    @Test fun anotherVpnKeepsTheSlot() {
        runningBeforeUpdate()
        val network = requireNotNull(app.connectivity.activeNetwork)
        val caps = requireNotNull(app.connectivity.getNetworkCapabilities(network))
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(app.connectivity).setNetworkCapabilities(network, caps)
        deliver()
        assertNull(shadowOf(app).nextStartedService)
        assertNull(app.vault.read("update-session"))
    }

    @Test fun permissionLossNeverLaunchesConsentOrRetriesOnAnotherUpdate() {
        runningBeforeUpdate()
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CONNECTION_CHANNEL, "Connection", NotificationManager.IMPORTANCE_LOW))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        ShadowVpnService.setPrepareResult(Intent("test.vpn.CONSENT"))
        deliver()
        val notice = requireNotNull(shadowOf(manager).getNotification(CONNECTION_NOTICE))
        assertEquals(0, notice.flags and Notification.FLAG_ONGOING_EVENT)
        assertEquals(Notification.VISIBILITY_PRIVATE, notice.visibility)
        ShadowVpnService.setPrepareResult(null)
        deliver()
        assertNull(shadowOf(app).nextStartedService)
        assertNull(app.vault.read("update-session"))
    }

    @Test fun manualStopDuringUpdateCancelsPendingRecovery() {
        runningBeforeUpdate()
        synchronized(app.vault) {
            AppUpdatedReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            app.updateRecovery.stopped()
        }
        deliver()
        assertNull(shadowOf(app).nextStartedService)
        assertNull(app.vault.read("update-session"))
    }

    @Test fun alreadyStartedServiceKeepsItsOwnMarker() {
        runningBeforeUpdate()
        app.phase.value = Phase.STARTING
        deliver()
        assertNull(shadowOf(app).nextStartedService)
        assertNotNull(app.vault.read("update-session"))
    }
}
