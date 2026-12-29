package com.lunanet.app

import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h700dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TcpTimingResultsTest {
    @get:Rule val ui = createComposeRule()

    @Test fun liveUpdatesKeepTheFailureVisibleAndOfferIndividualTimings() {
        val samples = mutableStateOf(listOf(TcpTiming(1, 91, "Connection refused")))
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK", "uiScale" to "1.2")) {
                Surface { Page { TcpTimingResults(samples.value) } }
            }
        }
        ui.onNodeWithText("Connection refused", substring = true).assertIsDisplayed()
        samples.value += TcpTiming(2, 5_000_000, "Timed out")
        ui.onNodeWithText("100% failed", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Jitter").assertDoesNotExist()

        samples.value += listOf(TcpTiming(3, 8_000), TcpTiming(4, 11_000), TcpTiming(5, 16_000),
            TcpTiming(6, 5_000_000, "Timed out"), TcpTiming(7, 6_000), TcpTiming(8, 8_000))
        ui.onNodeWithText("5 of 8 connected", substring = true).assertIsDisplayed()
        ui.preview("tcp-timing")
        ui.onNodeWithText("Attempt details").performScrollTo().performClick()
        ui.onNodeWithText("Attempt 1").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("91 µs", substring = true).performScrollTo().assertIsDisplayed()
        samples.value += TcpTiming(9, 7_000)
        ui.onNodeWithText("6 of 9 connected", substring = true).assertExists()
        ui.onNodeWithText("Attempt 1").assertExists()
    }
}
