package com.lunanet.app

import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

// Saving settings validates profiles through JNI. Match BridgeTest's graphics
// mode so Robolectric shares its class loader for liblunanet.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ScreenshotSettingTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun openPermissions() {
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Permissions and app lock").performScrollTo().performClick()
    }

    private fun checkWindows(blocked: Boolean) = ui.runOnIdle {
        val sheet = requireNotNull(ShadowDialog.getLatestDialog())
        assertEquals(blocked, ui.activity.window.attributes.flags and FLAG_SECURE != 0)
        assertEquals(blocked, requireNotNull(sheet.window).attributes.flags and FLAG_SECURE != 0)
    }

    @Test fun screenshotsAreAllowedUntilBlockedAndTheOpenSheetUpdatesImmediately() {
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("Settings").fetchSemanticsNodes().isNotEmpty() }
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        openPermissions()
        val toggle = ui.onNodeWithText("Block screenshots")
        toggle.assertIsOff()
        checkWindows(false)

        toggle.performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value?.optBoolean("blockScreenshots") == true }
        toggle.assertIsOn()
        checkWindows(true)

        val saved = Doc(requireNotNull(app.vault.read("settings")))
        assertEquals(true, saved.getBoolean("blockScreenshots"))
        app.settings.value = saved
        ui.activityRule.scenario.recreate()
        ui.onNode(dialogWithText("Permissions and app lock")).assertIsDisplayed()
        toggle.assertIsOn()
        checkWindows(true)

        toggle.performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value?.optBoolean("blockScreenshots") == false }
        toggle.assertIsOff()
        checkWindows(false)
        assertEquals(false, Doc(requireNotNull(app.vault.read("settings"))).getBoolean("blockScreenshots"))
    }
}
