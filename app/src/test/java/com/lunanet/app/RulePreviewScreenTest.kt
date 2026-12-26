package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RulePreviewScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    private fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }

    private fun openPreview(): Doc {
        ui.awaitText("Rules")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val base = initial()
        val cfg = base.withProfile(base.profiles.single().change("route" to "direct"))
        app.settings.value = cfg
        val pkg = app.installSample("Reader", android.R.drawable.ic_menu_agenda, "#33665C")
        val now = System.currentTimeMillis() - 1_000
        val event = HistoryEntry("first", now, app = pkg, network = "wifi", ip = "192.0.2.1",
            protocol = "tcp", destPort = 443, route = "direct", status = "closed")
        app.history.testState.value = HistoryState(ready = true, events = listOf(event,
            event.copy(id = "old", time = now - 7_200_000, ip = "192.0.2.2"),
            event.copy(id = "other", ip = "198.51.100.1"),
            event.copy(id = "missing", ip = "", destPort = 0)))
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Add rule").performClick()
        ui.onNodeWithText("Block IP addresses").performScrollTo().performClick()
        ui.onNodeWithText("Rule name (optional)").performTextInput("Office range")
        ui.onNodeWithText("IP addresses or ranges").performScrollTo().performTextInput("192.0.2.0/24")
        ui.onNodeWithText("Preview changes").performScrollTo().performClick()
        ui.awaitText("Newly blocked")
        return cfg
    }

    @Test fun previewSearchesChangedEventsAndBackReturnsToTheSameUnsavedDraft() {
        val saved = openPreview()
        ui.preview("rule-preview", dialogWithText("Local simulation · No traffic sent"))
        ui.onNode(hasText("Newly blocked") and hasText("2")).performScrollTo().performClick()
        ui.awaitText("2 events")
        val search = ui.onNodeWithText("Search apps, IPs or names")
        search.performTextInput("192.0.2.2")
        ui.awaitText("1 event")
        ui.onNode(hasText("192.0.2.2", substring = true) and hasClickAction() and !hasSetTextAction()).performClick()
        ui.awaitText("#1 · Office range")
        val sheet = dialogWithText("Compare decisions")
        ui.onNode(hasText("Direct (no VPN)") and hasAnyAncestor(sheet)).performScrollTo().assertIsDisplayed()
        ui.onNode(hasText("Blocked") and hasAnyAncestor(sheet)).assertIsDisplayed()
        ui.preview("rule-preview-comparison", sheet)
        back()
        search.assertTextContains("192.0.2.2")
        back()
        ui.awaitText("2 events")
        back()
        ui.onNodeWithText("Compare with").performScrollTo().performClick()
        ui.onNodeWithText("Last hour").performClick()
        ui.awaitText("Newly blocked")
        ui.onNode(hasText("Newly blocked") and hasText("1")).assertExists()
        back()
        ui.onNodeWithText("IP addresses or ranges").assertTextContains("192.0.2.0/24")
        assertSame(saved, app.settings.value)
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h690dp-night")
    fun incompleteEvidenceHasItsOwnExplanationAndNoPredictedDecision() {
        openPreview()
        ui.onNode(hasText("Unknown") and hasText("1")).performScrollTo().performClick()
        ui.awaitText("1 event")
        ui.onNode(hasText("Unknown destination", substring = true) and hasClickAction()).performClick()
        ui.awaitText("This record is missing connection details.")
        ui.onNodeWithText("This record is missing connection details.").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Proposed").assertDoesNotExist()
    }
}
