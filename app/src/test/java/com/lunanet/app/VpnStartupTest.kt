package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.json.JSONArray
import org.junit.Assert.assertEquals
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
internal class VpnStartupTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val primary = exampleServer().change("id" to newId())
    private val extra = primary.change("id" to newId(), "name" to "Lyon")
    private val profile get() = requireNotNull(app.settings.value).profiles.single()

    @Before fun setup() {
        ui.awaitText("Activity")
        app.vault.useTestKey()
        val cfg = initial().replace("connections", primary).replace("connections", extra)
        val p = cfg.profiles.single().withDefault(primary.id).toggleLink(primary.id, true)
            .replace("rules", newRule().change("name" to "Browser", "apps" to "org.mozilla.firefox", "route" to extra.id))
        app.settings.value = cfg.withProfile(p)
    }

    private fun openOptions(name: String) {
        ui.onNodeWithContentDescription("Options for $name").performScrollTo().performClick()
        ui.onNodeWithText("When to connect").performScrollTo().performClick()
    }

    @Test fun settingAnIdleTimerEnablesTheRuleVpnWithoutChangingTheDefault() {
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        openOptions(extra.name)
        ui.onNodeWithText("On demand").performClick()
        ui.preview("vpn-on-demand", dialogWithText("Disconnect when idle for"))
        ui.onNodeWithText("Disconnect when idle for").assertTextContains("5 minutes").performScrollTo().performClick()
        ui.onNodeWithText("Custom").performScrollTo().performClick()
        val minutes = ui.onNodeWithText("Minutes (1–1,440)")
        minutes.performScrollTo().performTextReplacement("1441")
        ui.onNodeWithText("Apply").assertIsNotEnabled()
        minutes.performTextReplacement("7")
        ui.onNodeWithText("Apply").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        assertEquals(7, profile.onDemandMinutes(extra.id))
        assertEquals(primary.id, profile.internet)
        assertEquals(setOf(primary.id, extra.id), profile.activeIds.toSet())
        ui.onNodeWithContentDescription("Connect Lyon on demand").performScrollTo().assertIsOn()
        openOptions(extra.name)
        ui.onNode(hasText("Off") and hasAnyAncestor(dialogWithText("Always connected"))).performClick()
        ui.onNodeWithText("1 rule uses this connection", substring = true).assertExists()
        ui.onNodeWithText("Turn off VPN").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        assertEquals(listOf(primary.id), profile.activeIds)
        assertEquals(7, profile.savedIdleMinutes(extra.id))
        ui.onNodeWithContentDescription("Connect Lyon on demand").performScrollTo().assertIsOff().performClick()
        ui.waitUntil(5_000) { profile.onDemandMinutes(extra.id) == 7 }
        openOptions(primary.name)
        ui.onNodeWithText("On demand").assertHasNoClickAction()
        ui.onNode(hasText("Always connected") and isSelected()).assertExists()
    }

    @Test fun enableOnDemandBackupWithoutChangingTheFixedServer() {
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("If it fails").performClick()
        ui.onNode(hasText(extra.name) and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        ui.onNodeWithText("Connect Lyon").assertTextContains("Keep off").performScrollTo().performClick()
        ui.onNodeWithText("On demand · Disconnect after 5 minutes idle").performClick()
        ui.onNodeWithText("Save changes").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        assertEquals(primary.id, profile.internet)
        assertEquals(extra.id, profile.text("fallback"))
        assertEquals(5, profile.onDemandMinutes(extra.id))
        assertEquals(0, profile.onDemandMinutes(primary.id))
    }

    @Test fun sleepingAndActiveDemandAreVisibleWithoutOpeningARule() {
        val p = profile.toggleLink(extra.id, true).withIdleMinutes(extra.id, 15)
        app.settings.value = requireNotNull(app.settings.value).withProfile(p)
        app.appliedProfile.value = p
        val history = JSONArray().put(doc("Time" to 1_000L, "Action" to "sleep", "Minutes" to 15))
        val demand = doc("History" to history)
        val link = doc("ID" to extra.id, "State" to "Sleeping", "Demand" to demand)
        app.links.value = listOf(link)
        app.phase.value = Phase.ON
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("Waiting for traffic", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Lyon").performScrollTo().performClick()
        ui.onNodeWithText("When to connect").assertTextContains("On demand", substring = true)
        ui.onNodeWithText("Recent starts and stops").performScrollTo().performClick()
        ui.onNodeWithText("Disconnected after 15 minutes idle").assertExists()
        app.links.value = listOf(link.change("State" to "Handshake", "Demand" to demand.change(
            "Users" to 1, "Reasons" to JSONArray(listOf("dns:org.example.app")))))
        ui.awaitText("Using this VPN")
        ui.onNodeWithText("DNS lookup", substring = true).assertExists()
    }
}
