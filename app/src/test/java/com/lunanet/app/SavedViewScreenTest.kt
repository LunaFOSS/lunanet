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
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SavedViewScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun savePinAndOpenHistoryFromDataUsageThenReturnToPreviousList() {
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val now = System.currentTimeMillis()
        val first = HistoryEntry("first", now, ip = "192.0.2.20", network = "mobile", up = 40, status = "closed")
        val second = first.copy(id = "second", ip = "192.0.2.21", network = "wifi")
        app.history.recordEvent(first.metadata())
        app.history.recordEvent(second.metadata())
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.awaitText(first.ip)
        ui.onNodeWithContentDescription("Filters and sort").performClick()
        ui.onNodeWithText("Networks").performScrollTo().performClick()
        ui.onNodeWithText("Mobile data").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Close filters").performClick()
        ui.onNodeWithContentDescription("Saved views").performClick()
        ui.onNodeWithText("Save current view").performClick()
        ui.onNodeWithText("View name").performTextInput("Cellular")
        ui.onNodeWithText("Pin to Activity").performClick()
        ui.onNodeWithText("View icon").performClick()
        ui.onNodeWithContentDescription("Mobile data").performScrollTo().performClick()
        ui.onNodeWithText("Save view").performScrollTo().performClick()
        ui.waitUntil(10_000) {
            ui.onAllNodesWithContentDescription("Statistics for Cellular").fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithText("View name").fetchSemanticsNodes().isEmpty()
        }
        val stored = Doc(requireNotNull(app.vault.read("settings"))).activityViews().single()
        assertEquals("cellular", stored.icon)
        assertTrue(stored.pinned)
        assertEquals(setOf(HistoryFilter.MOBILE), stored.query.filters)
        ui.onNode(hasText("Cellular") and hasText("Mobile data") and hasAnyAncestor(dialogWithText("Saved views")))
            .assertIsDisplayed()
        ui.preview("activity-saved-views", dialogWithText("Saved views"))
        ui.onNodeWithContentDescription("Statistics for Cellular").assertIsDisplayed()
        ui.onNodeWithContentDescription("Alerts for Cellular").assertIsDisplayed()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("Cellular").assertIsSelected()
        ui.preview("activity-saved-active")
        ui.onNodeWithContentDescription("Exit saved view").performClick()
        ui.awaitText(second.ip)
        ui.onNodeWithText("Cellular").assertIsNotSelected()
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithText("Cellular").assertIsNotSelected().performClick()
        ui.onNodeWithText("History").assertIsSelected()
        ui.awaitText(first.ip)
        ui.onNodeWithText(second.ip).assertDoesNotExist()
        ui.onNodeWithText("Cellular").assertIsSelected()
        val activity = ui.activity
        ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Data usage").assertIsSelected()
    }

    @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h760dp-night")
    @Test fun exitEditedUnpinnedViewRestoresDefaultDataUsageAndKeepsTheSavedSearch() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val daily = HistorySource.DAILY
        val usage = SavedActivityView(newId(), "Mobile totals for the last seven days", daily,
            daily.defaultQuery.copy(search = "reader", period = HistoryPeriod.WEEK))
        app.settings.value = initial().change("uiScale" to "1.2").withActivityView(usage)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("Saved views")
        ui.onNodeWithText("Saved views").performScrollTo().performClick()
        ui.awaitText(usage.name)
        ui.onNodeWithText(usage.name).performScrollTo().performClick()
        ui.onNodeWithText("Data usage").assertIsSelected()
        ui.onNodeWithText("Search activity").performScrollTo().performTextReplacement("other")
        ui.onNodeWithContentDescription("Filters and sort").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Exit saved view").performScrollTo().assertIsDisplayed()
        ui.preview("activity-saved-edited")
        ui.onNodeWithContentDescription("Saved views").performScrollTo().performClick()
        ui.onNodeWithText("Exit saved view").performClick()
        ui.onNodeWithText("Data usage").assertIsSelected()
        ui.onNodeWithText("Search activity").assertDoesNotExist()
        ui.onNodeWithContentDescription("Exit saved view").assertDoesNotExist()
        ui.onNodeWithText(usage.name).assertDoesNotExist()
        ui.onNodeWithText("Saved views").performScrollTo().performClick()
        ui.onNodeWithText(usage.name).performScrollTo().performClick()
        ui.onNodeWithText("Search activity").assertTextContains("reader")
    }

    @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h760dp-night")
    @Test fun editDataUsageFromEmptyHistoryThenConfirmDeletion() {
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val usage = SavedActivityView(newId(), "Data totals", HistorySource.DAILY,
            HistorySource.DAILY.defaultQuery, alert = ActivityAlert(AlertKind.BYTES, threshold = 1024))
        app.settings.value = initial().change("uiScale" to "1.2").withActivityView(usage)
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.awaitText("Saved views")
        ui.onNodeWithText("Saved views").performScrollTo().performClick()
        ui.awaitText("Data totals")
        ui.preview("activity-saved-narrow", dialogWithText("Saved views"))
        ui.onNodeWithContentDescription("Options for Data totals").performScrollTo().performClick()
        ui.onNodeWithText("Edit view").performClick()
        ui.onNodeWithText("View name").performTextReplacement("Reading")
        ui.onNodeWithText("View icon").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Reading").performScrollTo().performClick()
        ui.onNodeWithText("Filters and sorting").performScrollTo().performClick()
        ui.onNodeWithText("Search activity").performTextInput("reader")
        ui.onNodeWithText("Apply").performClick()
        ui.onNodeWithText("Save view").performScrollTo().performClick()
        ui.waitUntil(10_000) {
            ui.onAllNodesWithContentDescription("Options for Reading").fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithText("View name").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(usage.copy(name = "Reading", icon = "reading", query = usage.query.copy(search = "reader")),
            app.settings.value!!.activityViews().single())
        ui.onNodeWithContentDescription("Options for Reading").performScrollTo().performClick()
        ui.onNodeWithText("Delete view").performClick()
        ui.onNodeWithText("Delete Reading?").assertIsDisplayed()
        assertEquals(1, app.settings.value!!.activityViews().size)
        ui.onNodeWithText("Delete").performClick()
        ui.waitUntil(10_000) { app.settings.value!!.activityViews().isEmpty() }
        ui.awaitText("Save a view to reuse", substring = true)
    }
}
