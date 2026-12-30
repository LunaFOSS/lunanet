package com.lunanet.app

import android.app.Service
import android.content.Intent
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowVpnService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [InterfaceRecoveryTest.VpnBuilder::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InterfaceRecoveryTest {
    @Implements(VpnService.Builder::class)
    class VpnBuilder {
        companion object {
            @Volatile var open: ((VpnBuilder) -> ParcelFileDescriptor?)? = null
        }
        @RealObject lateinit var builder: VpnService.Builder
        val addresses = mutableListOf<String>()
        val routes = mutableListOf<String>()
        val dns = mutableListOf<String>()
        val excluded = mutableListOf<String>()

        // Android's String overloads call InetAddress.parseNumericAddress, absent on the host.
        @Implementation fun addAddress(address: String, prefix: Int) = builder.also { addresses.add(address) }
        @Implementation fun addRoute(address: String, prefix: Int) = builder.also { routes.add("$address/$prefix") }
        @Implementation fun addDnsServer(address: String) = builder.also { dns.add(address) }
        @Implementation fun addDisallowedApplication(name: String) = builder.also { excluded.add(name) }
        @Implementation fun establish(): ParcelFileDescriptor? = open?.invoke(this)
    }

    @Implements(VpnService::class)
    class PolicyService : ShadowVpnService() {
        companion object {
            @Volatile var readable = false
        }
        @Implementation fun isAlwaysOn() = true
        @Implementation fun isLockdownEnabled(): Boolean {
            if (!readable) throw SecurityException()
            return false
        }
    }

    private val app get() = RuntimeEnvironment.getApplication() as NetApplication
    private val requests = CopyOnWriteArrayList<VpnBuilder>()
    private val peers = CopyOnWriteArrayList<RandomAccessFile>()
    @Volatile private var available = true

    // Robolectric's createPipe uses a regular file. Use a real pipe so that the
    // host engine sees EOF only when the simulated system drops the interface.
    private fun establish(config: VpnBuilder): ParcelFileDescriptor? {
        val granted = available
        requests.add(config)
        if (!granted) return null
        val pipe = File(app.cacheDir, "tun-${requests.size}")
        check(ProcessBuilder("mkfifo", pipe.absolutePath).start().waitFor() == 0)
        peers.add(RandomAccessFile(pipe, "rw"))
        val reader = ParcelFileDescriptor.open(pipe, ParcelFileDescriptor.MODE_READ_ONLY)
        check(pipe.delete())
        return object : ParcelFileDescriptor(reader) {
            override fun detachFd(): Int = reader.fd.also {
                // Give ownership to Go and disarm the host JVM's descriptor cleaner.
                FileDescriptor::class.java.getDeclaredMethod("set", Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(reader.fileDescriptor, -1)
                reader.close()
            }
        }
    }

    private fun restart(settings: Doc?, test: suspend (NetService) -> Unit) = runBlocking {
        withTimeout(10_000) { app.settings.filterNotNull().first() }
        app.vault.useTestKey()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        app.settings.value = settings
        ShadowVpnService.setPrepareResult(null)
        VpnBuilder.open = ::establish
        val controller = Robolectric.buildService(NetService::class.java).create()
        try {
            assertEquals(Service.START_STICKY, controller.get().onStartCommand(null, 0, 1))
            withTimeout(12_000) { test(controller.get()) }
        } finally {
            controller.destroy()
            withTimeout(10_000) { app.control.coroutineContext.job.children.toList().joinAll() }
            shadowOf(Looper.getMainLooper()).idle()
            peers.forEach { it.close() }
            VpnBuilder.open = null
        }
    }

    // Inspect the native policy through its local preview. No lookup is sent.
    private fun preview() = Native.request("lookupOptions", doc("text" to "iana.org"))
    private fun defaultRoute() = preview().text("Default")

    private suspend fun waitFor(check: () -> Boolean) {
        while (!check()) delay(10)
    }

    private suspend fun waitForStop() {
        waitFor {
            shadowOf(Looper.getMainLooper()).idle()
            app.phase.value == Phase.OFF
        }
        assertFalse(app.systemPolicyKnown.value)
        assertNull(app.vault.read("update-session"))
    }

    @Test @Config(shadows = [VpnBuilder::class, PolicyService::class])
    fun unavailableAndroidSettingsNeverInterruptForwarding() = restart(initial()) {
        waitFor { app.phase.value == Phase.ON }
        assertFalse(app.systemPolicyKnown.value)
        val epoch = preview().getLong("Epoch")
        try {
            PolicyService.readable = true
            app.changes.trySend(Unit)
            waitFor { app.systemPolicyKnown.value }
            assertTrue(app.alwaysOn.value)
            assertFalse(app.lockdown.value)
            assertEquals(epoch, preview().getLong("Epoch"))
            assertEquals(1, requests.size)
        } finally {
            PolicyService.readable = false
        }
    }

    private suspend fun firewallRequest(): Doc {
        waitFor { app.phase.value == Phase.ON }
        // Synthetic IPv4 UDP datagram written into the host test interface.
        // These tests only ever reply Block. Expiry also blocks.
        val packet = "450000200001400040116e530a6f0001c0000209a7f001bb000c000001020304"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        peers.single().write(packet)
        waitFor { app.firewall.queue.value.requests.isNotEmpty() }
        return app.firewall.queue.value.requests.single()
    }

    @Test fun firewallQuestionSurvivesStartingObservationAndBlockingItSavesNoPermission() {
        val cfg = initial()
        val profile = cfg.profiles.single().withDefault("direct").withInteractive(doc("mode" to "ask"))
        restart(cfg.withProfile(profile)) {
            val request = firewallRequest()
            val epoch = preview().getLong("Epoch")
            assertEquals("192.0.2.9", request.text("ip"))
            assertEquals("udp", request.text("protocol"))
            assertEquals("direct", request.text("route"))
            assertEquals(443, request.optInt("port"))
            val next = profile.withLearningWindows(listOf(LearningWindow("example.reader", 100, 200)))
            app.settings.value = cfg.withProfile(next)
            app.changes.trySend(Unit)
            waitFor { app.appliedPolicy.value?.profile === next }
            assertEquals(epoch, preview().getLong("Epoch"))
            assertEquals(request.id, app.firewall.queue.value.requests.single().id)
            app.firewall.quickReply(request.id, "block").join()
            waitFor { app.firewall.queue.value.requests.isEmpty() }
            waitFor { app.history.state.value.events.any { it.ip == "192.0.2.9" && it.status == "blocked" } }
            val event = app.history.state.value.events.first { it.ip == "192.0.2.9" }
            assertEquals("once", Doc(event.diagnostics).text("interactive"))
            assertTrue(app.settings.value!!.profiles.single().interactive.rows("grants").isEmpty())
        }
    }

    @Test fun firewallAnswerCommitsOnlyAfterTheNativeScopeAndRequestAreAccepted() {
        val cfg = initial()
        val profile = cfg.profiles.single().withDefault("direct").withInteractive(doc("mode" to "ask"))
        restart(cfg.withProfile(profile)) {
            val request = firewallRequest()
            suspend fun answer(p: Doc, ip: String): Boolean {
                var accepted: Boolean? = null
                app.firewall.respond(p, request.id, "block", -1, doc("ip" to ip),
                    done = { accepted = true }, error = { accepted = false })
                waitFor { shadowOf(Looper.getMainLooper()).idle(); accepted != null }
                return requireNotNull(accepted)
            }
            assertFalse(answer(profile, "192.0.2.10"))
            assertSame(profile, app.settings.value!!.profiles.single())
            assertTrue(answer(profile, request.text("ip")))
            val saved = app.settings.value!!.profiles.single()
            waitFor { app.appliedPolicy.value?.profile === saved && app.firewall.queue.value.requests.isEmpty() }
            assertEquals("block", saved.interactive.rows("grants").single().text("action"))
            assertFalse(answer(saved, "192.0.2.8"))
            assertSame(saved, app.settings.value!!.profiles.single())
            val stored = Doc(requireNotNull(app.vault.read("settings"))).profiles.single().interactive.rows("grants").single()
            assertEquals("192.0.2.9", stored.text("ip"))
            assertFalse(stored.has("app"))
        }
    }

    @Test fun savingAViewKeepsTheInstalledPolicyAndInterface() = restart(initial()) {
        waitFor { app.phase.value == Phase.ON }
        val epoch = preview().getLong("Epoch")
        val view = SavedActivityView(newId(), "Web", HistorySource.EVENTS, HistoryQuery(), alert = ActivityAlert())
        app.save { it.withActivityView(view) }.join()
        assertEquals(view, app.settings.value!!.activityViews().single())
        // Observe a full service iteration with the new settings.
        app.systemPolicyKnown.value = false
        app.changes.trySend(Unit)
        waitFor { app.systemPolicyKnown.value }
        app.control.launch {}.join()
        assertEquals(epoch, preview().getLong("Epoch"))
        assertEquals(1, requests.size)
    }

    @Test fun stickyRestartBlocksUntilSettingsLoadAndOnRejectedPolicy() = restart(null) {
        waitFor { app.phase.value == Phase.ERROR && defaultRoute() == "block" }
        assertTrue(preview().rows("Routes").isEmpty())
        val config = requests.single()
        assertEquals(setOf("0.0.0.0/0", "::/0"), config.routes.toSet())
        assertEquals(listOf(app.packageName), config.excluded)
        assertTrue(config.addresses.any { it.contains(':') } && config.addresses.any { it.contains('.') })
        assertTrue(config.dns.any { it.contains(':') } && config.dns.any { it.contains('.') })

        val cfg = initial()
        shadowOf(app.connectivity).setLinkProperties(requireNotNull(app.connectivity.activeNetwork), LinkProperties().apply {
            setDnsServers(listOf(InetAddress.getByName("192.0.2.53")))
        })
        val firewall = cfg.commitMode(cfg.profiles.single(), ModeChoice(NetMode.FIREWALL))
        app.settings.value = firewall
        app.changes.trySend(Unit)
        waitFor { app.phase.value == Phase.ON }
        assertEquals("direct", defaultRoute())
        assertEquals("direct", preview().rows("Routes").single().text("ID"))

        app.settings.value = firewall.withProfile(firewall.profiles.single().change("resolver" to "invalid"))
        app.changes.trySend(Unit)
        waitFor { app.phase.value == Phase.ERROR && defaultRoute() == "block" }
        assertTrue(preview().rows("Routes").isEmpty())
        assertNull(app.appliedPolicy.value)
        assertEquals(1, requests.size)
    }

    @Test fun interruptedInterfaceRetriesAfterAndroidTemporarilyRefusesReplacement() = restart(initial()) {
        waitFor { app.phase.value == Phase.ON }
        available = false
        peers.single().close()
        waitFor { app.phase.value == Phase.ERROR && requests.size >= 2 }
        assertNull(app.appliedPolicy.value)
        assertTrue(app.links.value.isEmpty())
        available = true
        app.changes.trySend(Unit)
        waitFor { app.phase.value == Phase.ON }
        assertEquals(2, peers.size)
        assertEquals("block", defaultRoute())
        assertEquals("", app.serviceFault.value)
    }

    @Test fun interruptionBlocksBeforeWaitingForHistory() = loseInterfaceWithBusyHistory(false)

    @Test fun interruptionDuringHistoryDrainReplacesOnlyTheInterface() = loseInterfaceWithBusyHistory(true)

    private fun loseInterfaceWithBusyHistory(duringDrain: Boolean) {
        val cfg = initial()
        val firewall = cfg.commitMode(cfg.profiles.single(), ModeChoice(NetMode.FIREWALL))
        restart(firewall) {
            waitFor { app.phase.value == Phase.ON && defaultRoute() == "direct" }
            val busy = CountDownLatch(1)
            val release = CountDownLatch(1)
            app.history.configure {
                busy.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                it
            }
            try {
                waitFor { busy.count == 0L }
                if (duringDrain) {
                    // Reconfigure, then let the serial controller run as far as
                    // the suspension in History.drain before dropping the pipe.
                    val epoch = preview().getLong("Epoch")
                    app.settings.value = firewall.withProfile(firewall.profiles.single().change("name" to "Updated"))
                    app.changes.trySend(Unit)
                    waitFor { preview().getLong("Epoch") > epoch }
                    app.control.launch {}.join()
                }
                peers.single().close()
                waitFor { peers.size == 2 && defaultRoute() == "block" }
                assertEquals(1L, release.count)
                assertEquals(Phase.ERROR, app.phase.value)
                assertNull(app.appliedPolicy.value)
                assertTrue(app.links.value.isEmpty())
                app.settings.value = cfg
                app.changes.trySend(Unit)
            } finally {
                release.countDown()
            }
            waitFor { app.phase.value == Phase.ON && app.appliedPolicy.value?.profile === cfg.profiles.single() }
            assertEquals("block", defaultRoute())
            assertEquals(2, requests.size)
        }
    }

    @Test fun permissionLossDuringReplacementStopsTheServiceAndDisarmsUpdateRecovery() = restart(initial()) {
        waitFor { app.phase.value == Phase.ON && app.vault.read("update-session") != null }
        ShadowVpnService.setPrepareResult(Intent("test.vpn.CONSENT"))
        peers.single().close()
        waitForStop()
        assertEquals(1, requests.size)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun anotherVpnKeepsTheSlotAfterInterfaceLoss() = restart(initial()) {
        waitFor { app.phase.value == Phase.ON }
        val network = requireNotNull(app.connectivity.activeNetwork)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(app.connectivity).setNetworkCapabilities(network, caps)
        peers.single().close()
        waitForStop()
        assertEquals(1, requests.size)
    }

    @Test fun stoppingDuringReplacementReleasesTheNewDescriptorAndEndsRecovery() = restart(initial()) { service ->
        waitFor { app.phase.value == Phase.ON }
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        VpnBuilder.open = { config ->
            establish(config).also {
                ready.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        try {
            peers.single().close()
            waitFor { ready.count == 0L }
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(NetService.STOP), 0, 2))
        } finally {
            release.countDown()
        }
        waitForStop()
        assertEquals(2, requests.size)
        assertEquals("", defaultRoute())
        assertNull(app.appliedPolicy.value)
    }

    @Test fun lossAndReturnOfTheUnderlyingNetworkKeepTheSameInterface() = restart(initial()) {
        waitFor { app.phase.value == Phase.ON }
        val network = requireNotNull(app.connectivity.activeNetwork)
        val cm = shadowOf(app.connectivity)
        val callback = cm.networkCallbacks.single()
        val transitions = listOf(NetworkCapabilities.TRANSPORT_WIFI to "wifi", null to "offline",
            NetworkCapabilities.TRANSPORT_CELLULAR to "mobile")
        for ((transport, expected) in transitions) {
            val epoch = preview().getLong("Epoch")
            val caps = transport?.let { type ->
                ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addTransportType(type) }
            }
            cm.setNetworkCapabilities(network, caps)
            if (caps == null) callback.onLost(network) else callback.onCapabilitiesChanged(network, caps)
            waitFor { app.environment.value.text("network") == expected && preview().getLong("Epoch") > epoch }
            assertEquals(Phase.ON, app.phase.value)
            assertEquals("block", defaultRoute())
            assertEquals(1, requests.size)
        }
    }

    @Test fun rejectedFirstPolicyKeepsOneBlockingInterfaceUntilCorrected() {
        val cfg = initial()
        restart(cfg.withProfile(cfg.profiles.single().change("resolver" to "invalid"))) {
            waitFor { requests.isNotEmpty() && app.phase.value == Phase.ERROR }
            assertEquals("block", defaultRoute())
            assertTrue(preview().rows("Routes").isEmpty())
            assertNull(app.appliedPolicy.value)
            assertEquals(setOf("0.0.0.0/0", "::/0"), requests.single().routes.toSet())
            assertEquals(2, requests.single().dns.size)
            app.settings.value = cfg.commitMode(cfg.profiles.single(), ModeChoice(NetMode.FIREWALL))
            app.changes.trySend(Unit)
            waitFor { app.phase.value == Phase.ON }
            assertEquals("direct", defaultRoute())
            assertEquals(1, requests.size)
        }
    }

    @Test fun invalidWireGuardConfigCannotActivateTheDirectBackup() {
        val cfg = initial()
        val id = newId()
        val profile = cfg.profiles.single().toggleLink(id, true).change("route" to id, "fallback" to "direct")
        val bad = doc("id" to id, "kind" to "wg", "config" to "invalid")
        restart(cfg.withProfile(profile).replace("connections", bad)) {
            waitFor { app.phase.value == Phase.ERROR }
            assertEquals("block", defaultRoute())
            assertTrue(preview().rows("Routes").isEmpty())
            assertNull(app.appliedPolicy.value)
            app.settings.value = cfg
            app.changes.trySend(Unit)
            waitFor { app.phase.value == Phase.ON }
            assertEquals(1, requests.size)
        }
    }

    @Test fun lostInterfaceIsReplacedEvenWhileSettingsAreMissing() = restart(null) {
        waitFor { app.phase.value == Phase.ERROR && defaultRoute() == "block" }
        val epoch = preview().getLong("Epoch")
        peers.single().close()
        app.changes.trySend(Unit)
        waitFor { peers.size >= 2 && preview().getLong("Epoch") > epoch }
        assertEquals("block", defaultRoute())
        assertTrue(preview().rows("Routes").isEmpty())
        assertNull(app.appliedPolicy.value)
        app.settings.value = initial()
        app.changes.trySend(Unit)
        waitFor { app.phase.value == Phase.ON }
        assertEquals(2, requests.size)
    }
}
