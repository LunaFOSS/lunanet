package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ActivityViewStatsTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication

    @Test fun inspectTimeAndDrillDownWithSavedFiltersThenHandleCleanup() {
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val reader = app.installSample("Reader", android.R.drawable.ic_menu_agenda)
        val now = System.currentTimeMillis()
        val event = HistoryEntry("event", now, app = reader, domain = "books.example", network = "mobile",
            status = "closed", visibility = "tls", up = 512, down = 1536)
        app.history.testState.value = HistoryState(ready = true, events = listOf(event,
            event.copy(id = "excluded", domain = "excluded.example", network = "wifi"),
            event.copy(id = "earlier", time = now - 150_000, down = 3584)))
        val query = HistoryQuery(period = HistoryPeriod.FIVE_MINUTES, filters = setOf(HistoryFilter.MOBILE))
        val view = SavedActivityView("sample", "On mobile", HistorySource.EVENTS, query)
        var opened: HistoryQuery? = null
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK")) { ActivityViewStats(app, view, {}) { opened = it } }
        }
        ui.awaitText("Reader")
        ui.onNode(hasText("6.0 KiB") and !hasClickAction()).assertIsDisplayed()
        ui.onNodeWithText("Previous period").assertExists()
        ui.onNodeWithContentDescription("Previous interval").performClick()
        ui.onAllNodesWithText("0 events", substring = true).onFirst().assertExists()
        ui.preview("activity-view-statistics", dialogWithText("Statistics"))
        ui.onNodeWithText("Reader").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(setOf(reader), opened?.selectedApps)
            assertEquals(query.filters, opened?.filters)
            assertEquals(HistoryField.ROW, opened?.group)
        }
        ui.onNodeWithText("excluded.example").assertDoesNotExist()
        ui.onNodeWithText("books.example").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(event.domain, opened?.exact?.get(HistoryField.DESTINATION))
            assertEquals(query.period, opened?.period)
            assertFalse(view.query.compare)
        }
        app.history.testState.value = HistoryState(ready = true)
        ui.awaitText("No matches in this period")
        ui.onNodeWithText("books.example").assertDoesNotExist()
    }

    @Test fun dailyUsageShowsRoutesWithNoDestinationDataOrShortPeriods() {
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val total = HistoryEntry("day", System.currentTimeMillis(), app = "", route = "direct",
            network = "wifi", status = "total", count = 33, up = 20)
        app.history.testState.value = HistoryState(ready = true, daily = listOf(total))
        val view = SavedActivityView("day", "Usage", HistorySource.DAILY, HistorySource.DAILY.defaultQuery)
        var opened: HistoryQuery? = null
        ui.setContent {
            LunaTheme(mapOf("theme" to "LIGHT", "uiScale" to "1.2")) { ActivityViewStats(app, view, {}) { opened = it } }
        }
        ui.awaitText("Top routes")
        ui.onNodeWithText("Top destinations").assertDoesNotExist()
        ui.onNodeWithText("Direct (no VPN)").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("direct", opened?.exact?.get(HistoryField.TUNNEL)) }
        ui.onNodeWithText("Time period").performScrollTo().performClick()
        ui.onNodeWithText("Last hour").assertDoesNotExist()
        ui.onNodeWithText("Last 7 days").performScrollTo().performClick()
        ui.awaitText("Previous period")
        ui.onNodeWithText("Show all routes").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(HistoryPeriod.WEEK, opened?.period)
            assertEquals(HistoryField.TUNNEL, opened?.group)
        }
    }
}
