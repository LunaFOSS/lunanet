package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class CaptureScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val pkg = "example.notes"
    private fun setup() {
        app.installSample("Notes", android.R.drawable.ic_menu_edit, pkg = pkg)
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
    }

    private fun samples(out: ByteArray, received: ByteArray = byteArrayOf()) = requireNotNull(CapturedBytes.read(doc(
        "sentPreview" to Base64.getEncoder().encodeToString(out),
        "receivedPreview" to Base64.getEncoder().encodeToString(received))))

    @Test fun openExportReflectsCleanupWithoutAddingNewTraffic() {
        setup()
        val entry = HistoryEntry("closed", System.currentTimeMillis(), app = pkg, domain = "notes.example",
            status = "closed", applicationProtocol = "HTTP", storedPayload = true, hasPackets = true)
        val state = app.history.testState
        state.value = HistoryState(events = listOf(entry), ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("notes.example")
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.onNodeWithText("Export activity").performClick()
        ui.awaitText("HTTP archive (.har)")
        ui.onNodeWithText("Packet capture (.pcap)").assertExists()

        val removed = entry.copy(storedPayload = false, hasPackets = false, captureRemoved = true)
        state.value = state.value.copy(events = listOf(removed, entry.copy(id = "new")))
        ui.waitUntil(10_000) { ui.onAllNodesWithText("HTTP archive (.har)").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithText("1 matching record").assertExists()
        ui.onNodeWithText("Event details (.json)").assertExists()
        ui.onNodeWithText("Packet capture (.pcap)").assertDoesNotExist()
    }

    @Test fun runningSessionIncludesActiveAndFinishedBytesWithoutEnablingPersistence() {
        setup()
        app.phase.value = Phase.ON
        val now = System.currentTimeMillis()
        val active = HistoryEntry("open", now, app = pkg, network = "wifi", ip = "192.0.2.17",
            protocol = "tcp", domain = "sync.example", visibility = "inferred", status = "active",
            route = "direct", up = 4, payload = samples("Sync".encodeToByteArray()))
        val finished = active.copy(id = "closed", time = now - 2_000, domain = "notes.example",
            status = "closed", up = 11, payload = samples("Save a note".encodeToByteArray()))
        val state = app.history.testState
        state.value = HistoryState(events = listOf(finished, active), sessionStart = now - 5_000, ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("sync.example")
        ui.onNodeWithText("Session only").assertIsDisplayed()
        ui.onNodeWithText("Data captured", substring = true).assertDoesNotExist()
        ui.onNode(hasText("sync.example") and hasText("Active")).assertIsDisplayed()
        ui.onNodeWithText("sync.example").performClick()
        ui.onNodeWithText("Request and response data").performScrollTo().performClick()
        ui.awaitText("Sync")
        ui.onNodeWithText("Sync").performScrollTo().assertIsDisplayed()
        val update = active.copy(up = 10, duration = 2_000, payload = samples("Sync notes".encodeToByteArray()))
        state.value = state.value.copy(events = listOf(finished, update))
        ui.awaitText("Sync notes")
        ui.onNodeWithText("Delete record").assertDoesNotExist()
        ui.preview("capture", isDialog())
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithText("History").performClick()
        ui.awaitText("notes.example")
        ui.onNodeWithText("Completed").assertDoesNotExist()
        ui.onNodeWithText("notes.example").performClick()
        ui.onNodeWithText("Request and response data").performScrollTo().performClick()
        ui.awaitText("Save a note")
        ui.onNodeWithText("Save a note").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Delete record").performScrollTo().assertExists()
    }

    @Test fun clearingDiskCapturesDropsTheOpenPreviewAndProtocolReport() {
        setup()
        val sent = "POST /notes HTTP/1.1\r\nHost: notes.example\r\nContent-Length: 10\r\n\r\nFresh note"
        val row = doc("id" to "stored", "time" to System.currentTimeMillis(), "status" to "closed",
            "app" to pkg, "domain" to "notes.example", "ip" to "192.0.2.19", "protocol" to "tcp",
            "up" to sent.length, "sentPreview" to Base64.getEncoder().encodeToString(sent.encodeToByteArray()))
        runBlocking { app.history.drain(eventPage(row)) }
        assertNull(app.history.state.value.events.single().payload)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("notes.example")
        ui.onNodeWithText("notes.example").performClick()
        ui.onNodeWithText("Protocol details").performScrollTo().performClick()
        ui.awaitText("HTTP Host")
        ui.onNodeWithText("Request and response data").performScrollTo().performClick()
        ui.awaitText("Fresh note")
        app.history.clearCaptures()
        ui.awaitText("Captured data removed during cleanup.")
        ui.onNodeWithText("Fresh note").assertDoesNotExist()
        ui.onNodeWithText("HTTP Host").assertDoesNotExist()
        ui.onNodeWithText("Search captured data").assertDoesNotExist()
    }

    @Test fun openBothDirectionsFromCombinedHistoryIncludingRawAndDnsDetails() {
        setup()
        val now = System.currentTimeMillis()
        val request = "POST /notes HTTP/1.1\r\nHost: notes.example\r\nContent-Length: 16\r\n\r\nBuy green apples"
        val reply = "HTTP/1.1 201 Created\r\nContent-Length: 5\r\n\r\nSaved"
        val record = HistoryEntry("sample", now, app = pkg, network = "wifi", ip = "192.0.2.19",
            protocol = "tcp", destPort = 80, domain = "notes.example", visibility = "inferred",
            status = "closed", route = "direct", up = request.length.toLong(), down = reply.length.toLong(),
            payload = samples(request.encodeToByteArray(), reply.encodeToByteArray()))
        val tls = record.copy(id = "tls", ip = "192.0.2.20", time = now - 500, domain = "", destPort = 443,
            visibility = "unknown", up = 13, down = 0, payload = samples(byteArrayOf(23, 3, 3, 0, 8, 0, 0, 45, 92, 32, 11, 22, 13)))
        val dns = record.copy(id = "dns", ip = "10.111.0.2", time = now - 1000, domain = "cdn.example",
            protocol = "udp", destPort = 53, dns = true, dnsType = "A", dnsCode = "NOERROR", visibility = "query",
            dnsAnswers = listOf("192.0.2.77"), payload = null, up = 29, down = 60)
        val snapshot = HistoryState(HistoryOptions(persistent = true),
            events = listOf(dns, tls, record), ready = true)
        app.history.testState.value = snapshot
        ui.onNodeWithText("Activity").performClick()
        ui.onNodeWithText("History").performClick()
        ui.awaitText("notes.example")
        ui.onNodeWithText("Direct (no VPN)", substring = true).assertDoesNotExist()
        ui.onNodeWithText("TCP 80", substring = true).assertIsDisplayed()
        ui.onNodeWithText("notes.example").performClick()
        ui.onNodeWithText("Started ${record.dateText()}").assertIsDisplayed()
        ui.onNodeWithText("Direct (no VPN)").assertIsDisplayed()
        ui.onNodeWithText("Inferred name").assertIsDisplayed()
        ui.onNodeWithText("Likely match from DNS.", substring = true).assertIsDisplayed()
        ui.onNode(hasText(trafficBytes(record.bytes)) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        ui.onNodeWithText("Technical details").performScrollTo().performClick()
        ui.onNodeWithText("TCP").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("80").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Technical details").performScrollTo().performClick()
        ui.onNodeWithText("Request and response data").performScrollTo().performClick()
        ui.awaitText("Buy green apples")
        // Body text lives in its own list. Scroll the enclosing page to the
        // control below it so these short previews are inside the viewport.
        fun assertBodyVisible(text: String) {
            ui.onNodeWithText("Raw bytes (hex)").performScrollTo()
            ui.onNodeWithText(text).assertIsDisplayed()
        }
        assertBodyVisible("Buy green apples")
        ui.preview("http-request", isDialog())
        ui.onNodeWithText("Headers").performClick()
        ui.onNodeWithText("Body preview").performScrollTo()
        ui.onNodeWithText("Host: notes.example", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Received").performScrollTo().performClick()
        ui.awaitText("Saved")
        assertBodyVisible("Saved")
        ui.onNodeWithText("Request and response data").performScrollTo().performClick()
        ui.onNodeWithText("Saved").assertDoesNotExist()
        ui.onNodeWithText("All pages · Sent and received").performScrollTo().assertIsDisplayed()
        ui.preview("capture-search-row", isDialog())
        ui.onNodeWithText("Request and response data").performScrollTo().performClick()
        ui.awaitText("Saved")
        assertBodyVisible("Saved")
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("192.0.2.20").performClick()
        ui.onNodeWithText("Request and response data").performScrollTo().performClick()
        ui.awaitText("Raw bytes (hex)")
        ui.onNodeWithText("17 03 03", substring = true).assertExists()
        ui.onNodeWithText("Raw bytes (hex)").performScrollTo()
        ui.preview("tls-bytes", isDialog())
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("cdn.example").performClick()
        ui.onNodeWithText("IPv4 address (A)").assertIsDisplayed()
        ui.onNodeWithText("No error (NOERROR)").assertIsDisplayed()
        ui.onNodeWithText("192.0.2.77").assertIsDisplayed()
        ui.preview("dns-reply", isDialog())
    }
}
