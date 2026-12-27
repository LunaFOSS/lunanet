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
        app.appliedProfile.value = profile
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
