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
class ScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun startOfflineAndExploreWithoutVpnPermission() {
        compose.awaitText("Import VPN file")
        compose.onNodeWithText("Import VPN file").assertIsDisplayed()
        compose.preview("home")
        compose.onNodeWithText("VPN").assertIsSelected()
        compose.onNodeWithText("Firewall only").performClick()
        compose.onNodeWithText("Start firewall").assertIsDisplayed().performClick()
        compose.onNodeWithText("Use regular internet?").assertExists()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithContentDescription("Choose mode").performClick()
        compose.onNodeWithText("Tailscale").performClick()
        compose.onNodeWithText("Other internet traffic").assertIsDisplayed()
        compose.onNodeWithText("Add Tailscale").performClick()
        compose.preview("tailscale", isDialog())
        compose.onNodeWithText("Network name in Luna Net").assertTextContains("Tailscale")
        compose.onNodeWithText("Sign in to Tailscale").assertIsEnabled()
        compose.onNodeWithText("Names and advanced settings").performScrollTo().performClick()
        compose.onNodeWithText("Device name").assertExists()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithText("Rules").performClick()
        compose.preview("policies")
        compose.onNodeWithText("Activity").performClick()
        compose.awaitText("History")
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.preview("settings")
        org.robolectric.Shadows.shadowOf(compose.activity.getSystemService(android.app.KeyguardManager::class.java))
            .setIsDeviceSecure(true)
        compose.onNodeWithText("Permissions and app lock").performScrollTo().performClick()
        compose.onNodeWithText("Require screen lock").assertIsDisplayed().assertIsOff()
        compose.onNodeWithText("Block screenshots").assertIsDisplayed().assertIsOff()
        compose.preview("screen-protection", isDialog())
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNode(hasText("Activity settings") and hasClickAction()).performScrollTo().performClick()
        compose.awaitText("Save new activity")
        compose.onNodeWithText("Save new activity").performScrollTo().assertIsOff()
        compose.onNodeWithText("How much to capture").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Automatic cleanup").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Keep history for").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("History size").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Number of events").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Keep captures for").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Capture storage").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithContentDescription("Close settings").performClick()
        compose.onNode(hasText("Network") and hasClickAction()).performClick()
        compose.onNodeWithText("No VPNs or Tailscale networks").assertIsDisplayed()
    }

    @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp")
    @Test fun compactLayoutAndLargeTypeKeepSetupAndStopReachable() {
        compose.awaitText("Import VPN file")
        val app = compose.activity.application as NetApplication
        val cfg = initial().change("uiScale" to "1.2", "theme" to "DARK")
        app.settings.value = cfg
        compose.awaitText("Activity")
        compose.onNodeWithText("Firewall only").assertIsDisplayed()
        compose.onNodeWithContentDescription("Choose mode").performClick()
        compose.onNodeWithText("VPN").assertIsDisplayed()
        compose.onNodeWithText("Firewall only").assertDoesNotExist()
        compose.preview("compact")
        compose.onNodeWithContentDescription("Choose mode").performClick()
        compose.onNodeWithText("VPN").assertIsSelected()
        compose.onNodeWithText("Tailscale").assertIsDisplayed()
        compose.onNodeWithText("VPN + Tailscale").performScrollTo().assertIsDisplayed()
        compose.preview("compact-modes")
        compose.onNodeWithText("Firewall only").performScrollTo().performClick()
        compose.onNodeWithText("Start firewall").performScrollTo().performClick()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(hasText("Network") and hasClickAction()).performClick()
        val p = cfg.profiles.single().change("route" to "direct")
        app.settings.value = cfg.withProfile(p)
        app.applyTestProfile(p)
        app.environment.value = doc("network" to "mobile")
        app.phase.value = Phase.ON
        app.alwaysOn.value = true
        app.lockdown.value = true
        compose.onNodeWithText("Home").performClick()
        compose.awaitText("Firewall is on")
        compose.preview("compact-active")
        compose.onNodeWithText("Stop Luna Net").performScrollTo().performClick()
        compose.onNodeWithText("Open Android VPN settings").assertExists()
        compose.onNodeWithText("Stop").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(Phase.ON, app.phase.value)
        app.phase.value = Phase.OFF
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp")
    fun combinedModeKeepsTheVpnSwitcherWithinReachOnSmallScreens() {
        compose.awaitText("Import VPN file")
        val app = compose.activity.application as NetApplication
        val first = doc("id" to "a", "name" to "Zürich", "kind" to "wg", "provider" to "Proton VPN",
            "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")),
            "dns" to JSONArray(listOf("10.0.0.1")))
        val second = first.change("id" to "b", "name" to "Amsterdam")
        val home = doc("id" to "t", "name" to "Home network", "kind" to "tail")
        val cfg = initial().change("theme" to "DARK", "uiScale" to "1.2",
            "connections" to JSONArray(listOf(first, second, home)))
        val p = cfg.planFor(cfg.profiles.single(), ModeChoice(NetMode.BOTH, first.id, listOf(home.id)))
        compose.runOnIdle {
            app.settings.value = cfg.withProfile(p)
            app.applyTestProfile(p)
            app.phase.value = Phase.ON
            app.links.value = listOf(doc("ID" to first.id, "State" to "Handshake"), doc("ID" to home.id, "State" to "Running"))
        }
        compose.onNodeWithText("Stop Luna Net").assertIsDisplayed()
        val picker = compose.onNode(hasText("Switch VPN") and hasClickAction())
        picker.assertIsDisplayed()
        compose.preview("compact-both")
        picker.performClick()
        compose.onNodeWithText(second.name).performScrollTo().assertIsDisplayed()
    }

    @Test fun powerControlStaysPutWhileSwitchingAndBackCollapsesModesFirst() {
        compose.awaitText("Import VPN file")
        val app = compose.activity.application as NetApplication
        val modes = compose.onNodeWithContentDescription("Choose mode")
        modes.performClick()
        compose.onNodeWithText("Firewall only").assertDoesNotExist()
        modes.performClick()
        compose.onNodeWithText("VPN").assertIsSelected()
        compose.preview("home-modes")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Firewall only").assertDoesNotExist()
        compose.onNodeWithText("Home").assertIsSelected()
        modes.performClick()
        compose.onNodeWithText("Firewall only").performClick()
        val start = compose.onNode(hasText("Luna Net is off") and hasText("Start firewall") and hasClickAction())
        val at = start.fetchSemanticsNode().boundsInRoot
        start.performClick()
        compose.onNodeWithText("Use regular internet?").assertIsDisplayed()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        val cfg = initial()
        val running = cfg.commitMode(cfg.profiles.single(), ModeChoice(NetMode.FIREWALL))
        compose.runOnIdle {
            app.settings.value = running
            app.applyTestProfile(running.profiles.single())
            app.phase.value = Phase.ON
        }
        val stop = compose.onNode(hasText("Firewall is on") and hasText("Stop Luna Net") and hasClickAction())
        assertEquals(at, stop.fetchSemanticsNode().boundsInRoot)
        modes.performClick()
        compose.onNodeWithText("VPN").performClick()
        compose.onNodeWithText("Mode preview").assertIsDisplayed()
        compose.onNodeWithText("Import VPN file").assertIsDisplayed()
        stop.performClick()
        compose.onNodeWithText("Stop").assertIsDisplayed()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        assertEquals(Phase.ON, app.phase.value)
        assertEquals("direct", app.settings.value!!.profiles.single().internet)
    }

    @Test fun rulesFirstAndPermissionGuidanceAreReachableWithoutStarting() {
        compose.awaitText("Import VPN file")
        val app = compose.activity.application as NetApplication
        val cfg = initial()
        val p = cfg.profiles.single().change("rules" to JSONArray(listOf(newRule().change("apps" to "app.reader"))))
        app.settings.value = cfg.withProfile(p)
        compose.awaitText("Edit defaults")
        compose.onNodeWithText("Edit defaults").performClick()
        compose.onNodeWithText("Default connection").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Permissions and app lock").performClick()
        compose.onNodeWithText("Wi-Fi name access").assertIsOff()
        compose.onNodeWithText("App state access").assertIsOff()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithText("Profiles and automation").performClick()
        compose.onNodeWithText("Switch automatically").assertIsOff()
        assertEquals(Phase.OFF, app.phase.value)
    }

    @Test fun changingModesPreviewsBothConnectionsAndKeepsTheVpnUntilConfirmed() {
        compose.awaitText("Import VPN file")
        val app = compose.activity.application as NetApplication
        val server = doc("id" to "s", "name" to "Zürich", "provider" to "Proton VPN", "kind" to "wg",
            "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")), "dns" to JSONArray(listOf("10.0.0.1")))
        val tail = doc("id" to "t", "name" to "Home", "kind" to "tail")
        val empty = initial()
        val cfg = empty.afterImport(empty.profiles.single(), listOf(server), true).replace("connections", tail)
        app.settings.value = cfg
        app.applyTestProfile(cfg.profiles.single())
        app.environment.value = doc("network" to "wifi")
        app.links.value = listOf(doc("ID" to "s", "State" to "Handshake"))
        app.phase.value = Phase.ON
        compose.awaitText("VPN connected")
        compose.onNodeWithContentDescription("Choose mode").performClick()
        compose.onNodeWithText("VPN + Tailscale").performClick()
        compose.onNodeWithText("Switch to VPN + Tailscale").assertExists()
        compose.preview("mode-switch")
        compose.onNodeWithText("Activity").performClick()
        compose.awaitText("History")
        compose.onNodeWithText("Home").performClick()
        compose.onNodeWithText("Switch to VPN + Tailscale").assertExists()
        compose.onNodeWithContentDescription("Choose mode").performClick()
        compose.onNodeWithText("Tailscale").performClick()
        compose.onNodeWithText("Other internet traffic").performScrollTo().performClick()
        compose.onNodeWithText("Block unless a rule allows it").performClick()
        compose.onNodeWithText("Switch to Tailscale").performScrollTo().performClick()
        compose.onNodeWithText("Switch to Tailscale?").assertExists()
        assertEquals(listOf("s"), app.settings.value!!.profiles.single().activeIds)
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        val updated = cfg.commitMode(cfg.profiles.single(), ModeChoice(NetMode.BOTH, server.id, listOf(tail.id)))
        app.settings.value = updated
        compose.awaitText("Applying changes…")
        app.links.value = app.links.value + doc("ID" to "t", "State" to "Running")
        app.applyTestProfile(updated.profiles.single())
        compose.awaitText("VPN + Tailscale connected")
        compose.preview("both")
        compose.onNodeWithText("Connected").assertDoesNotExist()
        compose.onNodeWithText("Connection status").performClick()
        compose.onAllNodesWithText("Connected").assertCountEquals(2)
        compose.onNodeWithText("Connection status").performClick()
        app.links.value = app.links.value.filter { it.text("ID") != "t" } +
            doc("ID" to "t", "State" to "NeedsLogin", "Tail" to doc("URL" to "https://example.org/sign-in"))
        compose.awaitText("Tap to sign in")
        compose.onNodeWithText("Tap to sign in").performScrollTo().assertIsDisplayed()
    }

    @Test fun reviewAndStopFromHome() {
        compose.awaitText("Import VPN file")
        val app = compose.activity.application as NetApplication
        val server = doc("id" to "s", "name" to "Zürich", "provider" to "Proton VPN", "kind" to "wg",
            "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")), "dns" to JSONArray(listOf("10.0.0.1")))
        val cfg = initial()
        app.settings.value = cfg.afterImport(cfg.profiles.single(), listOf(server), true)
        compose.awaitText("Connect VPN")
        compose.preview("ready")
        app.environment.value = doc("network" to "wifi")
        app.links.value = listOf(doc("ID" to "s", "State" to "Handshake"))
        app.applyTestProfile(app.settings.value!!.profiles.single())
        app.phase.value = Phase.ON
        compose.awaitText("VPN connected")
        compose.preview("connected")
        compose.onNodeWithContentDescription("Choose mode").performClick()
        compose.onNodeWithText("Firewall only").performClick()
        compose.onNodeWithText("Switch to Firewall only").performScrollTo().performClick()
        compose.onNodeWithText("Use regular internet?").assertExists()
        assertEquals(server.id, app.settings.value!!.profiles.single().internet)
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.onNodeWithText("Stop Luna Net").performClick()
        compose.onNodeWithText("Stop").performClick()
        assertEquals(NetService.STOP, org.robolectric.Shadows.shadowOf(app).nextStartedService.action)
        app.phase.value = Phase.STOPPING
        compose.awaitText("Stopping…")
        compose.onNodeWithText("Stop Luna Net").assertIsNotEnabled()
        app.phase.value = Phase.OFF
        compose.awaitText("Connect VPN")
        app.settings.value = app.settings.value!!.change("theme" to "DARK")
        compose.onNode(hasText("Network") and hasClickAction()).performClick()
        compose.preview("servers")
        val other = server.change("id" to "b", "provider" to "Mullvad", "name" to "Amsterdam")
        app.settings.value = app.settings.value!!.replace("connections", other)
        compose.awaitText("Amsterdam")
        compose.onNodeWithText("Use as default").performScrollTo().performClick()
        compose.onNodeWithText("Keep Zürich on").assertIsOn().performClick().assertIsOff()
        compose.preview("switch", isDialog())
        compose.onNodeWithContentDescription("Close").performClick()
        assertEquals(server.id, app.settings.value!!.profiles.single().internet)
    }

    @Test fun connectionSearchUsesTheLocationCodeAndNoInventedCountry() {
        compose.awaitText("Import VPN file")
        val app = compose.activity.application as NetApplication
        val info = doc("addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")),
            "dns" to JSONArray(listOf("10.0.0.1")))
        val ca = imported("Proton-CA-42", "", info).change("name" to "West")
        val nl = imported("nl-ams-wg-01", "", info)
        val cfg = initial()
        app.settings.value = cfg.afterImport(cfg.profiles.single(), listOf(ca, nl), true)
        compose.onNode(hasText("Network") and hasClickAction()).performClick()
        compose.onNodeWithText("Proton VPN · CA").assertIsDisplayed()
        compose.onNodeWithText("Mullvad · NL · ams").assertIsDisplayed()
        compose.preview("vpn-locations")
        val search = compose.onNodeWithText("Search by name, provider or location")
        search.assertDoesNotExist()
        compose.onNodeWithContentDescription("Search VPNs").performClick()
        search.assertIsFocused().performTextInput("ca")
        compose.onNodeWithText("West").assertIsDisplayed()
        compose.onNodeWithText("Mullvad · NL · ams").assertDoesNotExist()
        search.performTextReplacement("Canada")
        compose.onNodeWithText("No matches").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        search.assertDoesNotExist()
        compose.onNodeWithText("Mullvad · NL · ams").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search VPNs").performClick()
        search.performTextInput("West")
        compose.onNodeWithContentDescription("Close search").performClick()
        search.assertDoesNotExist()
        compose.onNodeWithText("Mullvad · NL · ams").assertIsDisplayed()
    }

    @Test fun connectionsCanBeToggledAssignedAndSwitchedIndependently() {
        compose.awaitText("Import VPN file")
        val app = compose.activity.application as NetApplication
        app.vault.useTestKey()
        val a = doc("id" to "a", "name" to "Zürich", "provider" to "Proton VPN", "kind" to "wg",
            "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")),
            "dns" to JSONArray(listOf("10.0.0.1")))
        val b = a.change("id" to "b", "name" to "Amsterdam", "provider" to "Mullvad")
        val tail = doc("id" to "t", "name" to "Home network", "kind" to "tail")
        val base = initial().change("connections" to JSONArray(listOf(a, b, tail)))
        val p = base.planFor(base.profiles.single(), ModeChoice(NetMode.BOTH, a.id, listOf(tail.id)))
            .replace("rules", newRule().change("name" to "Browser", "apps" to "org.mozilla.firefox", "route" to b.id))
        app.settings.value = base.withProfile(p)
        app.applyTestProfile(p)
        app.environment.value = doc("network" to "wifi")
        app.phase.value = Phase.ON
        app.links.value = listOf(doc("ID" to "a", "State" to "Handshake", "Quality" to doc("LatencyMs" to 23)),
            doc("ID" to "t", "State" to "Running"))
        fun profile() = app.settings.value!!.profiles.single()
        compose.onNode(hasText("Network") and hasClickAction()).performClick()
        compose.onNodeWithText("Stop Luna Net").assertDoesNotExist()
        val network = compose.onNode(hasScrollToIndexAction())
        fun serverSwitch(name: String): SemanticsNodeInteraction {
            val toggle = hasContentDescription("Connection to $name")
            network.performScrollToNode(toggle)
            return compose.onNode(toggle)
        }
        serverSwitch(a.name).assertIsOn()
        serverSwitch(b.name).assertIsOff().performClick()
        compose.waitUntil(5000) { b.id in profile().activeIds }
        assertEquals(a.id, profile().internet)
        app.links.value += doc("ID" to "b", "State" to "Handshake", "Quality" to doc("LatencyMs" to 31))
        network.performScrollToNode(hasText("Connected · 31 ms · 1 rule"))
        compose.onNodeWithText("Connected · 31 ms · 1 rule").assertIsDisplayed()
        network.performScrollToNode(hasText("Default connection"))
        compose.onNodeWithText("Default connection").performScrollTo().assertIsDisplayed()
        compose.preview("multiple-vpns")
        network.performScrollToNode(hasText("Switch here"))
        compose.onNodeWithText("Switch here").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Options for Amsterdam").performScrollTo().performClick()
        compose.onNodeWithText("Use as default").performScrollTo().performClick()
        compose.onNodeWithText("Keep Zürich on").assertIsOn()
        compose.onNodeWithText("Set as default").performClick()
        compose.waitUntil(5000) { profile().internet == b.id }
        assertEquals(setOf(a.id, b.id, tail.id), profile().activeIds.toSet())
        assertEquals("route", profile().text("dns"))
        serverSwitch(b.name).performClick()
        compose.onNodeWithText("Disconnect Amsterdam?").assertIsDisplayed()
        compose.onNodeWithText("blocked unless a rule allows it", substring = true).assertExists()
        compose.preview("disconnect-default", isDialog())
        compose.onNodeWithText("Cancel").performClick()
        serverSwitch(b.name).assertIsOn().performClick()
        compose.onNodeWithText("Disconnect").performClick()
        compose.waitUntil(5000) { b.id !in profile().activeIds }
        network.performScrollToNode(hasText("Default connection"))
        compose.onNodeWithText("Default connection").assertTextContains("Amsterdam is off")
        compose.onNodeWithText("If it fails").assertTextContains("Block affected traffic")
        assertEquals(b.id, profile().internet)
        assertEquals(setOf(a.id, tail.id), profile().activeIds.toSet())
        assertEquals(b.id, profile().rows("rules").single().text("route"))
        assertEquals(Phase.ON, app.phase.value)
        serverSwitch(b.name).assertIsOff().performClick()
        compose.waitUntil(5000) { b.id in profile().activeIds }
        assertEquals(b.id, profile().internet)
        network.performScrollToNode(hasText("Default connection"))
        compose.onNodeWithText("Default connection").performClick()
        compose.onNode(hasText("Default connection") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(hasText("Zürich") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Amsterdam stays on for your existing settings.").assertExists()
        compose.onNodeWithText("Proton VPN DNS").assertExists()
        compose.onNodeWithText("Save changes").performScrollTo().performClick()
        compose.waitUntil(5000) { profile().internet == a.id }
        assertEquals(setOf(a.id, b.id, tail.id), profile().activeIds.toSet())
        assertEquals(Phase.ON, app.phase.value)
    }
}
