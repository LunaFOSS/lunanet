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
internal class SystemRuleScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val title = "Automatic Tailscale routing"
    private val tailId = newId()
    private val subnet = "192.168.42.0/24"

    @Before fun startOnHome() {
        ui.awaitText("Rules")
        app.vault.useTestKey()
    }

    private fun setup(enabled: Boolean): Doc {
        val vpn = doc("id" to "vpn", "kind" to "wg", "name" to "Zürich", "provider" to "Proton VPN",
            "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")),
            "dns" to JSONArray(listOf("10.0.0.1")))
        val tail = doc("id" to tailId, "kind" to "tail", "name" to "Home network")
        val cfg = initial().replace("connections", vpn).replace("connections", tail)
        val rule = newRule().change("name" to "LAN outside the VPN", "ips" to "local", "route" to "direct")
        val p = cfg.planFor(cfg.profiles.single(), ModeChoice(NetMode.BOTH, vpn.id, listOf(tail.id)))
            .change("tailRoutes" to enabled).replace("rules", rule)
        return cfg.withProfile(p)
    }

    private fun openNetwork() {
        ui.onNode(hasText("Network") and hasClickAction()).performClick().assertIsSelected()
    }

    @Test fun automaticRoutingRequiresTailscaleButSavedDevicesAreAlwaysAvailable() {
        app.settings.value = initial()
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Your rules").assertIsDisplayed()
        ui.onNodeWithText("Filter lists").assertIsDisplayed()
        ui.onNodeWithText("Defaults").assertDoesNotExist()
        ui.onNodeWithText("Default connection").assertDoesNotExist()
        openNetwork()
        ui.onNodeWithText("System rules").assertDoesNotExist()
        ui.onNodeWithText(title).assertDoesNotExist()
        ui.onNodeWithText("Saved devices").assertIsDisplayed()
        ui.onNodeWithContentDescription(title).assertDoesNotExist()
    }

    @Test fun privateDevicesAndDefaultConnectionEditOneProfileSetting() {
        val cfg = setup(enabled = false)
        val other = initial().profiles.single().change("name" to "Work", "tailRoutes" to false)
        val userRules = cfg.profiles.single().getJSONArray("rules").toString()
        app.settings.value = cfg.withProfile(other)
        fun checkSaved(enabled: Boolean) {
            val stored = Doc(requireNotNull(app.vault.read("settings")))
            val current = stored.profile(Doc())
            assertEquals(cfg.profiles.single().id, current.id)
            assertEquals(enabled, current.optBoolean("tailRoutes"))
            assertEquals(userRules, current.getJSONArray("rules").toString())
            assertEquals(other.toString(), stored.profiles.single { it.id == other.id }.toString())
        }

        openNetwork()
        ui.onNodeWithText("System rules").assertDoesNotExist()
        ui.onNodeWithText(title).assertIsDisplayed()
        val switch = ui.onNodeWithContentDescription(title)
        switch.assertIsOff().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profile(Doc()).optBoolean("tailRoutes") }
        switch.assertIsOn()
        checkSaved(true)

        switch.performClick()
        ui.onNodeWithText("Turn off automatic Tailscale routing?").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        switch.assertIsOn()
        checkSaved(true)

        ui.onNodeWithText("Default connection").performClick()
        val toggle = ui.onNode(hasText(title) and hasAnyAncestor(isDialog()))
        toggle.performScrollTo().assertIsOn().performClick().assertIsOff()
        checkSaved(true)
        ui.onNodeWithText("Save changes").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        switch.assertIsOff()
        checkSaved(false)
        ui.onNodeWithText("DNS").performClick()
        ui.onNodeWithText("Website lookups (DNS)").assertIsDisplayed()
        ui.onNodeWithText("Where DNS lookups go").assertIsDisplayed()
    }

    @Test fun directRuleKeepsMatchingTailscaleBackupUntilPrimaryChangesToVpn() {
        app.settings.value = setup(enabled = true)
        ui.onNodeWithText("Rules").performClick()
        val rule = ui.onNodeWithText("LAN outside the VPN")
        val matching = "Auto-match a Tailscale network"
        val backup = ui.onNodeWithText("If that fails")
        val primary = ui.onNodeWithText("What should happen?")
        rule.performScrollTo().performClick()
        backup.performScrollTo().performClick()
        ui.onNodeWithText("Use the only connected Tailscale network", substring = true).assertIsDisplayed()
        ui.onNodeWithText(matching).performClick()
        ui.onNodeWithContentDescription("How Tailscale backup works").performScrollTo().performClick()
        ui.onNodeWithText("Matching network").assertIsDisplayed()
        ui.onNodeWithText("Selected network").assertDoesNotExist()
        ui.onNodeWithText("Done").performClick()
        ui.onNodeWithText("otherwise via the matching Tailscale network", substring = true).assertExists()
        ui.onNodeWithText("Save rule").performScrollTo()
        primary.assertTextContains("Regular internet · no VPN").assertIsDisplayed()
        backup.assertTextContains(matching).assertIsDisplayed()
        ui.preview("direct-first", dialogWithText("Edit rule"))
        ui.onNodeWithText("Save rule").performClick()
        ui.awaitDialogsClosed()
        val saved = Doc(requireNotNull(app.vault.read("settings"))).profiles.single().rows("rules").single()
        assertEquals("direct", saved.text("route"))
        assertEquals("tail:auto", saved.text("fallback"))
        assertEquals("local", saved.text("ips"))

        rule.performScrollTo().performClick()
        backup.performScrollTo().assertTextContains(matching)
        primary.performScrollTo().performClick()
        ui.onNode(hasText("Zürich") and hasAnyAncestor(isDialog())).performClick()
        primary.assertTextContains("Zürich")
        backup.assertTextContains("Block until available").performScrollTo().performClick()
        ui.onNodeWithText("Home network").assertIsDisplayed()
        ui.onNodeWithText(matching).assertDoesNotExist()
    }

    @Test fun namedBackupUsesTheSameLocalRouteCheckAndKeepsTheSelectedNetwork() {
        app.settings.value = setup(enabled = false)
        ui.onNodeWithText("Rules").performClick()
        val rule = ui.onNodeWithText("LAN outside the VPN")
        val backup = ui.onNodeWithText("If that fails")
        rule.performScrollTo().performClick()
        backup.performScrollTo().performClick()
        ui.onNodeWithText("Home network").performClick()
        backup.assertTextContains("Saved Tailscale network · Home network")
        ui.onNodeWithText("Luna skips the direct attempt", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("How Tailscale backup works").performScrollTo().performClick()
        ui.onNodeWithText("Selected network").assertIsDisplayed()
        ui.onNodeWithText("Only Home network", substring = true).assertIsDisplayed()
        ui.onNodeWithText("No local route").assertIsDisplayed()
        ui.onNodeWithText("Done").performClick()
        ui.onNodeWithText("otherwise via the “Home network” Tailscale network", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Save rule").performScrollTo()
        ui.preview("direct-tailnet", dialogWithText("Edit rule"))
        ui.onNodeWithText("Save rule").performClick()
        ui.awaitDialogsClosed()
        val saved = Doc(requireNotNull(app.vault.read("settings"))).profiles.single()
        assertFalse(saved.optBoolean("tailRoutes"))
        assertEquals(tailId, saved.rows("rules").single().text("fallback"))
        rule.assertTextContains("otherwise via the “Home network” Tailscale network", substring = true)
    }

    @Test fun localOnlyDefaultCanUseANamedTailscaleBackup() {
        val cfg = setup(enabled = false)
        app.settings.value = cfg.withProfile(cfg.profiles.single().change("route" to "lan", "fallback" to tailId))
        openNetwork()
        ui.onNodeWithText("If it fails").assertIsDisplayed()
        ui.onNodeWithText("Try Home network").assertIsDisplayed()
        ui.onNodeWithText("Default connection").assertTextContains("Local network only").performClick()
        ui.onNodeWithText("If that fails").assertTextContains("Saved Tailscale network · Home network")
        ui.onNodeWithContentDescription("How Tailscale backup works").performScrollTo().performClick()
        ui.onNodeWithText("Selected network").assertIsDisplayed()
        ui.onNodeWithText("Done").performClick()
        ui.onNodeWithText("If that fails").performScrollTo().performClick()
        ui.onNodeWithText("Block until available").performClick()
        ui.onNodeWithContentDescription("How Tailscale backup works").assertDoesNotExist()
    }

    @Test fun dnsTestBlocksPrivateNameWithoutAConnectedTailnet() {
        app.settings.value = setup(enabled = true)
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Test a rule").performScrollTo().performClick()
        ui.onNodeWithText("DNS lookup").performClick()
        ui.onNodeWithText("Run test").assertIsNotEnabled()
        ui.onNodeWithText("DNS name").performTextInput("nas.home.ts.net")
        ui.onNodeWithText("Run test").performScrollTo().performClick()
        ui.awaitText("Decision details")
        ui.onNodeWithText("Blocked").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("System rule · $title").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("No connected Tailscale network recognizes this destination.")
            .performScrollTo().assertIsDisplayed()
    }

    private fun openBackupActivity(info: Doc, failed: Boolean) {
        val ip = "192.168.1.42"
        app.history.recordEvent(doc(
            "id" to "private", "time" to System.currentTimeMillis(), "status" to if (failed) "failed" else "closed",
            "duration" to if (failed) 8031 else 41, "ip" to ip, "app" to "example.browser", "destPort" to 443,
            "protocol" to "tcp", "network" to if (failed) "wifi" else "mobile",
            "rule" to "Local", "reason" to "Rule", "route" to "home", "tunnel" to "Home network",
            "failure" to if (failed) "The connection timed out." else "",
            "details" to info.change("kind" to "tail", "profile" to "Personal",
                "requestedRoute" to "direct", "fallbackRoute" to "home", "fallbackName" to "Home network",
                "peer" to "nas.home.ts.net", "viaSubnet" to "192.168.1.0/24"),
        ))
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(ip)
        ui.onNodeWithText(ip).performClick()
        ui.onNodeWithText("Routing and firewall").performScrollTo().performClick()
    }

    @Test fun onlyTheTailnetWasTriedWhenNoLocalRouteWasPresent() {
        openBackupActivity(doc("directSkipped" to true, "attempts" to 1,
            "backupUsed" to true, "tailAttemptMs" to 36, "openMs" to 36), false)
        ui.onNodeWithText("Skipped · No local route").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(joinFields("Home network", "36 ms")).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("192.168.1.0/24").performScrollTo().assertIsDisplayed()
        ui.preview("smart-routing", dialogWithText("Routing and firewall"))
    }

    @Test fun bothFailedAttemptsKeepTheirOwnTimeAndOutcome() {
        openBackupActivity(doc("directFailure" to "The destination refused the connection.",
            "attempts" to 2, "lanMatch" to "192.168.1.0/24", "directAttemptMs" to 31, "tailAttemptMs" to 8000), true)
        ui.onNodeWithText("Last attempt").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("The connection timed out.").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(joinFields("The destination refused the connection.", "31 ms")).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(joinFields("Home network", "8000 ms")).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Backup used").assertDoesNotExist()
    }

    @Test fun ruleConditionsListPersonalExitsAndSubnetsWithoutProviderServers() {
        val cfg = setup(enabled = false)
        val router = doc("Name" to "router.home.ts.net", "Exit" to true, "IPs" to JSONArray(listOf("100.64.0.11")),
            "Routes" to JSONArray(listOf(subnet, "0.0.0.0/0")))
        val server = doc("Name" to "provider.example", "Exit" to true, "Mullvad" to true,
            "IPs" to JSONArray(listOf("100.64.0.12")))
        val tail = doc("State" to "Running", "Peers" to JSONArray(listOf(router, server)))
        app.settings.value = cfg
        app.appliedProfile.value = cfg.profiles.single()
        app.links.value = listOf(doc("ID" to tailId, "State" to "Running", "Tail" to tail))
        app.phase.value = Phase.ON
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("LAN outside the VPN").performScrollTo().performClick()
        ui.onNodeWithText("Conditions").performScrollTo().performClick()
        ui.onNodeWithText("Tailscale device or network").performScrollTo().performClick()
        ui.onNodeWithText("Home network · provider.example").assertDoesNotExist()
        ui.onNodeWithText("Home network · 0.0.0.0/0").assertDoesNotExist()
        ui.onNodeWithText("Home network · $subnet").assertIsDisplayed()
        ui.onNodeWithText("Home network · router.home.ts.net").performClick()
        ui.onNodeWithText("IP addresses or ranges").assertTextContains("100.64.0.11")
        ui.onNode(hasText("What should happen?") and hasText("Saved Tailscale network · Home network")).assertExists()
    }

    @Test fun liveDeviceAndSubnetCanBeInspectedWithoutCreatingAUserRule() {
        val cfg = setup(enabled = true)
        val p = cfg.profiles.single()
        val nas = doc("ID" to "nas", "Name" to "nas.home.ts.net", "Online" to true, "IPs" to JSONArray(listOf("100.64.0.11")),
            "Routes" to JSONArray(listOf(subnet)))
        val tail = doc("State" to "Running", "Suffix" to "home.ts.net", "Peers" to JSONArray(listOf(nas)))
        app.settings.value = cfg
        app.appliedProfile.value = p
        app.environment.value = doc("network" to "wifi")
        app.links.value = listOf(doc("ID" to "vpn", "State" to "Handshake"),
            doc("ID" to tailId, "State" to "Running", "Tail" to tail))
        app.phase.value = Phase.ON

        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("LAN outside the VPN").assertIsDisplayed()
        ui.onNodeWithText("Defaults").assertDoesNotExist()
        ui.onNodeWithText(title).assertDoesNotExist()
        openNetwork()
        ui.onNodeWithContentDescription(title).assertIsOn()
        ui.preview("network-private-devices")
        ui.onNodeWithText(title).performClick()
        val sheet = dialogWithText(title)
        ui.onNodeWithText("100.64.0.11", substring = true).assertIsDisplayed()
        ui.onNodeWithText("MagicDNS · home.ts.net", substring = true).assertIsDisplayed()
        val route = ui.onNode(hasText(subnet, substring = true) and hasClickAction() and hasAnyAncestor(sheet))
        route.assertIsDisplayed()
        ui.preview("tailscale-rule", sheet)
        route.performClick()
        ui.onNodeWithText("View router").performClick()
        ui.onNodeWithText("Tailscale device").assertIsDisplayed()
        ui.onNodeWithText("Shared subnets").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Test route").performClick()
        ui.onNodeWithText("IP address").assertTextContains(subnet.substringBefore('/'))
        ui.onNodeWithText("Run test").performScrollTo().performClick()
        ui.awaitText("Decision details")
        ui.onNodeWithText("Your rule · LAN outside the VPN").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Create exception").performClick()
        ui.onNodeWithText("IP addresses or ranges").assertTextContains(subnet)
        ui.onNode(hasText("What should happen?") and hasText("Saved Tailscale network · Home network")).assertExists()
        ui.onNodeWithText("Save rule").assertIsEnabled()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Save rule").assertDoesNotExist()
        ui.onNode(sheet).assertExists()
        route.assertIsDisplayed()
        ui.onNodeWithText("Create exception").assertIsDisplayed()
        assertEquals(p.rows("rules").single().id, app.settings.value!!.profiles.single().rows("rules").single().id)

        val updated = nas.change("Routes" to JSONArray(listOf("10.9.0.0/16")))
        app.links.value = app.links.value.map { link ->
            if (link.text("ID") == tailId) link.change("Tail" to tail.change("Peers" to JSONArray(listOf(updated)))) else link
        }
        ui.awaitText("10.9.0.0/16", substring = true)
        route.assertDoesNotExist()
    }
}
