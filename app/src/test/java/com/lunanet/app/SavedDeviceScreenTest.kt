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
internal class SavedDeviceScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    private fun openHomeWifiEditor(readWifi: Boolean, trusted: Doc? = null): Doc {
        ui.awaitText("Network")
        app.vault.useTestKey()
        val tail = doc("id" to newId(), "name" to "Remote", "kind" to "tail", "host" to "phone")
        val device = doc("id" to newId(), "name" to "Storage", "route" to tail.id, "ip" to "100.64.0.2",
            "hostname" to "storage.home", "virtual" to "198.18.0.4")
        val base = initial().replace("connections", tail).saveDevice(device).change("readWifi" to readWifi)
        val cfg = trusted?.let { base.replace(TRUSTED, it) } ?: base
        app.settings.value = cfg.withProfile(cfg.profiles.single().withDefault("direct"))
        app.environment.value = doc("network" to "wifi", "ssid" to if (readWifi) "Home Wi-Fi" else "")
        app.phase.value = Phase.ON
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("Saved devices").performScrollTo().performClick()
        ui.onNodeWithText("Storage").performClick()
        ui.onNodeWithContentDescription("Edit device").performClick()
        ui.onNodeWithText("Prefer home Wi-Fi").performScrollTo().performClick()
        ui.onNodeWithText("Local IP").performScrollTo().performTextInput("192.168.1.42")
        ui.onNodeWithText("Save device").assertIsNotEnabled()
        return device
    }

    @Test fun trustedPathChecksTheChosenNetworkAgainForNewConnections() {
        val env = doc("network" to "wifi", "ssid" to "Home Wi-Fi", "lanRoutes" to JSONArray(listOf("192.168.1.0/24")),
            "wifiEvidence" to doc("gateways" to JSONArray(listOf("192.168.1.1"))))
        val network = networkDraft(env).change("name" to "Apartment").normalizedNetwork()
        openHomeWifiEditor(readWifi = true, trusted = network)
        ui.onNodeWithText("Selected Wi-Fi networks").performScrollTo().performClick()
        ui.onNodeWithText("Trusted network").performClick()
        ui.onNodeWithText("Save device").assertIsNotEnabled()
        ui.onNodeWithText("Choose a network").performScrollTo().performClick()
        ui.onNodeWithText("Apartment").performClick()
        ui.waitUntil(10_000) { ui.onAllNodes(hasText("Save device") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Save device").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Edit device").fetchSemanticsNodes().isEmpty() }
        val cfg = app.settings.value!!
        assertEquals(network.id, cfg.rows("devices").single().text("trustedNetwork"))
        app.environment.value = env.withRecognition(cfg)
        ui.onNodeWithText("New connection").performScrollTo().performClick()
        ui.awaitText("Try first")
        ui.onNodeWithText("Try first").performScrollTo().assertIsDisplayed()
        ui.preview("saved-device-preview", dialogWithText("New connection"))
        app.environment.value = env.change("wifiEvidence" to null).withRecognition(cfg)
        ui.awaitText("Couldn’t verify the trusted network")
        ui.onNodeWithText("Try first").assertDoesNotExist()
        ui.onNodeWithText("Test another connection").performScrollTo().performClick()
        ui.awaitText("Test a rule")
        ui.onNodeWithText("IP address").assertTextContains("198.18.0.4")
    }

    @Test fun addingHomeWifiToATailscaleDeviceRequiresAnExplicitNetworkAndKeepsItsAddress() {
        val device = openHomeWifiEditor(readWifi = true)
        ui.onNodeWithText("Use current Wi-Fi").performScrollTo().performClick()
        ui.onNodeWithText("Wi-Fi name").assertTextContains("Home Wi-Fi")
        ui.onNodeWithText("Add Wi-Fi name").performScrollTo().performClick()
        ui.onNodeWithText("Wi-Fi name 2").performScrollTo().performTextInput("Studio, 5 GHz")
        ui.onNodeWithContentDescription("Move path 2 up").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Move path 1 down").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodes(hasText("Save device") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.preview("device-access-paths", dialogWithText("Save device"))
        ui.onNodeWithText("Save device").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Edit device").fetchSemanticsNodes().isEmpty() }
        val saved = app.settings.value!!.rows("devices").single()
        assertEquals(device.id, saved.id)
        assertEquals("198.18.0.4", saved.text("virtual"))
        assertEquals(listOf("Home Wi-Fi", "Studio, 5 GHz"), saved.deviceWifiNames())
        assertEquals(listOf("lan", device.text("route")), saved.devicePaths().map { it.text("route") })
        ui.onNodeWithText("Studio, 5 GHz", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Backup 1").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("100.64.0.2").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Edit paths").performScrollTo().performClick()
        ui.onNodeWithText("Local IP").assertTextContains("192.168.1.42")
        ui.onNodeWithText("Wi-Fi name 2").assertTextContains("Studio, 5 GHz")
    }

    @Test fun anyWifiRequiresConfirmationAndWorksWithNameAccessOff() {
        openHomeWifiEditor(readWifi = false)
        fun chooseAnyWifi() {
            ui.onNodeWithText("Selected Wi-Fi networks").performScrollTo().performClick()
            ui.onNodeWithText("Any Wi-Fi").performClick()
        }
        chooseAnyWifi()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithText("Save device").assertIsNotEnabled()
        chooseAnyWifi()
        ui.onNodeWithText("Allow").performClick()
        ui.onNodeWithText("Wi-Fi name").assertDoesNotExist()
        ui.onNodeWithText("Wi-Fi name access").assertDoesNotExist()
        ui.waitUntil(10_000) { ui.onAllNodes(hasText("Save device") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Save device").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Edit device").fetchSemanticsNodes().isEmpty() }
        val saved = app.settings.value!!.rows("devices").single()
        assertTrue(saved.optBoolean("anyWifi"))
        assertFalse(saved.has("wifi"))
        assertFalse(app.settings.value!!.optBoolean("readWifi"))
        ui.onNodeWithText("Any Wi-Fi").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Wi-Fi name access").assertDoesNotExist()
    }

    @Test fun lanDeviceAndServiceCreateARuleForTheVirtualEndpoint() {
        ui.awaitText("Network")
        app.vault.useTestKey()
        val cfg = initial()
        app.settings.value = cfg.withProfile(cfg.profiles.single().withDefault("direct"))
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("Saved devices").performScrollTo().performClick()
        ui.onNodeWithText("Add device").performClick()
        ui.onNodeWithText("Device name").performTextInput("Home NAS")
        ui.onNodeWithText("Hostname (optional)").performScrollTo().performTextInput("files.home")
        ui.onNodeWithText("Device IP").performScrollTo().performTextInput("192.168.1.42")
        ui.awaitText("198.18.0.1")
        ui.waitUntil(10_000) { ui.onAllNodes(hasText("Save device") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.preview("saved-device-editor", dialogWithText("Save device"))
        ui.onNodeWithText("Save device").performScrollTo().performClick()
        ui.awaitText("Add service")
        val device = app.settings.value!!.rows("devices").single()
        assertEquals("files.home", device.text("hostname"))
        assertEquals("198.18.0.1", device.text("virtual"))
        ui.onNodeWithText("Add service").performScrollTo().performClick()
        ui.onNodeWithText("Service name").performTextInput("Jellyfin")
        ui.onNodeWithText("Port").performTextInput("53")
        ui.onNodeWithText("Save service").assertIsNotEnabled()
        ui.onNodeWithText("Port").performTextReplacement("8096")
        ui.onNodeWithText("Save service").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodes(dialogWithText("Service name")).fetchSemanticsNodes().isEmpty() }
        ui.awaitText("Jellyfin")
        ui.preview("saved-device", dialogWithText("Add service"))
        ui.onNodeWithText("Jellyfin").performScrollTo().performClick()
        ui.onNodeWithText("files.home:8096").assertIsDisplayed()
        ui.onNodeWithText("Preview rules").assertExists()
        ui.onNodeWithText("Test connection").performScrollTo().performClick()
        ui.awaitText("Start Luna Net to check a connection.")
        ui.onNodeWithText("TCP port").assertTextContains("8096")
        ui.onNode(hasText(device.text("virtual")) and hasAnyAncestor(
            dialogWithText("Start Luna Net to check a connection."))).assertExists()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("files.home:8096").assertIsDisplayed()
        ui.onNode(hasText("Create a rule") and hasAnyAncestor(dialogWithText("files.home:8096"))).performScrollTo().performClick()
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().rows("rules").isNotEmpty() }
        val rule = app.settings.value!!.profiles.single().rows("rules").single()
        assertEquals("198.18.0.1", rule.text("ips"))
        assertEquals("lan", rule.text("route"))
        assertEquals("8096", rule.text("ports"))
        assertEquals("tcp", rule.text("protocol"))
    }

    @Test @Config(qualifiers = "en-rUS-w340dp-h600dp")
    fun removingAServiceLeavesTheDeviceUntilItIsRemovedSeparately() {
        ui.awaitText("Network")
        app.vault.useTestKey()
        val service = doc("id" to newId(), "name" to "Print", "protocol" to "tcp", "port" to 631)
        val device = doc("id" to newId(), "name" to "Printer", "route" to "lan", "ip" to "192.168.1.40",
            "virtual" to "198.18.0.4", "services" to JSONArray(listOf(service)))
        app.settings.value = initial().saveDevice(device).change("uiScale" to "1.15")
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("Saved devices").performScrollTo().performClick()
        ui.onNodeWithText("Printer").performClick()
        ui.onNodeWithText("Print").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Edit service").performClick()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("198.18.0.4:631").assertIsDisplayed()
        ui.onNodeWithContentDescription("Edit service").performClick()
        ui.onNodeWithText("Remove service").performScrollTo().performClick()
        ui.onNodeWithText("Remove").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("Edit service").fetchSemanticsNodes().isEmpty() }
        assertTrue(app.settings.value!!.rows("devices").single().rows("services").isEmpty())
        ui.onNodeWithContentDescription("Edit device").performClick()
        ui.onNodeWithText("Remove device").performScrollTo().performClick()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals(device.id, app.settings.value!!.rows("devices").single().id)
        ui.onNodeWithText("Remove device").performScrollTo().performClick()
        ui.onNodeWithText("Remove").performClick()
        ui.waitUntil(10_000) { app.settings.value!!.rows("devices").isEmpty() }
        assertEquals(listOf("198.18.0.4"), app.settings.value!!.values("retiredVirtual"))
    }

    @Test fun peerShortcutsRespectTheSelectedTailnetAndEquivalentIpv6Spellings() {
        val peer = doc("IPs" to JSONArray(listOf("100.64.0.2", "fd7a:115c:a1e0::2")))
        val device = doc("route" to "home", "ip" to "fd7a:115c:a1e0:0:0:0:0:2", "virtual" to "fd91:7573:2::5")
        val cfg = doc("devices" to JSONArray(listOf(device)))
        assertSame(device, cfg.savedPeer("home", peer))
        assertNull(cfg.savedPeer("work", peer))
        assertEquals("[fd91:7573:2::5]:443", device.deviceEndpoint(doc("port" to 443)))
    }
}
