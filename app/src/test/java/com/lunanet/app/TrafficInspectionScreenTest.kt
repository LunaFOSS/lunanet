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
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TrafficInspectionScreenTest : InspectionSamples() {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun HistoryEntry.withBytes(sent: ByteArray, received: ByteArray) =
        copy(up = sent.size.toLong(), down = received.size.toLong(), payload = CapturedBytes.read(doc(
            "sentPreview" to Base64.getEncoder().encodeToString(sent),
            "receivedPreview" to Base64.getEncoder().encodeToString(received),
        )))

    @Test fun compareHandshakeNameAndInspectCompressedDnsWithoutOpeningRawData() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity", substring = true)
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val now = System.currentTimeMillis()
        val connection = HistoryEntry("tls", now, app = app.packageName, protocol = "tcp", network = "wifi",
            route = "direct", ip = "192.0.2.41", destPort = 443, status = "closed",
            domain = "other.example", visibility = "inferred").withBytes(record(client), record(server))
        val lookup = HistoryEntry("dns", now - 1_000, app = app.packageName, protocol = "udp", network = "wifi",
            route = "direct", ip = "10.111.0.2", destPort = 53, status = "closed", dns = true,
            domain = "cdn.example", visibility = "query", dnsType = "A", dnsCode = "NOERROR",
            dnsAnswers = listOf("192.0.2.41")).withBytes(
                octets(0, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0) + question,
                response(1) + answer(1, octets(192, 0, 2, 41)),
            )
        app.history.testState.value = HistoryState(
            options = HistoryOptions(persistent = true), events = listOf(connection, lookup), ready = true,
        )
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("other.example", substring = true)
        ui.onNodeWithText("other.example", substring = true).performScrollTo().performClick()
        ui.onNodeWithText("TLS handshake").assertDoesNotExist()
        ui.onNodeWithText("Protocol details").performScrollTo().performClick()
        ui.awaitText("Server name (SNI)", substring = true)
        ui.onNodeWithText("different name", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNode(hasText("cdn.example") and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("h2, http/1.1").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Raw bytes (hex)").assertDoesNotExist()
        ui.preview("tls-handshake", isDialog())
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("cdn.example").performScrollTo().performClick()
        ui.onNodeWithText("DNS records").performScrollTo().performClick()
        ui.awaitText("Answer · A", substring = true)
        ui.onNodeWithText("cdn.example\n192.0.2.41\nTTL 127 s").performScrollTo().assertIsDisplayed()
        ui.preview("dns-records", isDialog())
    }
}
