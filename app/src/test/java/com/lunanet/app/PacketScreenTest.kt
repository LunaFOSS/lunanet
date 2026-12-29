package com.lunanet.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PacketScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun trace(time: Long): String {
        val frame = ByteBuffer.allocate(24 + 56 * 3).order(ByteOrder.LITTLE_ENDIAN)
        frame.putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putLong(0).putInt(65535).putInt(101)
        for ((index, flags) in listOf(2, 18, 16).withIndex()) {
            frame.putInt((time / 1000).toInt()).putInt((time % 1000).toInt() * 1000 + index * 300)
            frame.putInt(40).putInt(40)
            val request = index != 1
            val ips = if (request) listOf(0x0a6f0001, 0xc0000211.toInt()) else listOf(0xc0000211.toInt(), 0x0a6f0001)
            val ports = if (request) listOf(54321, 443) else listOf(443, 54321)
            frame.put(ByteBuffer.allocate(40).putInt(0x45000028).putInt(0).putInt(0x40060000)
                .putInt(ips[0]).putInt(ips[1]).putShort(ports[0].toShort()).putShort(ports[1].toShort())
                .putInt(listOf(200, 299, 201)[index]).putInt(listOf(0, 201, 300)[index])
                .put(80).put(flags.toByte()).putShort(16384).putInt(0).array())
        }
        return Base64.getEncoder().encodeToString(frame.array())
    }

    @Test fun unlockingReturnsToTheSelectedPacketAndFieldButNeverReopensRemovedData() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        shadowOf(ui.activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        app.settings.value = initial().change("lock" to true)
        fun unlock() {
            ui.awaitText("Unlock")
            ui.onNode(isDialog()).assertDoesNotExist()
            ui.onNodeWithText("Activity").assertDoesNotExist()
            ui.onNodeWithText("Unlock").performClick()
            val activity = ui.activity
            ui.runOnIdle {
                val request = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
                check(activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, null))
            }
        }
        fun switchApps() {
            ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        }
        unlock()
        val now = System.currentTimeMillis()
        val entry = HistoryEntry("packets", now, protocol = "tcp", status = "closed", ip = "192.0.2.17",
            domain = "photos.example", payload = CapturedBytes.read(doc("pcap" to trace(now))),
            details = doc("packetsSent" to 2, "packetsReceived" to 1, "packetsCaptured" to 3).toString())
        app.history.testState.value = HistoryState(ready = true, events = listOf(entry))
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(entry.domain)
        ui.onNodeWithText(entry.domain).performClick()
        ui.onNodeWithText("Packets").performScrollTo().performClick()
        ui.onNodeWithText("Inspect packets").performScrollTo().performClick()
        ui.awaitText("#2   SYN ACK")
        ui.onNodeWithText("#2   SYN ACK").performClick()
        ui.awaitText("Packet fields")
        ui.onNodeWithText("Packet fields").performScrollTo().performClick()
        ui.onNode(hasText("TCP") and hasAnyAncestor(dialogWithText("Packet fields"))).performClick()
        ui.onNodeWithText("Source port").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Expand bytes").performScrollTo().performClick()
        val field = hasText("TCP · Source port") and hasAnyAncestor(dialogWithText("Raw bytes"))
        ui.onNode(field).assertIsDisplayed()
        switchApps()
        unlock()
        ui.awaitText("Raw bytes")
        ui.onNode(field).assertIsDisplayed()
        ui.onNodeWithText("Packet 2").assertExists()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Raw bytes").assertDoesNotExist()
        ui.onNodeWithText("Packet 2").assertIsDisplayed()
        switchApps()
        ui.awaitText("Unlock")
        app.history.testState.value = HistoryState(ready = true, events = listOf(
            entry.copy(payload = null, hasPackets = false, captureRemoved = true)))
        unlock()
        ui.awaitText("Connection")
        ui.onNodeWithText("Packet timeline").assertDoesNotExist()
        ui.onNodeWithText("Packet 2").assertDoesNotExist()
    }

    @Test fun includedDatabasesOpenOnFirstUseForBothFamilies() {
        val databases = (ui.activity.application as NetApplication).ipDatabases.value
        for (ip in listOf(byteArrayOf(8, 8, 8, 8), android.net.InetAddresses.parseNumericAddress("2001:4860:4860::8888").address)) {
            val country = requireNotNull(databases.database(NetworkDatabase.COUNTRY)).read(ip)
            val asn = requireNotNull(databases.database(NetworkDatabase.ASN)).read(ip)
            org.junit.Assert.assertTrue(country.bundled && asn.bundled)
            org.junit.Assert.assertFalse(country.country.isNullOrBlank())
            org.junit.Assert.assertEquals(15169L, asn.asn)
        }
        ui.awaitText("Tools")
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Offline databases").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Included", substring = true).fetchSemanticsNodes().size == 2 }
        ui.preview("offline-databases", dialogWithText("Offline databases"))
        ui.onNodeWithContentDescription("Update Country").assertIsNotEnabled()
        ui.onNodeWithContentDescription("Download Ghostery TrackerDB").assertIsNotEnabled()
        ui.onNodeWithContentDescription("Manage DuckDuckGo Tracker Radar").performScrollTo().performClick()
        ui.onNodeWithText("Import file").assertIsDisplayed()
        ui.onNodeWithText("GitHub source ZIP").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w360dp-h820dp")
    fun networkOwnerAndLookupStayInTheConnection() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        app.settings.value = initial().change("theme" to "DARK")
        val entry = HistoryEntry("sample", System.currentTimeMillis(), app = app.packageName,
            protocol = "tcp", applicationProtocol = "TLS", status = "closed", duration = 312,
            ip = "8.8.8.8", domain = "dns.google", visibility = "tls", destPort = 443,
            route = "wg1", tunnel = "Amsterdam", provider = "Mullvad", network = "wifi",
            up = 492, down = 4020, details = doc("kind" to "wg", "profile" to "Personal",
                "lookupScope" to "app", "lookupTtl" to 120, "dnsHint" to "dns.google").toString())
        app.history.testState.value = HistoryState(events = listOf(entry), ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("dns.google")
        ui.onNodeWithText("dns.google").performClick()
        ui.awaitText("AS15169", substring = true)
        ui.onNodeWithText("Country").assertIsDisplayed()
        ui.preview("destination", dialogWithText("DNS and WHOIS"))
        ui.onNodeWithText("DNS match").performScrollTo().performClick()
        ui.onNodeWithText("DNS and WHOIS").performScrollTo().performClick()
        ui.onNodeWithText("WHOIS").performScrollTo().performClick()
        ui.onAllNodes(isDialog()).assertCountEquals(1)
        ui.onNodeWithText("120 seconds").assertExists()
        ui.onNodeWithText("Routing and firewall").performScrollTo()
        ui.preview("inline-lookup", dialogWithText("DNS and WHOIS"))
        ui.onNodeWithText("DNS and WHOIS").performScrollTo().performClick()
        ui.onNodeWithText("WHOIS").assertDoesNotExist()
        ui.onNodeWithText("120 seconds").assertExists()
        ui.onNodeWithText("Test connection").performScrollTo().performClick()
        ui.awaitText("Start Luna Net to check a connection.")
        ui.onNodeWithText("Host or IP address").assertTextContains(entry.ip)
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("120 seconds").assertExists()
    }

    @Test fun liveCaptureStartsFromToolsAndKeepsStopControlsInHistory() {
        val activity = ui.activity
        val app = activity.application as NetApplication
        ui.awaitText("Tools")
        fun openRecorder() {
            ui.onNodeWithText("Tools").performClick()
            ui.onNodeWithText("Record live packets").performScrollTo().performClick()
        }
        openRecorder()
        ui.onNodeWithText("Choose file and record").assertDoesNotExist()
        ui.onNodeWithText("Go to Home").performClick()
        ui.onNodeWithText("Home").assertIsSelected()
        app.phase.value = Phase.ON
        openRecorder()
        ui.onNodeWithText("Unencrypted file", substring = true).assertIsDisplayed()
        ui.preview("live-recording", dialogWithText("Record live packets"))
        ui.onNodeWithText("Choose file and record").performClick()
        val picker = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, picker.intent.action)
        assertEquals("LunaNet-live.pcap", picker.intent.getStringExtra(Intent.EXTRA_TITLE))
        ui.runOnUiThread {
            activity.activityResultRegistry.dispatchResult(picker.requestCode, Activity.RESULT_CANCELED, null)
        }
        assertNull(app.captureFiles.live.value)
        app.captureFiles.live.value = Recording(packets = 20, bytes = 4096)
        ui.onNodeWithText("Stop recording").assertIsDisplayed()
        ui.onNodeWithText("Choose file and record").assertDoesNotExist()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("Recording to PCAP").assertIsDisplayed()
        ui.onNodeWithText("Activity").performClick()
        ui.onNodeWithText("Stop recording").assertIsDisplayed()
        app.captureFiles.live.value = Recording(packets = 20, bytes = 4096, done = true)
        ui.onNodeWithText("PCAP saved").assertIsDisplayed()
        ui.onNodeWithText("Dismiss").performClick()
        assertNull(app.captureFiles.live.value)
    }

    @Test fun historyAttributesObservedNamesAndInspectsOriginalHeaders() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val now = System.currentTimeMillis()
        val entry = HistoryEntry("sample", now, app = app.packageName,
            protocol = "tcp", applicationProtocol = "TLS", status = "closed", ip = "192.0.2.17",
            domain = "photos.example", visibility = "tls", destPort = 443, up = 512, down = 123,
            payload = CapturedBytes.read(doc("pcap" to trace(now))),
            details = doc("packetsSent" to 2, "packetsReceived" to 1, "packetBytesSent" to 80,
                "packetBytesReceived" to 40, "packetsCaptured" to 3, "firstPacketMs" to now,
                "lastPacketMs" to now, "tcpFlagsSent" to 18, "tcpFlagsReceived" to 18,
                "dnsHint" to "news.example", "lookupMultiple" to true).toString())
        app.history.testState.value = HistoryState(events = listOf(entry), ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("photos.example")
        ui.onNode(hasText("photos.example") and hasText("TLS 443")).assertIsDisplayed()
        ui.onNodeWithContentDescription("Inferred name").assertDoesNotExist()
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.onNodeWithText("Export activity").performClick()
        ui.onNodeWithText("Packet capture (.pcap)").assertExists()
        ui.onNodeWithText("Record live packets", substring = true).assertDoesNotExist()
        ui.preview("export", dialogWithText("Export activity"))
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("photos.example").performClick()
        ui.onNodeWithText("DNS match").performScrollTo().performClick()
        ui.onNodeWithText("news.example").assertExists()
        ui.onNodeWithText("Multiple names").performScrollTo().assertIsDisplayed()
        ui.preview("observed-name", dialogWithText("DNS match"))
        ui.onNodeWithText("Packets").performScrollTo().performClick()
        ui.onNodeWithText("Inspect packets").performScrollTo()
        ui.onNodeWithText("Multiple names").assertExists()
        ui.preview("expanded-sections", dialogWithText("DNS match"))
        ui.onNodeWithText("Inspect packets").performClick()
        ui.awaitText("#2   SYN ACK")
        ui.onNode(hasText("#1   SYN") and hasContentDescription("Sent")).assertIsDisplayed()
        ui.preview("packets", dialogWithText("Packet timeline"))
        ui.onNodeWithText("TCP analysis").performClick()
        ui.awaitText("600 µs total")
        ui.onNodeWithText("SYN ACK · #2").performClick()
        ui.awaitText("Packet fields")
        ui.onNodeWithText("300 µs").assertExists()
        ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText("Packet 2"))).performClick()
        ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText("Handshake"))).performClick()
        ui.onNode(hasText("#2   SYN ACK") and hasContentDescription("Received")).performClick()
        ui.onNodeWithText("192.0.2.17  ·  Port 443").assertExists()
        ui.onNodeWithText("300 µs").assertExists()
        ui.awaitText("Packet fields")
        ui.onNodeWithText("Packet bytes").performScrollTo().assertIsDisplayed()
        ui.preview("packet", dialogWithText("Packet 2"))
        ui.onNodeWithText("Packet fields").performScrollTo().performClick()
        ui.onNode(hasText("TCP") and hasAnyAncestor(dialogWithText("Packet fields"))).performClick()
        ui.onNodeWithText("Source port").performScrollTo().performClick()
        ui.onNodeWithText("TCP · Source port").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("0x14–0x15 · 2 bytes").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("Expand bytes").performScrollTo().performClick()
        ui.onNode(hasContentDescription("Next field") and hasAnyAncestor(dialogWithText("Raw bytes"))).performClick()
        ui.onNode(hasText("TCP · Destination port") and hasAnyAncestor(dialogWithText("Raw bytes"))).assertIsDisplayed()
        ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText("Raw bytes"))).performClick()
        ui.onNodeWithText("0x16–0x17 · 2 bytes").performScrollTo().assertIsDisplayed()

        val retained = entry.copy(payload = null, hasPackets = false, captureRemoved = true)
        app.history.testState.value = HistoryState(events = listOf(retained), ready = true)
        ui.awaitText("Captured data removed during cleanup.")
        ui.onNodeWithText("Packet bytes").assertDoesNotExist()
        ui.onNodeWithText("Packet timeline").assertDoesNotExist()
        ui.onNodeWithText("Inspect packets").assertDoesNotExist()
        ui.onNodeWithText("Originally captured").assertExists()
        ui.onNodeWithText("3 of 3").assertExists()
        ui.onNodeWithText("Export").performScrollTo().performClick()
        ui.onNodeWithText("Event details (.json)").assertExists()
        ui.onNodeWithText("Packet capture (.pcap)").assertDoesNotExist()
    }
}
