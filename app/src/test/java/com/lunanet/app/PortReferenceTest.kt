package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h700dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PortReferenceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun activityPreservesTransportAndAllowsComparingTheSamePortOffline() {
        ui.awaitText("Activity")
        val app = ui.activity.application as NetApplication
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val entry = HistoryEntry("example", System.currentTimeMillis(), ip = "192.0.2.3", protocol = "udp",
            destPort = 853, status = "closed")
        app.history.testState.value = HistoryState(ready = true, events = listOf(entry))
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(entry.ip)
        ui.onNodeWithText(entry.ip).performClick()
        ui.onNodeWithText("Port reference").performScrollTo().performClick()
        ui.onNodeWithText("Port number or service").assertTextContains("853")
        ui.onNodeWithText("UDP").assertIsSelected()
        ui.onNodeWithText("DNS over QUIC", substring = true).assertIsDisplayed()
        ui.onNodeWithText("DNS over TLS", substring = true).assertDoesNotExist()
        ui.onNodeWithText("All").performClick()
        ui.onNodeWithText("DNS over TLS", substring = true).assertIsDisplayed()
        ui.preview("port-reference", dialogWithText("Port number or service"))
        ui.onNodeWithText("TCP").performClick()
        ui.onNodeWithText("DNS over QUIC", substring = true).assertDoesNotExist()
    }

    @Test fun nameSearchAndUnlistedPortRangesWorkWithoutANetwork() {
        ui.awaitText("Tools")
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Port reference").performScrollTo().performClick()
        val field = ui.onNodeWithText("Port number or service")
        field.performTextReplacement("sMb")
        ui.onNodeWithText("445 · TCP", substring = true).assertIsDisplayed()
        field.performTextReplacement("65535")
        ui.onNodeWithText("Dynamic or private port", substring = true).assertIsDisplayed()
        field.performTextReplacement("65536")
        ui.onNodeWithText("Enter a port from 0 to 65535.").assertIsDisplayed()
        field.performTextReplacement("0")
        ui.onNodeWithText("Port 0 is reserved").assertIsDisplayed()
    }
}
