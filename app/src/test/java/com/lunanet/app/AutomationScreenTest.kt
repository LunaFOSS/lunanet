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
@Config(sdk = [35], qualifiers = "en-rUS-w340dp-h600dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AutomationScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    private fun startEditor(cfg: Doc, name: String) {
        ui.awaitText("Network")
        app.vault.useTestKey()
        app.settings.value = cfg
        app.environment.value = doc("network" to "mobile")
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Profiles and automation").performScrollTo().performClick()
        ui.onNodeWithText("Automations").performScrollTo().performClick()
        ui.onNodeWithText("Add automation").performScrollTo().performClick()
        ui.onNodeWithText("Name").performTextInput(name)
    }

    @Test fun networkAndRulesShowTemporaryChangesWithoutModifyingTheirSavedSwitches() {
        ui.awaitText("Network")
        val config = initial()
        val link = doc("id" to newId(), "name" to "Lab", "kind" to "tail")
        val rule = newRule().change("enabled" to false, "domains" to "video.example", "name" to "Block video")
        val profile = config.profiles.single().withDefault("direct").replace("rules", rule)
        val enable = doc("id" to newId(), "name" to "Restrict on mobile", "enabled" to true, "trigger" to "mobile",
            "action" to "enable", "profileId" to profile.id, "target" to rule.id)
        val connect = doc("id" to newId(), "name" to "Remote access", "enabled" to true, "trigger" to "mobile",
            "action" to "connect", "target" to link.id)
        val cfg = config.withProfile(profile).replace("connections", link).change(
            AUTOMATIONS to JSONArray(listOf(enable, connect)), "automatic" to true)
        val mobile = doc("network" to "mobile")
        ui.runOnIdle {
            app.settings.value = cfg
            app.environment.value = mobile
            app.appliedProfile.value = profile
            app.automation.publish(AutomationSession().evaluate(cfg, mobile, 0))
            app.phase.value = Phase.ON
        }
        ui.onNodeWithText("Network").performClick()
        ui.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("Automation active")))
            .performScrollToNode(hasContentDescription("Connection to Lab"))
        ui.onNodeWithContentDescription("Connection to Lab").assertIsOn().assertIsNotEnabled()
        ui.onNodeWithText("Automation · Remote access", substring = true).assertExists()
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Automation · Restrict on mobile", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNode(isToggleable() and isNotEnabled()).assertIsOn()
        ui.runOnIdle { app.automation.reset() }
        ui.onNodeWithText("Automation · Restrict on mobile", substring = true).assertDoesNotExist()
        assertFalse(app.settings.value!!.profiles.single().rows("rules").single().getBoolean("enabled"))
        assertTrue(app.settings.value!!.profiles.single().activeIds.isEmpty())
    }

    @Test fun mobileProfileCanBePausedWithoutChangingTheFallback() {
        val cfg = initial()
        val personal = cfg.profiles.single()
        val travel = personal.copyProfile("Travel")
        startEditor(cfg.withProfile(travel), "On cellular")
        ui.onNodeWithText("Any connection").performScrollTo().performClick()
        ui.onNodeWithText("Mobile data").performClick()
        ui.onNodeWithText("Choose…").performScrollTo().performClick()
        ui.onNode(hasText("Travel") and hasAnyAncestor(dialogWithText("Profile"))).performClick()
        ui.onNodeWithText("Save automation").performScrollTo().performClick()
        ui.awaitText("1. On cellular")
        ui.preview("automations", dialogWithText("Add automation"))
        assertFalse(app.settings.value!!.optBoolean("automatic"))
        ui.onNode(hasText("Switch automatically") and hasAnyAncestor(dialogWithText("Add automation")))
            .performScrollTo().performClick()
        ui.awaitText("Pause automation")
        val stored = Doc(requireNotNull(app.vault.read("settings")))
        val wifi = doc("network" to "wifi")
        assertEquals(travel.id, stored.profile(app.environment.value).id)
        assertEquals(personal.id, stored.profile(wifi).id)
        ui.onNode(hasText("Pause automation") and hasAnyAncestor(dialogWithText("Add automation"))).performScrollTo().performClick()
        ui.awaitText("Resume automation")
        app.environment.value = wifi
        assertEquals(travel.id, app.settings.value!!.profile(wifi).id)
        ui.onNode(hasText("Resume automation") and hasAnyAncestor(dialogWithText("Add automation"))).performScrollTo().performClick()
        ui.awaitText("Pause automation")
        assertEquals(personal.id, app.settings.value!!.profile(wifi).id)
        val sheet = hasAnyAncestor(dialogWithText("Add automation"))
        ui.onNode(hasText("Switch automatically") and sheet).performScrollTo().assertIsOn().performClick()
        ui.waitUntil(10_000) { app.settings.value?.optBoolean("automatic") == false }
        ui.onNode(hasContentDescription("Close") and sheet).performClick()
        ui.onNodeWithText("Switch automatically").performScrollTo().assertIsOff()
        ui.preview("profiles", dialogWithText("Edit profiles"))
    }

    @Test @Config(qualifiers = "en-rUS-w360dp-h640dp")
    fun addingTrustInsideAnAutomationKeepsTheDraftAndRequiresAKnownMismatchForOutside() {
        startEditor(initial().change("automatic" to true, "readWifi" to true), "Quiet away")
        ui.onNodeWithText("Trusted network").performScrollTo().performClick()
        ui.onNodeWithText("Manage trusted networks…").performClick()
        ui.onNodeWithText("Add manually").performScrollTo().performClick()
        ui.onNodeWithText("Network label").performTextInput("Studio")
        val names = ui.onAllNodes(hasText("Wi-Fi name") and hasSetTextAction())
        names[0].performScrollTo().performTextInput("Studio West")
        ui.onNodeWithText("Add another").performScrollTo().performClick()
        names[1].performScrollTo().performTextInput("Studio East")
        ui.onNodeWithText("Gateway").performScrollTo().performClick()
        ui.onNode(hasText("Gateway") and hasSetTextAction()).performScrollTo().performTextInput("192.168.50.1")
        ui.onNodeWithText("Save network").performScrollTo().performClick()
        ui.awaitText("Outside this network")
        ui.onNodeWithText("Name").assertTextContains("Quiet away")
        ui.onNodeWithText("Outside this network").performScrollTo().performClick()
        ui.onNodeWithText("Action").performScrollTo().performClick()
        val mute = hasText("Mute Activity notifications")
        ui.onNode(hasScrollToIndexAction() and hasAnyAncestor(dialogWithText("Action"))).performScrollToNode(mute)
        ui.onNode(mute).performClick()
        ui.onNodeWithText("Save automation").performScrollTo().performClick()
        ui.awaitText("1. Quiet away")
        val saved = Doc(requireNotNull(app.vault.read("settings")))
        fun muted(ssid: String, gateway: String?): Boolean {
            val evidence = gateway?.let { doc("gateways" to JSONArray(listOf(it))) }
            val env = doc("network" to "wifi", "ssid" to ssid, "wifiEvidence" to evidence).withRecognition(saved)
            return AutomationSession().evaluate(saved, env, 0L).muted
        }
        assertFalse(muted("Studio West", "192.168.50.1"))
        assertFalse(muted("Studio East", "192.168.50.1"))
        assertFalse(muted("Studio East", null))
        assertTrue(muted("Studio East", "192.168.50.254"))
        assertTrue(muted("Guest", "192.168.50.1"))
    }
}
