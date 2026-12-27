package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.util.Base64
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class CaptureSearchScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun individualConnectionCanOpenTheHexMatchInItsTcpExchange() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val packets = with(StreamFixture) { page(0, segment(71, flags = 2), segment(72, "coffee")) }
        val encoder = Base64.getEncoder()
        val payload = CapturedBytes.read(doc("pcap" to encoder.encodeToString(packets),
            "sentPreview" to encoder.encodeToString("coffee".encodeToByteArray())))
        val row = HistoryEntry("single", System.currentTimeMillis(), status = "closed", domain = "coffee.example",
            ip = StreamFixture.peer, protocol = "tcp", payload = payload)
        app.history.testState.value = HistoryState(events = listOf(row), ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("coffee.example")
        ui.onNodeWithText("coffee.example").performClick()
        ui.onNodeWithText("Search captured data").performScrollTo().performClick()
        ui.awaitText("Find text")
        ui.onNodeWithText("Hex").performClick()
        ui.onNodeWithText("Find hex").performTextInput("66 66")
        ui.onNodeWithContentDescription("Search payloads").performClick()
        val match = "Sent  ·  0x2–0x3 · 2 bytes"
        ui.awaitText(match)
        ui.onNodeWithText(match).performClick()
        ui.awaitText("0x2–0x3 · 2 bytes")
        ui.onNodeWithText("Follow TCP stream").performClick()
        ui.awaitText("Match · 0x2–0x3 · 2 bytes")
        ui.onNodeWithText("coffee").assertIsDisplayed()
    }

    @Test fun searchRespectsActivityFilterAndCleanupRemovesOpenBytes() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val payload = CapturedBytes.preview(byteArrayOf(), (" ".repeat(8000) + "tea42").encodeToByteArray(), false)
        val row = HistoryEntry("one", System.currentTimeMillis(), status = "closed", domain = "tea.example",
            ip = "192.0.2.17", protocol = "tcp", payload = payload)
        val state = app.history.testState
        val other = row.copy(id = "two", domain = "coffee.example")
        state.value = HistoryState(events = listOf(row, other), ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("tea.example")
        ui.onNodeWithContentDescription("Search activity").performClick()
        ui.onNodeWithText("Search activity").performTextInput("tea.")
        ui.waitUntil(10_000) {
            ui.onAllNodesWithText("coffee.example").fetchSemanticsNodes().isEmpty() &&
                ui.onAllNodesWithText("tea.example").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.onNodeWithText("Search captured data").performClick()
        ui.awaitText("All pages · Sent and received · 1 event")
        ui.onNodeWithText("Regex").performClick()
        ui.onNodeWithText("Regular expression").performTextInput("tea[0-9]+")
        ui.onNodeWithContentDescription("Search payloads").performClick()
        val match = "Received  ·  0x1f40–0x1f44 · 5 bytes"
        ui.awaitText(match)
        ui.onNodeWithText(match).performClick()
        ui.awaitText("0x1f40–0x1f44 · 5 bytes")
        ui.onNodeWithContentDescription("Copy selection").assertIsDisplayed()
        state.value = state.value.copy(events = listOf(row.withoutCapture(), other))
        ui.awaitText("Captured data is no longer available.")
        ui.onNodeWithText("Matching bytes").assertDoesNotExist()
    }
}
