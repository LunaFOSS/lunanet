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
