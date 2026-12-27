package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class VpnGroupsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    @Before fun setup() {
        ui.awaitText("Rules")
        app.vault.useTestKey()
    }

    private fun collection(count: Int = 5, group: String = "Travel"): Doc {
        val vpn = doc("kind" to "wg", "group" to group, "provider" to "Proton VPN",
            "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")),
            "dns" to JSONArray(listOf("10.0.0.1")))
        val servers = (1..count).map { vpn.change("id" to "vpn-$it", "name" to "Zürich $it") }
        val tail = doc("id" to "tail", "name" to "Tailscale", "kind" to "tail")
        val library = if (group.isEmpty()) initial() else initial().createVpnFolder(group)
        val cfg = library.change("connections" to JSONArray(servers + tail))
        val rule = newRule().change("name" to "Home servers", "ips" to "local", "route" to "direct")
        return cfg.withProfile(cfg.planFor(cfg.profiles.single(), ModeChoice(NetMode.BOTH, "vpn-1", listOf("tail")))
            .replace("rules", rule)).change("theme" to "DARK")
    }

    @Test fun renameKeepsRouteReferencesAndMembershipSeparateAcrossProfiles() {
        val base = collection()
        val route = "group:Travel"
        val first = base.profiles.single().change("route" to route, "dnsFallback" to route,
            "customPlan" to doc("dns" to route, "fallback" to route))
            .createRuleFolder("Travel")
            .replace("rules", newRule().change("route" to route, "dns" to route, "ruleGroup" to "Travel"))
        val second = initial().profiles.single().change("fallback" to route, "name" to "Work")
        val before = base.withProfile(first).withProfile(second)
        val updated = before.renameVpnGroup("Travel", "Europe")
        assertEquals(listOf("Travel"), before.vpnGroupNames())
        assertEquals("group:Europe", updated.profiles.first().internet)
        assertEquals("group:Europe", updated.profiles.first().text("dnsFallback"))
        assertEquals("group:Europe", updated.profiles.last().text("fallback"))
        assertEquals("group:Europe", updated.profiles.first().getJSONObject("customPlan").text("dns"))
        assertEquals("group:Europe", updated.profiles.first().getJSONObject("customPlan").text("fallback"))
        val rules = updated.profiles.first().rows("rules")
        assertEquals("direct", rules.first().text("route"))
        assertEquals("group:Europe", rules.last().text("route"))
        assertEquals("group:Europe", rules.last().text("dns"))
        assertEquals("Travel", rules.last().text("ruleGroup"))
        assertEquals(first.activeIds, updated.profiles.first().activeIds)
        val mixed = updated.moveToVpnGroup(setOf("tail"), "Europe")
        assertFalse(mixed.connection("tail")!!.matchesConnection("group:Europe"))
        assertTrue(mixed.connection("vpn-1")!!.matchesConnection("group:Europe"))
        assertThrows(InvalidSettings::class.java) {
            mixed.moveToVpnGroup(mixed.connections.filter { it.isVpn }.map { it.id }.toSet(), "Other")
        }
        assertFalse(updated.moveToVpnGroup(setOf("tail"), "Private").routes().containsKey("group:Private"))
    }

    @Test fun bulkGroupMatchingVpnsAndRenameWithoutReorderingOrChangingMode() {
        val cfg = collection(100, "")
        app.settings.value = cfg
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("Folders").performClick()
        ui.onNodeWithText("Move connections").performClick()
        ui.onNodeWithText("Search by name, provider or folder").performTextInput("Proton")
        ui.onNodeWithText("Select matches").performClick()
        ui.onNodeWithText("Move (100)").performClick()
        ui.onNodeWithText("New folder").performClick()
        ui.onNodeWithText("Folder name").performTextInput("Europe")
        ui.onNodeWithText("Create").performClick()
        ui.awaitDialogsClosed()
        ui.onNodeWithText("Zürich 2").assertDoesNotExist()
        ui.onNodeWithText("Europe").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Rename folder Europe").performClick()
        ui.onNodeWithText("Folder name").performTextReplacement("Travel")
        ui.onNodeWithText("Rename").performClick()
        ui.awaitText("Travel")
        ui.preview("vpn-groups")
        val saved = Doc(requireNotNull(app.vault.read("settings")))
        assertEquals(cfg.profiles.single().toString(), saved.profiles.single().toString())
        assertEquals(cfg.connections.map { it.id }, saved.connections.map { it.id })
        assertEquals(100, saved.connections.count { it.vpnGroup == "Travel" })
        assertEquals("", saved.connection("tail")!!.vpnGroup)
    }

    @Test fun aLongLibraryKeepsItsControlsWithinReachAndShowsFilteredResultsFromTheTop() {
        val cfg = collection(90, "")
        app.settings.value = cfg.replace("connections", requireNotNull(cfg.connection("vpn-5")).change("favorite" to true))
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(45)
        ui.onNodeWithText("Zürich 1").assertDoesNotExist()
        ui.onNodeWithContentDescription("Search VPNs").assertIsDisplayed()
        ui.onNodeWithContentDescription("Favorites").assertIsDisplayed().performClick()
        ui.onNodeWithText("Zürich 5").assertIsDisplayed()
        ui.onNodeWithContentDescription("All").performClick()
        ui.onNodeWithText("Zürich 1").assertIsDisplayed()
    }

    @Test fun searchAndFiltersFindMembersOfClosedFoldersAndKeepTheLibraryIntact() {
        val cfg = collection(4)
        val second = requireNotNull(cfg.connection("vpn-2")).change("favorite" to true)
        val last = requireNotNull(cfg.connection("vpn-4")).change("favorite" to true)
        app.settings.value = cfg.replace("connections", second).replace("connections", last)
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("Travel").assertIsDisplayed()
        ui.onNodeWithText("Zürich 2").assertDoesNotExist()

        ui.onNodeWithContentDescription("Favorites").performClick()
        ui.onNodeWithText("Zürich 2").assertIsDisplayed()
        ui.onNodeWithText("Zürich 4").assertIsDisplayed()
        ui.onNodeWithContentDescription("Search VPNs").performClick()
        val search = ui.onNodeWithText("Search by name, provider or location")
        search.assertIsFocused().performTextInput("  4  travel Proton ")
        ui.onNodeWithText("Zürich 4").assertIsDisplayed()
        ui.onNodeWithText("Zürich 2").assertDoesNotExist()
        ui.onNodeWithContentDescription("Clear search").performClick()
        ui.onNodeWithText("Zürich 2").assertIsDisplayed()
        ui.onNodeWithText("Zürich 1").assertDoesNotExist()
        ui.onNodeWithContentDescription("Close search").performClick()
        ui.onNodeWithContentDescription("Favorites").assertIsSelected()
        ui.onNodeWithContentDescription("All").performClick()
        ui.onNodeWithText("Travel").assertIsDisplayed()
        ui.onNodeWithText("Zürich 2").assertDoesNotExist()
    }

    @Test fun createFolderBeforeImportAndCancelAnotherWithoutLosingAddMenu() {
        app.settings.value = initial()
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("New folder").performClick()
        ui.onNodeWithText("Folder name").performTextInput("Travel")
        ui.onNodeWithText("Create folder").performClick()
        ui.awaitDialogsClosed()
        ui.onNodeWithText("Travel").assertIsDisplayed()
        ui.onNodeWithText("Add").performClick()
        ui.onNodeWithText("New folder").performClick()
        ui.onNodeWithText("Folder name").performTextInput("Office")
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Folder name").assertDoesNotExist()
        ui.onNodeWithText("Import VPN file").assertIsDisplayed()
        assertEquals(listOf("Travel"), app.settings.value!!.vpnGroupNames())
    }

    @Test fun makeEmptyFolderThenMoveIndividualConnectionsInAndOut() {
        val cfg = collection(2, "")
        app.settings.value = cfg
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("Add").performClick()
        ui.onNodeWithText("New folder").performClick()
        ui.onNodeWithText("Folder name").performTextInput("Work")
        ui.onNodeWithText("Create folder").assertIsEnabled().performClick()
        ui.awaitDialogsClosed()
        ui.onNodeWithText("Work").assertIsDisplayed()
        ui.onNodeWithText("Empty").assertIsDisplayed()
        ui.onNodeWithText("Add connections").assertIsDisplayed()
        ui.onNodeWithContentDescription("Options for Zürich 1").performScrollTo().performClick()
        ui.preview("vpn-options", dialogWithText("Move to folder"))
        ui.onNodeWithText("Move to folder").performClick()
        ui.preview("vpn-destination", dialogWithText("New folder"))
        ui.onNode(hasText("Work") and hasAnyAncestor(isDialog())).performClick()
        ui.awaitDialogsClosed()
        assertEquals("Work", app.settings.value!!.connection("vpn-1")!!.vpnGroup)
        ui.onNodeWithContentDescription("Options for Zürich 1").performScrollTo().performClick()
        ui.onNodeWithText("Move to folder").performClick()
        ui.onNodeWithText("Remove from folder").performClick()
        ui.awaitDialogsClosed()
        ui.onNodeWithContentDescription("Delete folder Work").performClick()
        ui.onNodeWithText("Delete").performClick()
        ui.waitUntil(10_000) { app.settings.value!!.vpnGroupNames().isEmpty() }
        val saved = Doc(requireNotNull(app.vault.read("settings")))
        assertEquals("", saved.connection("vpn-1")!!.vpnGroup)
        assertEquals(cfg.profiles.single().toString(), saved.profiles.single().toString())
    }

    @Test fun creatingALateFolderRevealsItsActionsInALongLibrary() {
        val cfg = collection(30)
        val folders = cfg.connections.indices.map { "Group $it" }
        app.settings.value = cfg.change(
            "vpnFolders" to JSONArray(folders),
            "connections" to JSONArray(cfg.connections.mapIndexed { i, c -> c.change("group" to folders[i]) }),
        )
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("Folders").performClick()
        ui.onNodeWithText("New folder").performClick()
        ui.onNodeWithText("Folder name").performTextInput("Travel")
        ui.onNodeWithText("Create folder").performClick()
        ui.awaitDialogsClosed()
        ui.onNodeWithText("Travel").assertIsDisplayed()
        ui.onNodeWithText("Add connections").assertIsDisplayed()
    }

    @Test fun createWithMembersThenAddFromInsideFolder() {
        app.settings.value = collection(4)
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("Folders").performClick()
        ui.onNodeWithText("New folder").performClick()
        ui.onNodeWithText("Folder name").performTextInput("travel")
        ui.onNodeWithText("Create folder").assertIsNotEnabled()
        ui.onNodeWithText("Folder name").performTextReplacement("Work")
        ui.onNode(hasText("Zürich 2") and hasAnyAncestor(isDialog())).performClick()
        ui.onNode(hasText("Tailscale") and hasAnyAncestor(isDialog())).performClick()
        ui.preview("new-vpn-folder", dialogWithText("Add connections (optional)"))
        ui.onNodeWithText("Create folder").performClick()
        ui.awaitDialogsClosed()
        ui.onNodeWithContentDescription("Delete folder Work").assertDoesNotExist()
        ui.onNodeWithText("Add connections").performClick()
        ui.onNode(hasText("Zürich 2") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        ui.onNode(hasText("Zürich 3") and hasAnyAncestor(isDialog())).performClick()
        ui.onNodeWithText("Add (1)").performClick()
        ui.awaitDialogsClosed()
        val saved = Doc(requireNotNull(app.vault.read("settings")))
        assertEquals(listOf("vpn-2", "vpn-3", "tail"), saved.connections.filter { it.vpnGroup == "Work" }.map { it.id })
        assertEquals("Travel", saved.connection("vpn-1")!!.vpnGroup)
        ui.preview("vpn-folder-open")
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp")
    fun compactFoldersAndFilterBarChangeTheVisibleConnections() {
        app.settings.value = collection(2, "").change("uiScale" to "1.2")
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.preview("network-compact")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("Tailscale"))
        ui.onNodeWithContentDescription("Tailscale").performScrollTo().performClick().assertIsSelected()
        ui.onNodeWithContentDescription("Options for Zürich 1").assertDoesNotExist()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("Options for Tailscale"))
        ui.onNodeWithContentDescription("Options for Tailscale").assertIsDisplayed()
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        ui.onNodeWithText("Add").assertIsDisplayed()
        ui.preview("vpn-compact")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("WireGuard"))
        ui.onNodeWithContentDescription("WireGuard").performClick().assertIsSelected()
        ui.onNodeWithContentDescription("Options for Tailscale").assertDoesNotExist()
        ui.onNodeWithText("Folders").performScrollTo().performClick()
        ui.onNodeWithText("New folder").performClick()
        ui.onNodeWithText("Folder name").performTextInput("Devices")
        ui.onNodeWithText("Create folder").assertIsDisplayed().performClick()
        ui.awaitDialogsClosed()
        ui.onNodeWithContentDescription("All").assertIsSelected()
        ui.onNodeWithText("Devices").performScrollTo().assertIsDisplayed()
    }

    @Test fun autoMatchAndTheActualNetworkNamedTailscaleAreDistinct() {
        app.settings.value = collection()
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.preview("automatic-tailscale")
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Home servers").performScrollTo().performClick()
        val backup = ui.onNodeWithText("If that fails")
        backup.performScrollTo().performClick()
        ui.onNodeWithText("Auto-match a Tailscale network").assertIsDisplayed()
        val named = ui.onNode(hasText("Tailscale") and hasText("Saved Tailscale network", substring = true))
        named.assertIsDisplayed()
        ui.preview("tailscale-choices", dialogWithText("Auto-match a Tailscale network"))
        named.performClick()
        backup.assertTextContains("Saved Tailscale network · Tailscale")
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        assertEquals("tail", app.settings.value!!.profiles.single().rows("rules").single().text("fallback"))
    }

    @Test fun chooseGroupOrIndividualServerAndFindMembersInClosedFolders() {
        app.settings.value = collection(100)
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Home servers").performScrollTo().performClick()
        val action = ui.onNodeWithText("What should happen?")
        action.performScrollTo().performClick()
        ui.onNodeWithText("Use the default connection").assertIsDisplayed()
        ui.onNodeWithText("Zürich 1").assertDoesNotExist()
        ui.onNodeWithText("Travel").performClick()
        ui.preview("grouped-routes", dialogWithText("Any VPN in Travel"))
        ui.onNodeWithText("Any VPN in Travel").performClick()
        action.assertTextContains("Group · Travel").performClick()
        ui.onNodeWithText("Search").performTextInput("travel 100 Proton")
        ui.onNodeWithText("Zürich 100").performClick()
        action.assertTextContains("Zürich 100")
    }
}
