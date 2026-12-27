package com.lunanet.app

import android.provider.Settings
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProtectionSettingsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun settingsAuditOpensTheDirectReportAndBackRestoresEachLevel() {
        ui.awaitText("Import VPN file")
        fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Stay protected").performScrollTo().performClick()
        ui.onNodeWithText("Protection audit").performScrollTo().performClick()
        ui.awaitText("No enabled profile rules")
        ui.onNodeWithText("Outside the VPN").performScrollTo().performClick()
        ui.awaitText("Attempts only")
        ui.onNodeWithText("Attempts only").performClick().assertIsSelected()
        back()
        ui.onNodeWithText("Attempts only").assertDoesNotExist()
        ui.onNodeWithText("Outside the VPN").assertIsDisplayed()
        back()
        ui.onNodeWithText("Outside the VPN").assertDoesNotExist()
        ui.onNodeWithText("Protection audit").assertIsDisplayed()
    }

    @Test fun auditOpensTheMatchingRuleAndKeepsItsPlaceWhenProtectionChanges() {
        ui.awaitText("Tools")
        val app = ui.activity.application as NetApplication
        val cfg = initial().change("uiScale" to "1.2", "theme" to "DARK").replace("connections", exampleServer())
        val rule = newRule().change("name" to "Local library", "ips" to "192.0.2.4", "route" to "direct")
        val p = cfg.profiles.single().toggleLink("vpn", true).change("route" to "vpn", "dnsFallback" to "direct")
            .replace("rules", rule)
        fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.runOnIdle { app.settings.value = cfg.withProfile(p) }
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Protection audit").performScrollTo().performClick()
        ui.awaitText("Rules that skip the VPN")
        ui.onNodeWithText("Unknown · Start Luna Net to check").assertExists()
        ui.onNodeWithText("DNS backup without VPN", substring = true).assertExists()
        ui.preview("protection-audit", dialogWithText("Protection audit"))
        ui.onNodeWithText("Rules that skip the VPN").performScrollTo().performClick()
        ui.onNodeWithText("1. Local library").performClick()
        ui.awaitText("Edit rule")
        back()
        ui.onNodeWithText("1. Local library").assertIsDisplayed()
        back()
        ui.onNodeWithText("Rules that skip the VPN").assertIsDisplayed()
        ui.runOnIdle { app.settings.value = cfg.withProfile(p.change("noDirect" to true)) }
        ui.awaitText("Backup without VPN blocked")
        ui.awaitText("Rules that skip the VPN")
        ui.onNodeWithText("Rules that skip the VPN").performScrollTo().performClick()
        ui.onNodeWithText("This profile blocks traffic outside the VPN", substring = true).assertIsDisplayed()
    }

    @Test fun androidProtectionRefreshesIndependentlyOfTheRunningProfilesBackup() {
        ui.awaitText("Import VPN file")
        val app = ui.activity.application as NetApplication
        val vpn = doc("id" to newId(), "name" to "Test VPN", "kind" to "wg")
        val cfg = initial().replace("connections", vpn).change("uiScale" to "1.2")
        val profile = cfg.profiles.single().toggleLink(vpn.id, true)
            .change("route" to vpn.id, "fallback" to "direct")
        ui.runOnIdle { app.settings.value = cfg.withProfile(profile) }
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.awaitText("Add")
        ui.onNodeWithContentDescription("Add Luna Net to Quick Settings").performScrollTo().assertIsDisplayed()
        ui.preview("settings-tile")
        ui.onNodeWithText("Stay protected").performScrollTo().performClick()
        fun states(value: String) = ui.onAllNodes(hasText(value) and hasAnyAncestor(isDialog()))
        states("Unknown").assertCountEquals(2)
        val explanation = ui.onNodeWithText("Luna Net can only check these settings while its VPN service is running.")
        explanation.assertIsDisplayed()
        ui.preview("protection-off", isDialog())

        ui.runOnIdle {
            app.phase.value = Phase.ON
            app.appliedProfile.value = profile
            app.alwaysOn.value = true
            app.lockdown.value = false
            app.systemPolicyKnown.value = true
        }
        states("On").assertCountEquals(1)
        states("Off").assertCountEquals(1)
        explanation.assertDoesNotExist()
        ui.onNodeWithText("Use regular internet without a VPN").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Open Android VPN settings").performScrollTo().performClick()
        assertEquals(Settings.ACTION_VPN_SETTINGS, shadowOf(app).nextStartedActivity.action)
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        states("Unknown").assertCountEquals(2)
        ui.onNodeWithText("Android hasn’t reported these settings yet.").assertExists()
        explanation.assertDoesNotExist()
        ui.runOnIdle {
            app.lockdown.value = true
            app.systemPolicyKnown.value = true
        }
        states("On").assertCountEquals(2)
        ui.onNodeWithText("Android hasn’t reported these settings yet.").assertDoesNotExist()
        ui.onNodeWithText("Use regular internet without a VPN").assertExists()
        ui.runOnIdle { app.phase.value = Phase.OFF }
        states("Unknown").assertCountEquals(2)
        explanation.assertExists()
        ui.onNodeWithText("Use regular internet without a VPN").assertDoesNotExist()
    }
}
