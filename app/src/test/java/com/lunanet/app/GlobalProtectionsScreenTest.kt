package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h760dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class GlobalProtectionsScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val settings get() = requireNotNull(app.settings.value)

    private fun open(cfg: Doc) {
        ui.awaitText("Rules")
        app.vault.useTestKey()
        ui.runOnIdle { app.settings.value = cfg }
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Firewall").performClick()
        ui.onNodeWithText("Global protections").performScrollTo().performClick()
        ui.awaitText("Add protection")
    }

    private fun save() {
        ui.onNodeWithText("Save protection").performScrollTo().assertIsEnabled().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Protection name").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun appProtectionSurvivesProfileChangesAndNeedsConfirmationToBroadenOrRemove() {
        val cfg = initial()
        open(cfg)
        val pkg = app.installSample("Reader")
        ui.onNodeWithText("Add protection").performClick()
        ui.onNodeWithText("Protection name").performTextInput("Keep private")
        ui.onNodeWithText("Save protection").assertIsNotEnabled()
        ui.onNodeWithText("Choose apps").performScrollTo().performClick()
        ui.awaitText("Reader")
        ui.onNodeWithText("Reader").performClick()
        ui.onNodeWithText("Done").performClick()
        ui.awaitText("Reader → all destinations")
        ui.preview("global-protection-editor", dialogWithText("Protection name"))
        ui.onNodeWithText("Preview traffic").performScrollTo().performClick()
        ui.awaitText("Traffic impact")
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        save()
        val saved = settings.rows("protections").single()
        assertEquals(listOf(pkg), saved.packages())
        assertTrue(saved.getBoolean("enabled"))
        assertEquals("vpn", saved.text("requirement"))
        assertTrue(settings.profiles.single().rows("rules").isEmpty())

        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.awaitDialogsClosed()
        ui.runOnIdle { app.settings.value = settings.createAndSwitch("Travel", null) }
        ui.awaitText("Default for Travel")
        ui.onNodeWithText("Global protections").performScrollTo().performClick()
        ui.awaitText("Keep private")
        ui.preview("global-protections", dialogWithText("Keep private"))
        ui.onNodeWithText("Keep private").performClick()
        ui.onNodeWithContentDescription("Remove $pkg").performScrollTo().performClick()
        ui.onNodeWithText("Save protection").assertIsNotEnabled()
        ui.onNodeWithText("Apply to all traffic").performScrollTo().performClick()
        ui.onNodeWithText("Enabled after saving").performScrollTo().performClick()
        save()
        val toggle = ui.onNodeWithContentDescription("Keep private")
        toggle.assertIsOff().performClick()
        ui.onNodeWithText("Cancel").performClick()
        toggle.assertIsOff().performClick()
        ui.onNodeWithText("Enable").performClick()
        ui.waitUntil(10_000) { settings.rows("protections").single().getBoolean("enabled") }
        ui.onNodeWithText("Keep private").performClick()
        ui.onNodeWithText("Remove protection").performScrollTo().performClick()
        ui.onNodeWithText("Remove").performClick()
        ui.waitUntil(10_000) { settings.rows("protections").isEmpty() }
        assertEquals(2, settings.profiles.size)
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-notnight")
    fun changingFromPinnedRouteToDnsRequiresExplicitlyClearingIpScope() {
        val server = exampleServer().change("id" to newId())
        val protection = doc("id" to newId(), "name" to "Work sites", "enabled" to true,
            "requirement" to server.id, "ips" to "192.0.2.0/24", "domains" to "work.example")
        open(initial().replace("protections", protection))
        ui.onNodeWithText("Missing VPN · Matches blocked").performClick()
        ui.onNodeWithText("This connection was removed.", substring = true).assertExists()
        ui.onNodeWithText("Requirement").performScrollTo().performClick()
        ui.onNodeWithText("Block public DNS servers").performClick()
        ui.onNodeWithText("Save protection").assertIsNotEnabled()
        ui.onNodeWithText("IP addresses or ranges").performScrollTo().performTextClearance()
        ui.onNodeWithText("Preview traffic").performScrollTo().assertIsDisplayed()
        save()
        val saved = settings.rows("protections").single()
        assertEquals("privateDns", saved.text("requirement"))
        assertEquals("work.example", saved.text("domains"))
        assertEquals("", saved.text("ips"))
    }
}
