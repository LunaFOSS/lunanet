package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RecurringReportTest {
    @get:Rule val ui = createComposeRule()

    @Test fun showsTimingAndOpensOnlyTheEventsBehindThePattern() {
        val rows = (0..5).map { i ->
            HistoryEntry("event$i", 1_700_000_000_000 + i * 60_000L, app = "example.reader",
                ip = "192.0.2.1", domain = "sync.example", visibility = "inferred",
                status = "closed", destPort = 443, protocol = "tcp", up = 100, down = 300,
                background = i > 0, screenOn = if (i == 0) null else i < 3)
        }
        val other = rows.first().copy(id = "other", time = rows.first().time - 500_000L)
        val patterns = runBlocking { recurringTraffic(rows + other) }
        var evidence: ReportEvidence? = null
        ui.setContent { LunaTheme { RecurringReport(patterns, { evidence = it }) {} } }
        ui.onNodeWithText("6 times", substring = true).assertExists()
        ui.onNodeWithText("Timing and data").performClick()
        ui.onNodeWithText("3 of 5 known").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("5 of 6 events").assertExists()
        ui.onNodeWithText("≈ sync.example").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(rows.reversed(), evidence?.events)
            assertEquals("example.reader", evidence?.query?.exact?.get(HistoryField.APP))
        }
        ui.preview("recurring-traffic", dialogWithText("Recurring traffic"))
    }
}
