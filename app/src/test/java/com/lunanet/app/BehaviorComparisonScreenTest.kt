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
internal class BehaviorComparisonScreenTest {
    @get:Rule val ui = createComposeRule()

    @Test fun switchToUpdateThenInspectOnlyTheUploadEvidence() {
        val app = RuntimeEnvironment.getApplication() as NetApplication
        val now = System.currentTimeMillis()
        val earlier = HistoryEntry("before", now - 100_000, app = "example.reader", domain = "books.example",
            status = "closed", visibility = "tls", appBuild = 1, recordingSegment = "A", up = 123)
        val later = earlier.copy(id = "after", time = now - 50_000, appBuild = 2, appUpdated = now - 75_000,
            recordingSegment = "B", up = 456)
        val rows = listOf(earlier, later, later.copy(id = "empty", up = 0))
        var opened: ReportEvidence? = null
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK", "uiScale" to "1.2")) {
                BehaviorComparison(app, ReportSubject(HistoryField.APP, earlier.app), rows,
                    HistoryQuery(period = HistoryPeriod.HOUR), now, 0, { opened = it }, {})
            }
        }
        ui.onNodeWithText("Compare").performClick()
        ui.onNodeWithText("Before and after an update").performClick()
        ui.awaitText("Increased uploads (1)")
        ui.onNodeWithText("Recording changed", substring = true).assertExists()
        ui.onNodeWithText("Increased uploads (1)").performScrollTo().performClick()
        ui.onNodeWithText("books.example").performClick()
        ui.waitUntil(10_000) { opened != null }
        ui.runOnIdle {
            assertEquals(listOf(later), opened?.events)
            assertEquals(setOf(HistoryFilter.UPLOAD), opened?.query?.filters)
            assertEquals(earlier.app, opened?.query?.exact?.get(HistoryField.APP))
            assertEquals(earlier.domain, opened?.query?.exact?.get(HistoryField.DESTINATION))
        }
    }
}
