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
internal class NetworkPageTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val network get() = ui.onNode(hasText("Network") and hasClickAction())
    private val fixedServer get() = ui.onNode(hasText("Fixed server") and hasAnyAncestor(dialogWithText("Server selection")))

    @Before fun setup() {
        ui.awaitText("Activity")
        app.vault.useTestKey()
    }

    private fun save(): Doc {
        ui.onNodeWithText("Save changes").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        network.assertIsSelected()
        return Doc(requireNotNull(app.vault.read("settings"))).profile(Doc())
    }

    @Test fun setupAndDnsDoNotRequireAnySavedServers() {
        val cfg = initial()
        app.settings.value = cfg
        network.performClick()
        ui.onNodeWithText("Choose a connection").assertIsDisplayed()
        ui.onNodeWithText("If it fails").assertDoesNotExist()
        ui.onNodeWithText("Import VPN file").assertIsDisplayed()
        ui.onNodeWithText("Default connection").performClick()
        ui.onNode(hasText("Default connection") and hasAnyAncestor(isDialog())).performClick()
        ui.onNodeWithText("Regular internet · no VPN").performClick()
        assertEquals("direct", save().internet)
        ui.onNodeWithText("If it fails").assertTextContains("Block affected traffic")
        ui.onNodeWithText("DNS").assertTextContains("Wi-Fi or mobile DNS").performClick()
        ui.onNodeWithText("Where DNS lookups go").performClick()
        ui.onNodeWithText("Block").performClick()
        val saved = save()
        assertEquals("block", saved.text("dns"))
        assertEquals("direct", saved.internet)
        ui.onNodeWithText("DNS").assertTextContains("Lookups blocked")
        assertEquals(Phase.OFF, app.phase.value)
    }

    @Test fun firewallProtectionsAreExplicitAndOnlyChangeTheCurrentProfile() {
        val cfg = initial().change("theme" to "DARK")
        val profile = cfg.profiles.single().withDefault("direct")
            .replace("rules", newRule().change("ips" to "192.168.1.0/24", "route" to "block"))
        val work = initial().profiles.single().change("name" to "Work")
        app.settings.value = cfg.withProfile(profile).withProfile(work)
        app.applyTestProfile(profile)
        app.phase.value = Phase.ON
        network.performClick()
        ui.onNodeWithText("Automatic Tailscale routing").assertDoesNotExist()
        ui.onNodeWithText("No VPNs or Tailscale networks").assertIsDisplayed()
        ui.preview("network-firewall")
        ui.onNodeWithText("Extra protection").assertTextContains("Off").performClick()
        ui.onNodeWithText("Block traffic outside the VPN").assertIsOff().performClick()
        ui.onNodeWithContentDescription("Close").performClick()
        assertFalse(app.settings.value!!.profile(Doc()).optBoolean("noDirect"))
        ui.onNodeWithText("Extra protection").performClick()
        ui.onNodeWithText("Block traffic outside the VPN").assertIsOff()
        ui.onNodeWithText("Block unidentified apps").assertIsOff().performClick()
        ui.preview("network-safeguards", isDialog())
        val saved = save()
        assertTrue(saved.optBoolean("requireOwner"))
        assertFalse(saved.optBoolean("noDirect"))
        assertEquals("direct", saved.internet)
        assertEquals(profile.getJSONArray("rules").toString(), saved.getJSONArray("rules").toString())
        assertEquals(work.toString(), app.settings.value!!.profiles.single { it.id == work.id }.toString())
        ui.onNodeWithText("Unidentified apps blocked").assertIsDisplayed()
    }

    @Test fun backupPreviewsTheChangeToCustomModeBeforeSaving() {
        val vpn = exampleServer()
        val cfg = initial().replace("connections", vpn)
        val profile = cfg.planFor(cfg.profiles.single(), ModeChoice(NetMode.VPN, vpn.id))
        app.settings.value = cfg.withProfile(profile)
        network.performClick()
        ui.onNodeWithText("If it fails").performClick()
        ui.onNodeWithText("Regular internet · no VPN").performClick()
        ui.onNodeWithText("Saving switches Home to Custom mode.").performScrollTo().assertIsDisplayed()
        assertEquals(NetMode.VPN, cfg.modeOf(app.settings.value!!.profile(Doc())))
        assertEquals(NetMode.CUSTOM, cfg.modeOf(save()))
    }

    @Test fun choosingAProviderRequiresReviewAndKeepsOtherRoutesAndServerPreferencesIndependent() {
        val first = exampleServer().change("id" to newId(), "provider" to "Example")
        val second = first.change("id" to newId(), "name" to "Lyon")
        val off = first.change("id" to newId(), "provider" to "Other")
        val cfg = initial().change("connections" to JSONArray(listOf(first, second, off)))
        val profile = cfg.profiles.single().withDefault(first.id).toggleLink(first.id, true)
            .toggleLink(second.id, true).change("dns" to first.id)
        app.settings.value = cfg.withProfile(profile)
        app.applyTestProfile(profile)
        app.phase.value = Phase.ON
        app.links.value = listOf(
            doc("ID" to first.id, "State" to "Handshake", "Load" to doc("Down" to 4194304, "Up" to 262144),
                "Quality" to doc("LatencyMs" to 26, "Attempts" to 11, "Successes" to 11, "DownBps" to 2621440)),
            doc("ID" to second.id, "State" to "Handshake", "Load" to doc()),
        )
        ui.onNodeWithText("Default connection").assertTextContains("Fixed server", substring = true)
        ui.onNodeWithText("Example · Lyon").assertTextContains("No traffic assigned", substring = true)
        ui.preview("home-fixed-server")
        network.performClick()
        ui.onNodeWithText("Server selection").assertTextContains("Fixed server").performScrollTo().performClick()
        fixedServer.assertIsSelected().assertTextContains("Example · Zürich")
        ui.onNodeWithText("Profile settings").assertExists()
        ui.preview("fixed-server", dialogWithText("Server selection"))
        ui.onNodeWithText("Automatic").assertIsNotSelected().performClick()
        ui.onNodeWithText("Provider · Other", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Provider · Example", substring = true).performClick()
        val review = dialogWithText("Internet access")
        ui.onNode(hasText("Default connection") and hasAnyAncestor(review)).assertTextContains("Provider · Example")
        assertEquals(first.id, app.settings.value!!.profile(Doc()).internet)
        ui.onNode(hasText("Save changes") and hasAnyAncestor(review)).performScrollTo().performClick()
        ui.waitUntil(5_000) { ui.onAllNodes(review).fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithText("Profile settings").performScrollTo().performClick()
        ui.onNodeWithText("Choose servers by").performClick()
        ui.onNodeWithText("High transfer speeds").performScrollTo().performClick()
        ui.onNodeWithText("Reuse and rotation").performClick()
        ui.onNodeWithText("Per app and destination").performScrollTo().performClick()
        ui.preview("server-selection", dialogWithText("Reuse and rotation"))
        ui.onNodeWithText("For up to").performClick()
        ui.onNodeWithText("Custom").performClick()
        val minutes = ui.onNode(hasSetTextAction() and hasText("Minutes", substring = true))
        minutes.performScrollTo().performTextReplacement("1441")
        ui.onNodeWithText("Save changes").assertIsNotEnabled()
        minutes.performTextReplacement("42")
        ui.onNodeWithText("Save changes").performScrollTo().performClick()
        ui.waitUntil(5_000) { ui.onAllNodes(dialogWithText("Choose servers by")).fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithContentDescription("Close").performClick()
        ui.awaitDialogsClosed()
        val saved = Doc(requireNotNull(app.vault.read("settings"))).profile(Doc())
        assertEquals(ServerSelection("speed", "appDestination", 42), saved.serverSelection)
        assertEquals("provider:Example", saved.internet)
        assertEquals(first.id, saved.text("dns"))
        assertEquals(profile.activeIds, saved.activeIds)
        ui.onNodeWithText("Server selection").assertTextContains("Automatic · High transfer speeds")
    }

    @Test fun returningToOneServerKeepsAutomaticRuleExceptionsAndOtherSelectedVpns() {
        val first = exampleServer().change("id" to newId(), "provider" to "Example")
        val second = first.change("id" to newId(), "name" to "Lyon")
        val cfg = initial().change("connections" to JSONArray(listOf(first, second)))
        val options = ServerSelection("latency", "app", 15)
        val rule = newRule().change("apps" to "example.reader", "route" to "provider:Example")
        val profile = options.applyTo(cfg.profiles.single().withDefault("provider:Example")
            .toggleLink(first.id, true).toggleLink(second.id, true).replace("rules", rule))
        app.settings.value = cfg.withProfile(profile)
        network.performClick()
        ui.onNodeWithText("Server selection").performClick()
        fixedServer.assertIsNotSelected().performClick()
        ui.onNode(hasText("Lyon") and hasAnyAncestor(dialogWithText("Choose a fixed server"))).performClick()
        assertEquals("provider:Example", app.settings.value!!.profile(Doc()).internet)
        val review = dialogWithText("Internet access")
        ui.onNode(hasText("Save changes") and hasAnyAncestor(review)).performScrollTo().performClick()
        ui.waitUntil(5_000) { ui.onAllNodes(review).fetchSemanticsNodes().isEmpty() }
        fixedServer.assertIsSelected().assertTextContains("Example · Lyon")
        ui.onNodeWithText("Applies to 1 rule only").assertIsDisplayed()
        ui.onNodeWithText("Profile settings").assertTextContains("Fast connections", substring = true)
        ui.preview("fixed-server-rule", dialogWithText("Server selection"))
        val saved = Doc(requireNotNull(app.vault.read("settings"))).profile(Doc())
        assertEquals(second.id, saved.internet)
        assertEquals(profile.activeIds, saved.activeIds)
        assertEquals("provider:Example", saved.rows("rules").single().text("route"))
        assertEquals(options, saved.serverSelection)
        assertTrue(saved.text("fallback").isEmpty())
    }

    @Test fun aRuleFolderCanBalanceAndRotateWhileTheDefaultAndOtherProvidersKeepTheirSettings() {
        val first = exampleServer().change("id" to newId(), "provider" to "Example")
        val second = first.change("id" to newId(), "group" to "Video", "name" to "Lyon")
        val third = second.change("id" to newId(), "name" to "Madrid")
        val cfg = initial().change("connections" to JSONArray(listOf(first, second, third)),
            "vpnFolders" to JSONArray(listOf("Video")), "uiScale" to "1.2", "theme" to "DARK")
        val rule = newRule().change("apps" to "example.player", "route" to "group:Video")
        val options = ServerSelection("latency", "app", 15)
        val profile = options.applyTo(cfg.profiles.single().withDefault(first.id).toggleLink(first.id, true)
            .toggleLink(second.id, true).toggleLink(third.id, true).withIdleMinutes(third.id, 5).replace("rules", rule))
        app.settings.value = cfg.withProfile(profile)
        network.performClick()
        ui.onNodeWithText("Server selection").performScrollTo().performClick()
        ui.onNodeWithText("Providers and folders").performScrollTo().performClick()
        fun edit() = ui.onNode(hasText("Folder · Video") and hasClickAction()).performClick()
        fun saveFolder(): Doc {
            ui.onNodeWithText("Save changes").performScrollTo().performClick()
            ui.waitUntil(5_000) { ui.onAllNodesWithText("Use profile settings").fetchSemanticsNodes().isEmpty() }
            return Doc(requireNotNull(app.vault.read("settings"))).profile(Doc())
        }
        edit()
        ui.onNodeWithText("Use profile settings").assertIsOn().performClick()
        ui.onNodeWithText("Choose servers by").performScrollTo().performClick()
        ui.onNodeWithText("Weighted").performScrollTo().performClick()
        ui.onNodeWithText("Include waiting VPNs").assertIsOff().performScrollTo().performClick()
        ui.onNodeWithText("Server weights").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Weight for Example · Zürich").assertDoesNotExist()
        val weight = ui.onNode(hasSetTextAction() and hasAnyAncestor(hasContentDescription("Weight for Example · Lyon")))
        weight.performTextReplacement("101")
        ui.onNodeWithText("Done").assertIsNotEnabled()
        weight.performTextReplacement("3")
        ui.onNodeWithText("Done").performClick()
        ui.onNodeWithText("Reuse and rotation").performScrollTo().performClick()
        ui.onNodeWithText("At intervals").performScrollTo().performClick()
        ui.onNodeWithText("Rotate every").assertTextContains("15 minutes")
        ui.onNodeWithText("Reuse and rotation").performScrollTo().performClick()
        ui.onNodeWithText("Between sessions").performScrollTo().performClick()
        ui.onNodeWithText("New session after").performScrollTo().performClick()
        ui.onNodeWithText("5 minutes").performClick()
        ui.preview("folder-rotation", dialogWithText("New session after"))
        val saved = saveFolder()
        assertEquals(ServerSelection("weighted", "app", 5, "session", mapOf(second.id to 3), true),
            saved.selectionFor("group:Video"))
        assertEquals(options, saved.selectionFor("provider:Example"))
        assertEquals(first.id, saved.internet)
        edit()
        ui.onNodeWithText("Use profile settings").assertIsOff().performClick()
        val reset = saveFolder()
        assertTrue(reset.poolSelections.isEmpty())
        assertEquals(options, reset.selectionFor("group:Video"))
    }

    @Test fun directBackupRequiresReviewAndLeavesDnsAndTheDefaultVpnAlone() {
        val vpn = doc("id" to "ch", "name" to "Zürich", "kind" to "wg", "provider" to "Proton VPN",
            "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")),
            "dns" to JSONArray(listOf("10.0.0.1")))
        val cfg = initial().replace("connections", vpn)
        val profile = cfg.planFor(cfg.profiles.single(), ModeChoice(NetMode.VPN, vpn.id))
            .change("dns" to vpn.id)
        app.settings.value = cfg.withProfile(profile)
        network.performClick()
        ui.onNodeWithText("If it fails").performClick()
        ui.onNodeWithText("Regular internet · no VPN").performClick()
        ui.onNodeWithText("Apps can go online without a VPN if this fails.").assertIsDisplayed()
        ui.onNodeWithContentDescription("Close").performClick()
        assertEquals("", app.settings.value!!.profile(Doc()).text("fallback"))
        ui.onNodeWithText("If it fails").performClick()
        ui.onNodeWithText("Regular internet · no VPN").performClick()
        val saved = save()
        assertEquals(vpn.id, saved.internet)
        assertEquals(vpn.id, saved.text("dns"))
        assertEquals("direct", saved.text("fallback"))
        ui.onNodeWithText("Use regular internet without a VPN").assertIsDisplayed()
    }
}
