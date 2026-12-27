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
internal class ProfileSwitcherTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val switcher get() = ui.onNodeWithContentDescription("Switch profile")

    @Before fun startOnHome() {
        ui.awaitText("Rules")
        switcher.assertTextContains("Profiles")
        app.vault.useTestKey()
    }

    private fun setup(): Doc {
        val swiss = doc("id" to "ch", "kind" to "wg", "name" to "Zürich", "provider" to "Proton VPN",
            "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")),
            "dns" to JSONArray(listOf("10.0.0.1")))
        val dutch = swiss.change("id" to "nl", "name" to "Amsterdam", "provider" to "Mullvad")
        val cfg = initial().replace("connections", swiss).replace("connections", dutch)
        val personal = cfg.planFor(cfg.profiles.single(), ModeChoice(NetMode.VPN, swiss.id))
            .replace("rules", newRule().change("name" to "Home printer", "ips" to "192.168.1.22", "route" to "direct"))
            .replace("rules", newRule().change("domains" to "pause.example", "enabled" to false))
        val work = cfg.planFor(initial().profiles.single(), ModeChoice(NetMode.VPN, dutch.id))
            .change("name" to "Work", "trigger" to "wifi", "dns" to dutch.id, "resolver" to "192.0.2.53")
            .replace("rules", newRule().change("name" to "Office intranet", "domains" to "office.example", "route" to dutch.id))
            .replace("rules", newRule().change("name" to "Block games", "domains" to "games.example"))
            .replace("lists", doc("id" to "ads", "enabled" to true, "text" to "ads.example"))
        val local = cfg.planFor(initial().profiles.single(), ModeChoice(NetMode.FIREWALL)).change("name" to "Home Wi-Fi")
        return cfg.withProfile(personal).withProfile(work).withProfile(local)
    }

    private fun choose(label: String): Doc {
        ui.onNode(hasText(label) and hasAnyAncestor(isDialog())).performClick()
        ui.awaitDialogsClosed()
        return Doc(requireNotNull(app.vault.read("settings")))
    }

    @Test fun switchingOnHomeRulesAndNetworkKeepsTheTabAndEachProfilesSettings() {
        val cfg = setup()
        val network = ui.onNode(hasText("Network") and hasClickAction())
        app.settings.value = cfg
        switcher.assertTextContains("Personal").performClick()
        ui.onNode(hasText("Personal") and hasText("VPN · Zürich · 1 rule")).assertIsDisplayed()
        ui.onNode(hasText("Work") and hasText("Custom · Amsterdam · 2 rules")).assertIsDisplayed()
        ui.preview("profile-switcher", dialogWithText("Switch profile"))
        val work = choose("Work").profile(Doc())
        assertEquals(listOf("nl"), work.activeIds)
        assertEquals("nl", work.internet)
        ui.onNodeWithText("Home").assertIsSelected()
        switcher.assertTextContains("Work")

        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Office intranet", substring = true).assertIsDisplayed()
        switcher.performClick()
        val personal = choose("Personal").profile(Doc())
        assertEquals(listOf("ch"), personal.activeIds)
        assertEquals("route", personal.text("dns"))
        ui.onNode(hasText("Rules") and hasClickAction()).assertIsSelected()
        ui.onNodeWithText("Your rules").assertIsSelected()
        ui.onNodeWithText("Home printer", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Office intranet", substring = true).assertDoesNotExist()

        network.performClick()
        ui.onNode(hasText("DNS") and hasText("Proton VPN DNS")).assertIsDisplayed()
        ui.onNodeWithContentDescription("Connect Zürich on start").performScrollTo().assertIsOn()
        switcher.performClick()
        val saved = choose("Work")
        network.assertIsSelected()
        ui.onNode(hasText("DNS") and hasText("Custom DNS via Amsterdam")).performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("Connect Amsterdam on start").performScrollTo().assertIsOn()
        ui.onNodeWithContentDescription("Connect Zürich on start").performScrollTo().assertIsOff()
        assertEquals(work.id, saved.text("selected"))
        assertEquals(cfg.getJSONArray("profiles").toString(), saved.getJSONArray("profiles").toString())
        assertEquals(cfg.getJSONArray("connections").toString(), saved.getJSONArray("connections").toString())
    }

    @Test fun newProfilesCanCopySettingsWithoutTriggersOrStartEmptyWithSharedVpns() {
        val cfg = setup()
        val source = cfg.profiles.single { it.name == "Work" }.change(
            "wifi" to "Office", "foreground" to "example.reader", "hours" to "09:00-17:00")
        app.settings.value = cfg.withProfile(source).switchProfile(source.id)
        switcher.performClick()
        ui.onNodeWithText("New profile").performClick()
        val create = ui.onNodeWithText("Create and switch")
        create.assertIsNotEnabled()
        val field = ui.onNodeWithText("Profile name")
        field.performTextInput(" work ")
        ui.onNodeWithText("A profile already uses this name.").assertIsDisplayed()
        create.assertIsNotEnabled()
        field.performTextReplacement("Travel")
        ui.onNodeWithText("Copy Work").assertIsOn()
        create.assertIsEnabled()
        ui.preview("new-profile", dialogWithText("Create and switch"))
        val copied = choose("Create and switch")
        val travel = copied.profile(Doc())
        assertEquals("Travel", travel.name)
        assertNotEquals(source.id, travel.id)
        assertEquals(source.routingChoices().toString(), travel.routingChoices().toString())
        for (key in listOf("rules", "lists")) assertEquals(source.getJSONArray(key).toString(), travel.getJSONArray(key).toString())
        for (key in listOf("trigger", "wifi", "foreground", "hours")) assertEquals("", travel.text(key))
        assertEquals(source.toString(), copied.profiles.single { it.id == source.id }.toString())

        switcher.assertTextContains("Travel").performClick()
        ui.onNodeWithText("New profile").performClick()
        field.performTextInput("Guest")
        ui.onNodeWithText("Copy Travel").performClick().assertIsOff()
        val saved = choose("Create and switch")
        val guest = saved.profile(Doc())
        assertEquals("Guest", guest.name)
        assertTrue(guest.awaitingMode())
        assertTrue(guest.rows("rules").isEmpty())
        assertTrue(guest.rows("lists").isEmpty())
        assertEquals(listOf("ch", "nl"), saved.connections.map { it.id })
        assertEquals(Phase.OFF, app.phase.value)
    }

    @Test fun manualOverridePausesMatchingUntilResumeAndPreservesTheDefault() {
        val cfg = setup().change("automatic" to true)
        val wifi = doc("network" to "wifi")
        app.environment.value = wifi
        app.settings.value = cfg
        switcher.assertTextContains("Work").performClick()
        val paused = choose("Home Wi-Fi")
        assertTrue(paused.optBoolean("automatic"))
        assertEquals(cfg.text("selected"), paused.text("selected"))
        assertEquals("Home Wi-Fi", paused.manualProfile?.name)
        assertEquals("Home Wi-Fi", paused.profile(wifi).name)
        assertEquals("Home Wi-Fi", paused.profile(Doc()).name)

        switcher.assertTextContains("Home Wi-Fi").performClick()
        val resumed = choose("Resume automatic switching")
        assertNull(resumed.manualProfile)
        assertEquals("Work", resumed.profile(wifi).name)
        assertEquals("Personal", resumed.profile(Doc()).name)
        switcher.assertTextContains("Work")
    }

    @Test fun settingsCanPrepareABlankProfileWithoutSwitchingOrCopyingRules() {
        val cfg = setup()
        app.settings.value = cfg
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Profiles and automation").performClick()
        ui.onNodeWithText("New profile").performScrollTo().performClick()
        ui.onNodeWithText("Profile name").performTextInput("Guest")
        ui.onNodeWithText("Copy Personal").performClick().assertIsOff()
        ui.onNodeWithText("When to switch automatically").performScrollTo().performClick()
        ui.onNodeWithText("Time period").performScrollTo().performTextInput("09:00-16:00")
        ui.onNodeWithText("Save profile").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profiles.size == cfg.profiles.size + 1 }
        val saved = Doc(requireNotNull(app.vault.read("settings")))
        val guest = saved.profiles.single { it.name == "Guest" }
        assertTrue(guest.awaitingMode())
        assertEquals("09:00-16:00", guest.text("hours"))
        assertTrue(guest.rows("rules").isEmpty())
        assertEquals(cfg.text("selected"), saved.text("selected"))
    }

    @Test fun turningOffAutomationInManageProfilesKeepsTheManualChoice() {
        val cfg = setup().change("automatic" to true)
        val work = cfg.profiles.single { it.name == "Work" }
        app.settings.value = cfg.switchProfile(work.id)
        switcher.performClick()
        ui.onNodeWithText("Manage profiles").performClick()
        val toggle = ui.onNodeWithText("Switch automatically")
        toggle.assertIsOn().performClick()
        ui.waitUntil(10_000) { app.settings.value?.optBoolean("automatic") == false }
        toggle.assertIsOff()
        val saved = Doc(requireNotNull(app.vault.read("settings")))
        assertFalse(saved.has("manualProfile"))
        assertEquals(work.id, saved.text("selected"))
        assertEquals(work.id, saved.profile(Doc()).id)
    }
}
