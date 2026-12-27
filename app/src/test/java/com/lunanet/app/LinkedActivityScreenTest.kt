package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h820dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class LinkedActivityScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun liveUpdateKeepsAnOpenStreamStableAndReopeningLoadsTheNewTail() {
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val time = System.currentTimeMillis()
        fun publish(finished: Boolean) {
            val chunks = if (finished) listOf("opening", "new tail") else listOf("opening")
            val packets = with(StreamFixture) {
                page(0, segment(99, flags = 2), *chunks.mapIndexed { i, text -> segment(100 + i * 7, text) }.toTypedArray())
            }
            val encoder = Base64.getEncoder()
            val payload = CapturedBytes.read(doc("pcap" to encoder.encodeToString(packets),
                "sentPreview" to encoder.encodeToString(chunks.joinToString("").encodeToByteArray())))
            val row = HistoryEntry("one", time, app = "example.reader", domain = "stream.example",
                ip = StreamFixture.peer, visibility = "tls", protocol = "tcp", destPort = 443, payload = payload,
                up = chunks.sumOf { it.length.toLong() }, status = if (finished) "closed" else "active")
            app.history.testState.value = HistoryState(ready = true, events = listOf(row))
        }
        publish(false)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("stream.example")
        ui.onNodeWithText("stream.example").performClick()
        ui.onNodeWithText("Linked activity").performScrollTo().performClick()
        ui.onNodeWithText("Follow TCP stream").performScrollTo().performClick()
        ui.awaitText("opening")
        ui.onNodeWithText("Both").performClick()
        publish(true)
        ui.awaitText("Completed", substring = true)
        ui.onNodeWithText("Both").assertIsSelected()
        ui.onNodeWithText("new tail").assertDoesNotExist()
        ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText("TCP stream"))).performClick()
        ui.onNodeWithText("Follow TCP stream").performScrollTo().performClick()
        ui.awaitText("new tail")
    }

    @Test fun followDnsToARequestItsBytesAndPacketThenReturnToTheOpenLookup() {
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val now = System.currentTimeMillis()
        // The second request starts 300 bytes into the same TCP segment.
        val first = "GET /first HTTP/1.1\r\nX-Note: ".padEnd(296, 'a') + "\r\n\r\n"
        val request = first + "GET /news HTTP/1.1\r\nHost: news.example\r\n\r\n"
        val packets = with(StreamFixture) { page(0, segment(100, flags = 2), segment(101, request)) }
        val encoder = Base64.getEncoder()
        val payload = CapturedBytes.read(doc("pcap" to encoder.encodeToString(packets),
            "sentPreview" to encoder.encodeToString(request.encodeToByteArray())))
        val dns = HistoryEntry("question", now - 200, dns = true, dnsType = "A", dnsCode = "NOERROR",
            duration = 10, app = "example.reader", domain = "news.example", dnsAnswers = listOf(StreamFixture.peer),
            status = "closed")
        val flow = HistoryEntry("reply", now - 100, app = dns.app, ip = StreamFixture.peer, domain = dns.domain,
            visibility = "http", protocol = "tcp", destPort = 443, applicationProtocol = "HTTP", payload = payload,
            up = request.length.toLong(), status = "closed", duration = 90,
            details = doc("lookupId" to dns.id, "lookupTime" to (dns.time + 10), "firstSentMs" to 40).toString())
        app.history.testState.value = HistoryState(ready = true, events = listOf(dns, flow))
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("DNS lookup")
        ui.onNodeWithText("DNS lookup").performClick()
        ui.onNodeWithText("Linked activity").performScrollTo().performClick()
        val reason = "≈ DNS match  ·  HTTP Host"
        ui.awaitText(reason)
        ui.onNodeWithText(reason).performScrollTo().performClick()
        ui.awaitText("Connection")
        ui.onNodeWithText("Linked activity").performScrollTo().performClick()
        ui.awaitText("First data sent")
        ui.onNodeWithText("Read HTTP requests").performScrollTo()
        ui.preview("linked-activity", dialogWithText("Connection"))
        ui.onNodeWithText("Follow TCP stream").performScrollTo().performClick()
        ui.awaitText("Read HTTP")
        ui.onNodeWithText("Read HTTP").performClick()
        ui.awaitText("GET /news")
        ui.onNodeWithText("GET /news").performClick()
        ui.onNodeWithText("Request in TCP stream").performScrollTo().performClick()
        ui.awaitText("Match · 0x12c–0x13d · 18 bytes")
        ui.onNodeWithText("Match · 0x12c–0x13d · 18 bytes").performClick()
        ui.awaitText("Packet 2")
        ui.awaitText("0x154–0x165 · 18 bytes")
        val pages = listOf("Packet 2", "Match · 0x12c–0x13d · 18 bytes", "HTTP request 2", "GET /news", "TCP stream", "Connection")
        for (content in pages) {
            ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText(content))).performClick()
        }
        ui.awaitText(reason)
        ui.onNodeWithText(reason).assertIsDisplayed()
        ui.onNodeWithContentDescription("Bookmark linked events").performScrollTo().performClick()
        // Activity behind the dialog already shows "2 events" while the
        // selected records are being resolved.
        ui.awaitText("Save bookmarks")
        val dialog = hasAnyAncestor(dialogWithText("Bookmark linked events"))
        ui.onNode(dialog and hasText("2 events")).assertIsDisplayed()
        ui.onNode(dialog and hasText("Save bookmarks")).performClick()
        val library = app.history.investigations
        ui.waitUntil(10_000) { library.library.value.bookmarks.keys == setOf(dns.id, flow.id) }
        runBlocking {
            val snapshot = library.library.value.bookmarks.getValue(flow.id).entry
            assertEquals(dns.id, library.links.related(snapshot, library.state.value.events).single().row.id)
            assertArrayEquals(packets, library.captureParts(snapshot)?.read("pcap", 0))
        }
    }
}
