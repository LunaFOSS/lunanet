package com.lunanet.app

import android.net.InetAddresses
import android.net.IpPrefix
import android.net.nsd.NsdServiceInfo
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h720dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class LocalServiceBrowserTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val ip = "192.168.55.42"
    private val lan = ServiceLan(ShadowNetwork.newInstance(931), true, "wlan0",
        listOf(InetAddresses.parseNumericAddress("192.168.55.2")),
        listOf(IpPrefix(InetAddresses.parseNumericAddress("192.168.55.0"), 24)))
    private val networks = mutableStateOf(listOf(lan))
    private val item = NsdServiceInfo().apply {
        network = lan.network
        serviceName = "Study storage"
        serviceType = "._smb._tcp."
    }
    private val actions = mutableListOf<String>()
    private var edit: LanEdit? = null

    private fun open(cfg: Doc, handle: String = lan.id) {
        val env = doc("handle" to handle, "ssid" to "Study")
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK")) {
                Sheet("Local services", {}) {
                    LocalServiceSearch(cfg, networks.value, env, discover = { network, type ->
                        flow {
                            actions += "browse $type on ${network.name}"
                            try {
                                emit(ServiceListings(mapOf(item.serviceName to item)))
                                awaitCancellation()
                            } finally {
                                actions += "stop"
                            }
                        }
                    }, resolve = { _, _, service ->
                        actions += "resolve ${service.serviceName}"
                        ServiceEndpoint(listOf("fe80::1", ip), 445)
                    }, save = { edit = it })
                }
            }
        }
    }

    @Test fun acceptsOneServiceTypeAndOnlyMatchingNetworkAdvertisements() {
        assertEquals("_music._udp", serviceType("_MUSIC._UDP."))
        for (invalid in listOf("_x._tcp.local", "*", "_123._tcp", "_x._tcp,_y._tcp", "_x._udp\n_y._udp"))
            assertNull(serviceType(invalid))
        assertTrue(item.onLan(lan, "_smb._tcp"))
        item.serviceType = "_SMB._tcp.local."
        assertTrue(item.onLan(lan, "_smb._tcp"))
        assertFalse(item.onLan(lan, "_http._tcp"))
        assertFalse(item.onLan(lan.copy(network = ShadowNetwork.newInstance(932)), "_smb._tcp"))
        item.serviceName = "Study\nStorage"
        assertFalse(item.onLan(lan, "_smb._tcp"))
        assertTrue(lan.canSave(ip))
        for (address in listOf("192.168.55.2", "192.168.55.0", "192.168.55.255", "192.168.56.2", "fe80::1", "127.0.0.1", "198.18.0.1"))
            assertFalse(lan.canSave(address))
    }

    @Test fun browsingAndResolutionRequireSeparateTapsAndOnlyPrefillAnEditor() {
        val cfg = initial()
        open(cfg)
        assertTrue(actions.isEmpty())
        ui.onNodeWithText("Browse services").performClick()
        ui.awaitText(item.serviceName)
        assertEquals(listOf("browse _smb._tcp on wlan0"), actions)
        ui.onNodeWithText(item.serviceName).performClick()
        ui.awaitText("Save device")
        ui.preview("local-service", dialogWithText("Advertised service"))
        assertNull(edit)
        ui.onNodeWithText("Save device").performScrollTo().performClick()
        ui.waitForIdle()
        assertEquals(listOf("browse _smb._tcp on wlan0", "resolve Study storage", "stop"), actions)
        val draft = requireNotNull(edit?.suggestion)
        assertEquals(listOf("Study"), draft.deviceWifiNames())
        assertEquals(ip, draft.text("ip"))
        assertEquals(445, draft.rows("services").single().optInt("port"))
        assertTrue(cfg.rows("devices").isEmpty())
    }

    @Test fun addsToTheExistingLanDeviceWithoutOverwritingTheDevice() {
        val device = doc("id" to newId(), "name" to "Storage", "route" to "lan", "ip" to ip,
            "virtual" to "198.18.0.42")
        open(initial().saveDevice(device))
        ui.onNodeWithText("Browse services").performClick()
        ui.awaitText(item.serviceName)
        ui.onNodeWithText(item.serviceName).performClick()
        ui.awaitText("Add service to Storage")
        ui.onNodeWithText("Add service to Storage").performScrollTo().performClick()
        assertEquals(device.id, edit?.device?.id)
        assertTrue(edit?.device?.rows("services").isNullOrEmpty())
        assertEquals("tcp", edit?.suggestion?.text("protocol"))
        assertEquals(445, edit?.suggestion?.optInt("port"))
    }

    @Test fun losingTheSelectedNetworkStopsDiscoveryWithoutStartingOnAnotherNetwork() {
        open(initial())
        ui.onNodeWithText("Browse services").performClick()
        ui.awaitText(item.serviceName)
        ui.runOnIdle { networks.value = listOf(lan.copy(network = ShadowNetwork.newInstance(932))) }
        ui.awaitText("Browse services")
        ui.onNodeWithText(item.serviceName).assertDoesNotExist()
        assertEquals(listOf("browse _smb._tcp on wlan0", "stop"), actions)
    }

    @Test fun returningToTheAppDoesNotResumeDiscovery() {
        open(initial())
        ui.onNodeWithText("Browse services").performClick()
        ui.awaitText(item.serviceName)
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.awaitText("Browse services")
        assertEquals(listOf("browse _smb._tcp on wlan0", "stop"), actions)
    }
}
