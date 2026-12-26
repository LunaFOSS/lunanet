package com.lunanet.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ListLayoutTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun fullLengthList(title: String, preview: String): SemanticsNodeInteraction {
        val sheet = dialogWithText(title)
        val dialog = ui.onNode(sheet)
        val list = ui.onNode(hasScrollToIndexAction() and hasAnyAncestor(sheet))
        val window = dialog.fetchSemanticsNode().boundsInRoot
        val bounds = list.fetchSemanticsNode().boundsInRoot
        // Allow room for the title, search controls and system bars on a tall phone.
        assertTrue("$title list ends too early: $bounds in $window", bounds.bottom >= window.bottom - window.height * .12f)
        assertTrue("$title list is too short: $bounds in $window", bounds.height >= window.height * .65f)
        ui.preview(preview, sheet)
        return list
    }

    @Test fun ruleAppPickerFillsTheSheetAndSelectsTheLastApp() {
        ui.awaitText("Rules")
        val app = ui.activity.application
        val names = listOf("Books", "Browser", "Calendar", "Camera", "Chat", "Clock", "Contacts", "Documents",
            "Downloads", "Files", "Gallery", "Mail", "Maps", "Movies", "Music", "News", "Notes", "Phone",
            "Photos", "Podcasts", "Radio", "Recorder", "Shopping", "Travel", "Weather")
        val icons = listOf(android.R.drawable.ic_menu_agenda, android.R.drawable.ic_menu_search,
            android.R.drawable.ic_menu_my_calendar, android.R.drawable.ic_menu_camera, android.R.drawable.ic_menu_send)
        val colors = listOf("#366C60", "#614C92", "#305385", "#32694C", "#8F4E42")
        names.forEachIndexed { index, name ->
            app.installSample(name, icons[index % icons.size], colors[index % colors.size])
        }
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Add rule").assertIsDisplayed().performClick()
        ui.onNodeWithText("Block an app").performScrollTo().performClick()
        ui.onNodeWithText("Choose apps").performClick()
        ui.awaitText(names.first())
        fullLengthList("Search apps", "rule-app-picker").performScrollToNode(hasText(names.last()))
        ui.onNodeWithText(names.last()).assertIsDisplayed().performClick()
        ui.onNodeWithText("Done").performClick()
        ui.awaitText("Block connections from Weather.")
    }

    private fun udpTrace(now: Long, count: Int): CapturedBytes {
        val file = ByteBuffer.allocate(24 + count * (16 + 64)).order(ByteOrder.LITTLE_ENDIAN)
        file.putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putLong(0).putInt(65535).putInt(101)
        repeat(count) { i ->
            val micros = now * 1000 + i * 12_500
            file.putInt((micros / 1_000_000).toInt()).putInt((micros % 1_000_000).toInt()).putInt(64).putInt(64)
            val local = 0x0a000001
            val remote = 0xc0000211.toInt()
            val packet = ByteBuffer.allocate(64).putInt(0x45000040).putInt(0).putInt(0x40110000)
            if (i % 2 == 0) packet.putInt(local).putInt(remote).putShort(19200).putShort(443)
            else packet.putInt(remote).putInt(local).putShort(443).putShort(19200)
            file.put(packet.putShort(44).array())
        }
        return requireNotNull(CapturedBytes.read(doc("pcap" to Base64.getEncoder().encodeToString(file.array()))))
    }

    @Test fun packetTimelineFillsTheSheetAndBackRestoresTheLastPacket() {
        ui.awaitText("Activity")
        val app = ui.activity.application as NetApplication
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val now = System.currentTimeMillis()
        val entry = HistoryEntry("sample", now, app = app.packageName, ip = "192.0.2.17",
            protocol = "udp", destPort = 443, status = "closed", payload = udpTrace(now, 32),
            details = doc("packetsSent" to 16, "packetsReceived" to 16, "packetsCaptured" to 32).toString())
        app.history.testState.value = HistoryState(events = listOf(entry), ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(entry.ip)
        ui.onNodeWithText(entry.ip).performClick()
        ui.onNodeWithText("Packets").performScrollTo().performClick()
        ui.onNodeWithText("Inspect packets").performScrollTo().performClick()
        ui.awaitText("#1   UDP")
        val label = "#32   UDP"
        fullLengthList("Packet timeline", "packet-timeline").performTouchInput {
            val x = right - 5.dp.toPx()
            swipe(Offset(x, 16.dp.toPx()), Offset(x, bottom - 2.dp.toPx()))
        }
        val last = ui.onNode(hasText(label) and hasContentDescription("Received"))
        val top = last.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        last.performClick()
        ui.onNodeWithText("Packet 32").assertIsDisplayed()
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Packet 32").assertDoesNotExist()
        assertEquals(top, last.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
    }
}
