package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h780dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PacketPageTest {
    @get:Rule val ui = createComposeRule()

    private fun page(start: Int, count: Int): ByteArray {
        val file = ByteBuffer.allocate(24 + count * 44).order(ByteOrder.LITTLE_ENDIAN)
        file.putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putLong(0).putInt(65535).putInt(101)
        repeat(count) { i ->
            val packet = ByteBuffer.allocate(28).putInt(0x4500001c).putInt(0).putInt(0x40110000)
                .putInt(0x0a000001).putInt(0xc0000201.toInt()).putShort(32000).putShort(443).putShort(8).array()
            file.putInt(1_700_000_000).putInt((start + i) * 250).putInt(28).putInt(28).put(packet)
        }
        return file.array()
    }

    private fun await(number: Int) {
        val label = "#$number   UDP"
        ui.awaitText(label)
        ui.onNode(hasText(label) and hasContentDescription("Sent")).assertIsDisplayed()
    }

    @Test fun jumpingToLastPagePreservesAbsolutePacketNumberAndTimingWithoutReadingTheMiddle() {
        val reads = CopyOnWriteArrayList<Int>()
        val sizes = listOf(18, 23, 21, 12)
        val source = CaptureParts(mapOf("pcap" to sizes.size), null, sizes.sum().toLong()) { _, index ->
            reads += index
            page(sizes.take(index).sum(), sizes[index])
        }
        ui.setContent {
            LunaTheme(mapOf("accent" to "TEAL")) {
                SheetFrame("Packet timeline", {}) { PacketTimeline(source, "192.0.2.1") }
            }
        }
        await(1)
        ui.onNodeWithContentDescription("Last page").performClick()
        await(63)
        assertEquals(listOf(0, 3), reads)
        ui.onNodeWithText("Page 4 of 4").assertIsDisplayed()
        ui.onNodeWithText("15.5 ms  ·  28 bytes").performClick()
        ui.onNodeWithText("Packet 63").assertIsDisplayed()
        ui.onNodeWithText("15500 µs").assertIsDisplayed()
        ui.onNode(hasContentDescription("Close") and
            hasAnyAncestor(dialogWithText("Packet 63"))).performClick()
        ui.onNodeWithText("Page 4 of 4").assertIsDisplayed()
        ui.onNodeWithContentDescription("Previous page").performClick()
        await(42)
        ui.onNodeWithText("Page 3 of 4").assertIsDisplayed()
        ui.preview("packet-pages", isDialog())
        ui.onNodeWithContentDescription("First page").performClick()
        await(1)
        ui.onNodeWithContentDescription("Next page").performClick()
        await(19)
        assertEquals(listOf(0, 3, 2, 0, 1), reads)
    }
}
