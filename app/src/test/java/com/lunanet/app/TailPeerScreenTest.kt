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
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TailPeerScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val id = newId()
    private val router = doc("ID" to "router", "Name" to "router.home.ts.net", "Online" to true,
        "Exit" to true, "IPs" to JSONArray(listOf("100.64.0.1")), "Routes" to JSONArray(listOf("192.168.3.0/24")))
    private val nas = doc("ID" to "nas", "Name" to "nas.home.ts.net", "Online" to false,
        "IPs" to JSONArray(listOf("100.64.0.2")))

    private fun server(n: Int): Doc {
        val canada = n < 500
        val host = if (canada) "ca-tor-wg-$n" else "nl-ams-wg-$n"
        return doc("ID" to "exit-$n", "Name" to "$host.mullvad.ts.net", "Online" to true,
            "Exit" to true, "Mullvad" to true, "City" to if (canada) "Toronto" else "Amsterdam",
            "Country" to if (canada) "Canada" else "Netherlands", "CountryCode" to if (canada) "CA" else "NL",
            "IPs" to JSONArray(listOf("100.65.${n / 250}.${n % 250 + 1}")))
    }

    private fun link(peers: List<Doc>, ready: Boolean = false) = doc("ID" to id, "State" to "Running",
        "Tail" to doc("State" to "Running", "Suffix" to "home.ts.net", "Peers" to JSONArray(peers), "ExitReady" to ready))

    private fun open(peers: List<Doc>, exit: String = "", scale: String = "1") {
        ui.awaitText("Import VPN file")
        app.vault.useTestKey()
        val network = doc("id" to id, "name" to "Personal network", "host" to "phone", "kind" to "tail", "exit" to exit)
        val cfg = initial().replace("connections", network).change("uiScale" to scale)
        val p = cfg.profiles.single().toggleLink(id, true).change("route" to "direct", "tailRoutes" to true)
        app.settings.value = cfg.withProfile(p)
        app.appliedProfile.value = p
        app.environment.value = doc("network" to "wifi")
        app.links.value = listOf(link(peers, exit.isNotBlank()))
        app.phase.value = Phase.ON
        ui.onNodeWithText("Network").performClick()
        ui.onNodeWithText("Personal network").performScrollTo().performClick()
        ui.awaitText("Names and advanced settings")
    }

    private fun back() = ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
    private fun openExits() = ui.onNode(hasText("Exit node") and hasClickAction()).performScrollTo().performClick()

    @Test fun providerServersStayOutOfDevicesAndAreSearchableByLocationAndAddress() {
        val peers = listOf(nas, router) + List(510, ::server)
        open(peers)
        val application = app
        val cfg = application.settings.value!!
        ui.onNodeWithText("Devices").assertTextContains("1 of 2 online")
        ui.preview("tail-settings", dialogWithText("Names and advanced settings"))
        ui.onNodeWithText("Devices").performClick()
        ui.onNodeWithText("router.home.ts.net").assertIsDisplayed()
        ui.onNodeWithText("192.168.3.0/24", substring = true).assertIsDisplayed()
        ui.onNodeWithText("nas.home.ts.net").assertIsDisplayed()
        ui.onNodeWithText("Offline", substring = true).assertIsDisplayed()
        ui.onNodeWithText("ca-tor", substring = true).assertDoesNotExist()
        ui.preview("tail-devices", dialogWithText("router.home.ts.net"))
        back()
        openExits()
        ui.onNodeWithText("router.home.ts.net").assertIsDisplayed()
        ui.onNodeWithText("Canada").assertTextContains("500 servers")
        ui.onNodeWithText("ca-tor-wg-0").assertDoesNotExist()
        ui.preview("tail-exits", dialogWithText("None"))
        ui.onNodeWithText("Canada").performClick()
        ui.onNodeWithText("ca-tor-wg-0").assertIsDisplayed()
        application.links.value = listOf(Doc(link(peers).toString()))
        ui.onNodeWithText("ca-tor-wg-0").assertIsDisplayed()
        val search = ui.onNodeWithText("Search by name, place or IP")
        search.performTextReplacement("100.65.2.10")
        ui.onNodeWithText("nl-ams-wg-509").assertIsDisplayed()
        search.performTextReplacement("AmsterDAM NL 506")
        ui.onNodeWithText("nl-ams-wg-509").assertDoesNotExist()
        ui.preview("tail-exit-search", dialogWithText("Search by name, place or IP"))
        ui.onNodeWithText("nl-ams-wg-506").performClick()
        ui.onNodeWithText("Exit node").assertTextContains("nl-ams-wg-506", substring = true)
        assertSame(cfg, application.settings.value)
        ui.onNodeWithText("Save changes").performScrollTo().performClick()
        ui.waitUntil(10_000) { application.settings.value?.connection(id)?.text("exit") == "exit-506" }
        val saved = Doc(requireNotNull(application.vault.read("settings")))
        assertEquals("exit-506", saved.connection(id)?.text("exit"))
        assertFalse(saved.toString().contains("mullvad.ts.net"))
        assertEquals(cfg.profiles.single().toString(), saved.profiles.single().toString())
        application.links.value = listOf(link(peers, ready = true))
        ui.awaitDialogsClosed()
        ui.onNodeWithText("Mullvad exit · nl-ams-wg-506").assertIsDisplayed()
        ui.onNodeWithText("Use as default").performScrollTo().assertIsDisplayed()
        ui.preview("tail-network")
        ui.onNodeWithText("Default connection").performScrollTo().performClick()
        ui.onNode(hasText("Default connection") and hasAnyAncestor(isDialog())).performClick()
        ui.onNode(hasText("Personal network") and hasAnyAncestor(isDialog()))
            .assertTextContains("nl-ams-wg-506", substring = true)
        ui.preview("tail-routes", dialogWithText("Personal network"))
        ui.onNode(hasText("Personal network") and hasAnyAncestor(isDialog())).performClick()
        ui.onNode(hasText("Default connection") and hasAnyAncestor(isDialog()))
            .assertTextContains("nl-ams-wg-506", substring = true)
        back()
        ui.awaitDialogsClosed()
        assertEquals("direct", application.settings.value!!.profiles.single().internet)
    }

    @Test fun searchFindsASelectedExitInItsTailnetWithoutAddingServersToTheLibrary() {
        open(listOf(router, server(500)), "exit-500")
        back()
        ui.awaitDialogsClosed()
        val application = app
        val before = application.settings.value!!
        val many = (1..8).fold(before) { cfg, number ->
            cfg.replace("connections", doc("id" to newId(), "kind" to "wg", "name" to "Test VPN $number"))
        }
        application.settings.value = many
        ui.onNodeWithContentDescription("Search VPNs").performClick()
        ui.onNodeWithText("Search by name, provider or location").performTextInput("nl-ams-wg-500")
        ui.onNodeWithText("Personal network").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Test VPN 1").assertDoesNotExist()
        ui.onNodeWithContentDescription("Close search").performClick()
        ui.onNodeWithText("Default connection").performScrollTo().performClick()
        ui.onNode(hasText("Default connection") and hasAnyAncestor(isDialog())).performClick()
        ui.onNodeWithText("Search").performTextInput("mullvad")
        ui.onNode(hasText("Personal network") and hasAnyAncestor(isDialog()))
            .assertTextContains("nl-ams-wg-500", substring = true)
        assertEquals(9, application.settings.value!!.connections.size)
    }

    @Test fun missingExitIsExplicitAndCanBeClearedWithoutChangingTheDefault() {
        open(listOf(router, server(500)), "exit-500")
        val application = app
        openExits()
        ui.onNodeWithText("Selected").assertIsDisplayed()
        application.links.value = listOf(link(listOf(router, server(500).change("Online" to false))))
        ui.onNodeWithText("nl-ams-wg-500").assertTextContains("Offline", substring = true)
        application.links.value = listOf(link(listOf(router)))
        ui.onNode(hasText("Selected exit unavailable") and hasAnyAncestor(dialogWithText("None"))).assertIsDisplayed()
        ui.onNodeWithText("router.home.ts.net").performClick()
        ui.onNodeWithText("Exit node").assertTextContains("router.home.ts.net")
        back()
        ui.awaitDialogsClosed()
        assertEquals("exit-500", application.settings.value!!.connection(id)?.text("exit"))
        ui.onNodeWithText("Personal network").performClick()
        openExits()
        ui.onNodeWithText("None").performClick()
        ui.onNodeWithText("Save changes").performScrollTo().performClick()
        ui.waitUntil(10_000) { application.settings.value?.connection(id)?.text("exit") == "" }
        assertEquals("direct", application.settings.value!!.profiles.single().internet)
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night")
    fun longListHandlesUnknownLocationsAndDeviceSearchOnSmallScreens() {
        val devices = List(45) { nas.change("Name" to "nas-$it.home.ts.net", "ID" to "nas-$it") }
        val unknown = server(700).change("Country" to null, "CountryCode" to null, "City" to null)
        open(devices + List(510, ::server) + unknown, scale = "1.2")
        ui.onNodeWithText("Devices").performScrollTo().performClick()
        ui.onNodeWithText("Search devices, IPs or subnets").performTextInput("nas-44")
        ui.onNodeWithText("nas-44.home.ts.net").assertIsDisplayed()
        back()
        openExits()
        ui.onNodeWithText("Search by name, place or IP").performTextInput("wg-700")
        ui.onNodeWithText("Mullvad · Other locations").assertIsDisplayed()
        ui.onNodeWithText("nl-ams-wg-700").assertIsDisplayed()
        ui.preview("tail-exits-small", dialogWithText("Mullvad · Other locations"))
        ui.onNodeWithContentDescription("Clear search").performClick()
        ui.onNodeWithText("None").assertIsDisplayed()
        back()
        ui.onNodeWithText("Devices").assertTextContains("0 of 45 online")
    }
}
