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
internal class WifiTimelineTest {
    @get:Rule val ui = createComposeRule()

    @Test fun inspectEarlierHandoffThenClearOnlySessionReadings() {
        val history = WifiHistory()
        val first = WifiLink("Lab", "02:11:22:33:44:51", 2412, -72)
        val second = WifiLink("Lab", "02:11:22:33:44:52", 5180, -49)
        val neighbor = WifiAccessPoint("02:11:22:33:44:53", "Annex", 5220, -58, 20, 0, 0, 10_000, null, "WPA2")
        val selected = mutableStateOf(listOf(neighbor))
        for (secondOfVisit in 2..160 step 2) {
            val now = secondOfVisit * 1_000L
            val radio = if (secondOfVisit < 30) first else second
            val network = CurrentNetwork(LinkType.WIFI, wifi = radio.copy(level = radio.level!! - secondOfVisit % 12))
            val point = if (secondOfVisit < 120) neighbor else neighbor.copy(level = -81, seenMs = 120_000)
            history.record(now, network, listOf(point))
        }
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK")) {
                Surface {
                    Page {
                        WifiHistoryContent(history, 160_000, selected.value, { selected.value -= it }) {}
                    }
                }
            }
        }

        val roam = ui.onNodeWithText("Roamed on Lab", substring = true)
        roam.assertDoesNotExist()
        ui.onNodeWithText("5 min").performClick()
        ui.preview("wifi-history")
        ui.onNodeWithText("Annex").performScrollTo().performClick()
        ui.awaitText("2 readings", substring = true)
        ui.onNodeWithText("-58 dBm").assertIsDisplayed()
        ui.onNodeWithText("-81 dBm").assertIsDisplayed()
        ui.onNodeWithContentDescription("Close").performClick()

        roam.performScrollTo().performClick()
        ui.onNodeWithText("${first.bssid} → ${second.bssid}").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Clear session history").performScrollTo().performClick()
        ui.onNodeWithText("Cancel").performClick()
        roam.assertExists()
        ui.onNodeWithText("Clear session history").performScrollTo().performClick()
        ui.onNodeWithText("Clear").performClick()
        ui.awaitText("No Wi-Fi readings in this period")
        roam.assertDoesNotExist()
        ui.onNodeWithText("Annex").performScrollTo().assertIsDisplayed()
    }
}
