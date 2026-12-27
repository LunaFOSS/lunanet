package com.lunanet.app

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
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h820dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TcpStreamScreenTest {
    @get:Rule val ui = createComposeRule()

    @Test fun followsBothDirectionsAndOpensTheExactSourcePacketBytes() {
        val source = with(StreamFixture) {
            capture(page(0, segment(100, flags = 2), segment(300, incoming = true, flags = 18),
                segment(101, "ping"), segment(301, "pong", incoming = true)))
        }
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK")) {
                SheetFrame("Packet timeline", {}) { PacketTimeline(source, StreamFixture.peer, tcp = true, limited = true) }
            }
        }
        ui.awaitText("Follow TCP stream")
        ui.onNodeWithText("Follow TCP stream").performClick()
        ui.awaitText("ping")
        ui.onNodeWithText("Partial capture", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Received · #4", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Hex").performClick()
        ui.onNodeWithText("70 6f 6e 67").assertIsDisplayed()
        ui.onNodeWithText("pong").assertDoesNotExist()
        ui.onNodeWithText("Both").performClick()
        ui.onNodeWithText("70 69 6e 67").assertIsDisplayed()
        ui.onNodeWithText("pong").performClick()
        ui.awaitText("Packet 4")
        ui.awaitText("0x28–0x2b · 4 bytes")
        ui.onNodeWithText("0x28–0x2b · 4 bytes").performScrollTo().assertIsDisplayed()
        ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText("Packet 4"))).performClick()
        ui.onNodeWithText("Both").assertIsSelected()
        ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText("TCP stream"))).performClick()
        ui.onNodeWithText("#3   ACK").performClick()
        ui.onNodeWithText("Show in TCP stream").performScrollTo().performClick()
        ui.awaitText("ping")
        ui.onNodeWithText("Sent · #3", substring = true).assertIsDisplayed()
    }

    @Test fun scrollingAcrossGapsAndChangingFormatsKeepsPacketLinksOnTheCurrentCapture() {
        fun snapshot(label: String) = with(StreamFixture) {
            val packets = mutableListOf(segment(100, flags = 2), segment(200, incoming = true, flags = 18))
            var sent = 101
            var received = 201
            repeat(6) { i ->
                val request = "$label request $i"
                val response = "response $i ".repeat(32)
                packets += segment(sent, request)
                packets += segment(received, response, incoming = true)
                sent += request.length
                received += response.length + 2
            }
            packets += segment(sent, "$label end")
            packets += segment(received + 3, incoming = true, flags = 17)
            capture(page(0, *packets.toTypedArray()))
        }
        val source = mutableStateOf(snapshot("earlier"))
        ui.setContent {
            LunaTheme { TcpStreamSheet(source.value, StreamFixture.peer, limited = true) {} }
        }
        ui.awaitText("earlier request 0")
        val stream = ui.onNode(hasScrollToIndexAction() and hasAnyAncestor(dialogWithText("TCP stream")))
        stream.performTouchInput { swipeUp(durationMillis = 120) }
        ui.onNodeWithText("Hex").performClick()
        stream.performTouchInput { swipeDown(durationMillis = 120) }
        ui.onNodeWithText("Both").performClick()
        stream.performScrollToNode(hasText("Received · 5 missing bytes"))
        ui.onNodeWithText("Received · 5 missing bytes").assertIsDisplayed()
        stream.performTouchInput { swipeDown(durationMillis = 120) }
        ui.onNodeWithText("Text").performClick()
        stream.performScrollToIndex(0)
        ui.onNodeWithText("earlier request 0").assertIsDisplayed()

        ui.runOnIdle { source.value = snapshot("new") }
        ui.awaitText("new request 0")
        stream.performScrollToNode(hasText("new end"))
        ui.onNodeWithText("new end").performScrollTo().performClick()
        ui.awaitText("Packet 15")
        ui.awaitText("0x28–0x2e · 7 bytes")
        ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText("Packet 15"))).performClick()
        ui.onNodeWithText("new end").assertIsDisplayed()
    }

    @Test fun findsTheMatchingPageAndSelectsOnlyTheSearchHitInThePacket() {
        val source = with(StreamFixture) {
            capture(page(0, segment(10, flags = 2), segment(11, "abc")), page(500, segment(14, "defg")), sent = "abcdefg")
        }
        ui.setContent {
            LunaTheme(mapOf("theme" to "LIGHT")) {
                TcpStreamSheet(source, StreamFixture.peer, limited = false, match = CaptureHit(0, "sent", 4, 2)) {}
            }
        }
        ui.awaitText("Page 2 of 2")
        ui.onNodeWithText("Match · 0x4–0x5 · 2 bytes").assertIsDisplayed()
        ui.onNodeWithText("defg").performClick()
        ui.awaitText("Packet 3")
        ui.awaitText("0x29–0x2a · 2 bytes")
    }
}
