package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h640dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WakeDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val device = doc("id" to newId(), "name" to "Office PC", "route" to "lan", "ip" to "10.40.1.22",
        "virtual" to "198.18.0.6")

    @Test fun favoriteOpensTheSavedDeviceAndSavingOfflineDoesNotSend() {
        ui.awaitText("Network")
        app.vault.useTestKey()
        app.settings.value = initial().saveDevice(device)
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithContentDescription("Add Wake-on-LAN to favorites").performScrollTo().performClick()
        ui.awaitText("Favorites")
        ui.onNodeWithContentDescription("Remove Wake-on-LAN from favorites").assertExists()
        ui.onNodeWithText("Wake-on-LAN").performScrollTo().performClick()
        ui.onNodeWithText("Office PC").performClick()
        ui.onNodeWithText("MAC address").performTextInput("ff-ff-ff-ff-ff-ff")
        ui.onNodeWithText("Save wake settings").assertIsNotEnabled()
        ui.onNodeWithText("MAC address").performTextReplacement("02-aa-bb-cc-dd-ee")
        ui.preview("wake-settings", dialogWithText("Wake settings"))
        ui.onNodeWithText("Save wake settings").performScrollTo().performClick()
        ui.awaitText("Refresh paths")
        ui.onNodeWithText("Send on local network").assertDoesNotExist()
        val wake = app.settings.value!!.rows("devices").single().getJSONObject("wake")
        assertEquals("02:AA:BB:CC:DD:EE", wake.text("mac"))
        assertTrue(wake.optBoolean("local"))
        assertFalse(wake.has("route"))
        ui.onNodeWithText("Wake settings").performScrollTo().performClick()
        ui.onNodeWithText("Remove wake settings").performScrollTo().performClick()
        ui.onNodeWithText("Remove").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("MAC address").fetchSemanticsNodes().isEmpty() }
        assertFalse(app.settings.value!!.rows("devices").single().has("wake"))
        ui.onNodeWithText("Office PC").performClick()
        ui.onNodeWithText("Save wake settings").assertIsNotEnabled()
    }

    @Test fun relaySetupShowsThisPhoneAndPinsADifferentComputer() {
        ui.awaitText("Network")
        app.vault.useTestKey()
        val home = doc("id" to newId(), "kind" to "tail", "name" to "Home lab", "host" to "phone")
        val target = device.change("route" to home.id, "ip" to "100.64.0.81")
        val cfg = initial().replace("connections", home).saveDevice(target)
        app.settings.value = cfg.withProfile(cfg.profiles.single().toggleLink(home.id, true))
        fun node(id: String, ip: String) = doc("ID" to id, "Name" to id, "IPs" to JSONArray(listOf(ip)))
        val peers = listOf(node("office-pc", target.text("ip")), node("bridge", "100.64.0.3"))
        val status = doc("State" to "Running", "SelfIPv4" to "100.64.0.2", "Peers" to JSONArray(peers))
        app.links.value = listOf(doc("ID" to home.id, "Tail" to status))
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Wake-on-LAN").performScrollTo().performClick()
        ui.onNodeWithText("Office PC").performClick()
        ui.onNodeWithText("MAC address").performTextInput("02:aa:bb:cc:dd:ee")
        ui.onNodeWithText("Save wake settings").assertIsNotEnabled()
        ui.onNodeWithText("Relay computer").performScrollTo().performClick()
        ui.onNodeWithText("office-pc", substring = true).assertDoesNotExist()
        ui.onNodeWithText("bridge", substring = true).performClick()
        ui.onNodeWithText("100.64.0.2").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Save wake settings").performScrollTo().performClick()
        ui.awaitText("Refresh paths")
        val wake = app.settings.value!!.rows("devices").single().getJSONObject("wake")
        assertEquals(home.id, wake.text("route"))
        assertEquals("bridge", wake.text("peer"))
        assertEquals("100.64.0.3", wake.text("ip"))
        assertFalse(wake.optBoolean("local"))
        ui.onNodeWithText("Send through Tailscale").assertDoesNotExist()
    }

    @Test fun onlyAnAttachedPrivateHostCanIdentifyTheBroadcast() {
        val assigned = listOfNotNull(Subnet.parse("10.40.0.19/23"), Subnet.parse("fd00::1/64"))
        assertEquals("10.40.1.255", wakeBroadcast("10.40.1.22", assigned))
        for (ip in listOf("10.40.0.0", "10.40.1.255", "10.40.0.19", "10.40.2.22", "fd00::2"))
            assertNull(ip, wakeBroadcast(ip, assigned))
        assertNull(wakeBroadcast("10.40.1.23", listOf(Subnet.parse("10.40.1.22/31")!!)))
        assertNull(wakeBroadcast("203.0.113.11", listOf(Subnet.parse("203.0.113.1/24")!!)))
        val both = WakePaths(LocalWake("wifi", "10.40.1.255"), epoch = 2)
        assertTrue(device.preferRelay(both))
        assertFalse(device.change("wifi" to "Home").preferRelay(both))
        assertFalse(device.change("trustedNetwork" to newId()).preferRelay(both))
        assertTrue(device.change("wifi" to "Home").preferRelay(both.copy(local = null)))
    }

    @Test fun exportingTheDeviceCarriesItsRelayAndImportsCannotBorrowAnExistingNetwork() {
        val tail = doc("id" to newId(), "kind" to "tail", "name" to "Home", "host" to "phone")
        val wake = doc("mac" to "02:AA:BB:CC:DD:EE", "local" to true, "route" to tail.id,
            "peer" to "node-a", "ip" to "100.64.0.3", "port" to 40009)
        val saved = device.change("wake" to wake)
        val base = initial().replace("connections", tail)
        val incoming = base.saveDevice(saved)
        assertTrue(tail.id in TransferCatalog(incoming).required(setOf(device.id)))
        val p = incoming.profiles.single().toggleLink(tail.id, true)
        assertTrue(incoming.disconnectWarning(p, tail, running = true).orEmpty().contains("Wake-on-LAN"))
        assertTrue(incoming.removalDetails(incoming.profiles.single(), tail, false, false).contains("Wake-on-LAN"))
        val importedId = newId()
        fun relayId(clients: Map<String, String>) = base.importDevices(incoming, clients).settings
            .rows("devices").single().getJSONObject("wake").text("route")
        assertEquals(importedId, relayId(mapOf(tail.id to importedId)))
        assertNotEquals(tail.id, relayId(emptyMap()))
        assertFalse(saved.sameSavedDevice(saved.change("wake" to wake.change("peer" to "node-b"))))
        val replaced = incoming.saveDevice(saved.change("ip" to "10.40.2.55", "virtual" to "198.18.0.7"))
        assertFalse(replaced.rows("devices").single().has("wake"))
        assertTrue(Doc(wake.toString()).validWake())
        for (bad in listOf("mac" to "00:00:00:00:00:00", "Route" to tail.id, "peer" to "", "port" to 65536,
            "ip" to "10.40.1.22", "ip" to "100.128.0.1", "ip" to "fd00::1", "local" to "true")) {
            assertFalse(bad.first, wake.change(bad).validWake())
        }
    }
}
