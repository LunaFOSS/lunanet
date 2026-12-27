package com.lunanet.app

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class HexViewerTest {
    @get:Rule val ui = createComposeRule()

    private fun show(bytes: ByteArray, base: Long = 0) {
        ui.setContent {
            LunaTheme {
                Surface(Modifier.fillMaxSize()) {
                    Page {
                        Section("Packet bytes")
                        HexBytes(bytes, base)
                        Spacer(Modifier.height(900.dp))
                    }
                }
            }
        }
    }

    private fun layout(row: SemanticsNodeInteraction): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        row.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
        return results.single()
    }

    private fun bytePosition(row: SemanticsNodeInteraction, column: Int): Offset =
        layout(row).getBoundingBox(column).center

    private fun row(offset: Int) = ui.onNodeWithText(offset.toString(16).padStart(4, '0') + "  ", substring = true)

    private fun inlineColumns(base: Int = 0): Int {
        val line = layout(row(base))
        val hex = line.layoutInput.text.text.substringAfter("  ").substringBefore("  ")
        return hex.split(" ").size
    }

    @Test @Config(qualifiers = "en-rUS-w440dp-h960dp-night")
    fun inlineRowsFitAsManyWholeBytesAsPossibleIncludingTheLastAsciiCharacter() {
        show(ByteArray(1228) { it.toByte() })
        val first = row(0)
        val result = layout(first)
        assertFalse(result.didOverflowWidth)
        val gap = result.size.width - result.getLineRight(0)
        assertTrue("Unused width: $gap", gap < result.getBoundingBox(0).width * 4)
        val columns = inlineColumns()
        assertTrue(columns > 8)
        row(columns).assertIsDisplayed()
        ui.preview("hex-inline")
        val last = bytePosition(first, result.layoutInput.text.lastIndex)
        first.performTouchInput { click(last) }
        ui.onNodeWithText("0x${(columns - 1).toString(16)} · 1 byte").assertIsDisplayed()
    }

    @Test fun dragAcrossHexRowsAdjustTheEndAndCopyTheExactBytes() {
        val data = ByteArray(128) { it.toByte() }
        show(data)
        val columns = inlineColumns()
        fun drag(from: Int, to: Int) {
            val first = row(from - from % columns)
            val start = bytePosition(first, 6 + from % columns * 3)
            val end = bytePosition(first, 6 + to % columns * 3)
            first.performTouchInput {
                down(start)
                moveTo(end + Offset(0f, height.toFloat() * (to / columns - from / columns)))
                up()
            }
        }
        drag(17, 34)
        ui.onNodeWithText("0x11–0x22 · 18 bytes").assertIsDisplayed()
        drag(34, 42)
        ui.onNodeWithText("0x11–0x2a · 26 bytes").assertIsDisplayed()
        ui.preview("hex-selection")
        ui.onNodeWithContentDescription("Copy selection").performClick()
        ui.onNodeWithText("Hex").performClick()
        ui.awaitDialogsClosed()
        val clipboard = InstrumentationRegistry.getInstrumentation().targetContext
            .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = requireNotNull(clipboard.primaryClip)
        assertEquals((17..42).joinToString(" ") { it.toString(16) }, clip.getItemAt(0).text.toString())
        assertFalse(clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
    }

    @Test fun textAndHexSearchJumpBetweenMatchesAndAbsoluteOffsetOpensTheRightRow() {
        val data = ByteArray(8000) { 0x20 }
        "Sunday".encodeToByteArray().copyInto(data, 6)
        "Sunday".encodeToByteArray().copyInto(data, 6006)
        show(data, base = 65536L)
        val columns = inlineColumns(65536)
        ui.onNodeWithContentDescription("Find on this page").performClick()
        ui.onNodeWithText("Text on this page").performTextInput("Sunday")
        ui.awaitText("2 matches")
        ui.onNodeWithText("0x10006–0x1000b · 6 bytes").assertExists()
        ui.onNodeWithContentDescription("Next match").performClick()
        ui.onNodeWithText("0x11776–0x1177b · 6 bytes").assertExists()
        row(65536 + 6006 - 6006 % columns).assertIsDisplayed()
        ui.preview("hex-find")
        ui.onNodeWithText("Hex").performClick()
        ui.onNodeWithText("Hex on this page").performTextReplacement("53 75 6e 64 61 79")
        ui.awaitText("2 matches")
        ui.onNodeWithContentDescription("Find on this page").performClick()
        ui.onNodeWithContentDescription("Go to offset or select range").performClick()
        ui.onNodeWithText("First offset").performTextInput("65535")
        ui.onNodeWithText("Go to byte").assertIsNotEnabled()
        ui.onNodeWithText("First offset").performTextReplacement("0x10010")
        ui.onNodeWithText("Last offset (optional)").performTextInput("65567")
        ui.onNodeWithText("Select range").performClick()
        ui.onNodeWithText("0x10010–0x1001f · 16 bytes").assertIsDisplayed()
        row(65536 + 16 - 16 % columns).assertIsDisplayed()
        ui.onNodeWithContentDescription("Expand bytes").performClick()
        ui.onNodeWithText("Raw bytes").assertIsDisplayed()
        ui.preview("hex-expanded", dialogWithText("Raw bytes"))
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithContentDescription("Clear selection").performClick()
        ui.onNodeWithContentDescription("Copy bytes").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h568dp-night")
    fun tapOnAsciiSelectsTheCorrespondingByteAndAnOffsetSelectsTheRow() {
        show("0123456789abcdefghijklmnopqrstuvwxyz".encodeToByteArray())
        val first = ui.onNodeWithText("0000  30 31", substring = true)
        val columns = inlineColumns()
        val ascii = bytePosition(first, layout(first).layoutInput.text.length - columns + 3)
        first.performTouchInput {
            down(ascii)
            moveTo(ascii + Offset(0f, height * 2f))
            up()
        }
        ui.onNodeWithText("0x3–0x${(3 + 2 * columns).toString(16)} · ${2 * columns + 1} bytes").assertIsDisplayed()
        ui.onNodeWithContentDescription("Clear selection").performClick()
        first.performTouchInput { click(ascii) }
        ui.onNodeWithText("0x3 · 1 byte").assertIsDisplayed()
        val label = bytePosition(first, 1)
        first.performTouchInput { click(label) }
        ui.onNodeWithText("0x0–0x${(columns - 1).toString(16)} · $columns bytes").assertIsDisplayed()
        ui.preview("hex-small")
    }

    @Test fun swipeOnOffsetsScrollsOnlyTheGridWithoutSelecting() {
        show(ByteArray(4096) { it.toByte() })
        val page = ui.onNodeWithText("Packet bytes")
        val top = page.fetchSemanticsNode().boundsInRoot.top
        val row = row(16 * inlineColumns())
        val offset = bytePosition(row, 1)
        row.performTouchInput { swipe(offset, offset - Offset(0f, height * 10f), durationMillis = 210) }
        ui.onNodeWithText("0000  00 01", substring = true).assertDoesNotExist()
        ui.onNodeWithContentDescription("Copy bytes").assertIsDisplayed()
        assertEquals(top, page.fetchSemanticsNode().boundsInRoot.top, .1f)
    }

    @Test @Config(qualifiers = "en-rUS-w960dp-h480dp-land")
    fun expandedBytesUseTheWideWindowWithLargerTextAndAccurateSelection() {
        show(ByteArray(1024) { it.toByte() })
        val row = hasText("0000  00 01", substring = true)
        val compact = ui.onNode(row)
        val width = compact.fetchSemanticsNode().boundsInRoot.width
        val start = bytePosition(compact, 6)
        ui.onNodeWithContentDescription("Expand bytes").performClick()
        val expanded = ui.onNode(row and hasAnyAncestor(isDialog()))
        val bigger = bytePosition(expanded, 6)
        assertTrue(bigger.x > start.x)
        assertTrue(expanded.fetchSemanticsNode().boundsInRoot.width > width)
        val end = bytePosition(expanded, 12)
        expanded.performTouchInput {
            down(bigger)
            moveTo(end)
            up()
        }
        ui.onNode(hasText("0x0–0x2 · 3 bytes") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("0x0–0x2 · 3 bytes").assertIsDisplayed()
    }

    @Test fun selectionSurvivesDraggingPastTheFirstScreenOfRows() {
        show(ByteArray(2048) { it.toByte() })
        val offset = 2 * inlineColumns()
        val first = row(offset)
        val start = bytePosition(first, 6)
        val outer = ui.onNodeWithText("Packet bytes")
        val top = outer.fetchSemanticsNode().boundsInRoot.top
        ui.mainClock.autoAdvance = false
        first.performTouchInput { down(start) }
        first.performTouchInput { moveTo(start + Offset(0f, height * 26f)) }
        ui.mainClock.advanceTimeByFrame()
        ui.waitForIdle()
        ui.mainClock.advanceTimeBy(1100)
        outer.performTouchInput { up() }
        ui.mainClock.autoAdvance = true
        ui.waitForIdle()
        assertEquals(top, outer.fetchSemanticsNode().boundsInRoot.top, .1f)
        ui.onNodeWithText("0x${offset.toString(16)}–0x", substring = true).assertIsDisplayed()
        first.assertDoesNotExist()
    }
}
