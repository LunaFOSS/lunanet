package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h820dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class CaptureComparisonScreenTest {
    @get:Rule val ui = createComposeRule()
    @get:Rule val folder = TemporaryFolder()

    @Test fun inspectNewDestinationInRightFileThenSwapTheComparison() {
        val first = StreamFixture.segment(100, flags = 2)
        val extra = first.copyOf().apply { this[19] = 18 }
        val address = "192.0.2.18"
        fun open(name: String, vararg packets: ByteArray) = runBlocking {
            OfflineCapture.read(name, StreamFixture.page(0, *packets).inputStream(), folder.root)
        }
        open("First.pcap", first).use { before ->
            open("Second.pcap", first, extra).use { after ->
                var selected: Pair<OfflineCapture, OfflineFlow>? = null
                ui.setContent {
                    LunaTheme(mapOf("theme" to "DARK")) {
                        CaptureComparison(before, after, { file, flow -> selected = file to flow }) {}
                    }
                }
                ui.awaitText("Only after · 1")
                ui.awaitText(address)
                ui.preview("capture-comparison", dialogWithText("Compare captures"))
                ui.onNodeWithText("Only after · 1").performClick()
                ui.waitUntil(10_000) { ui.onAllNodesWithText(StreamFixture.peer).fetchSemanticsNodes().isEmpty() }
                ui.awaitText(address)
                ui.onNodeWithText(address).performScrollTo().performClick()
                ui.awaitText("After · 1")
                val details = hasAnyAncestor(dialogWithText("After · 1"))
                val sourceRow = details and hasText(address) and hasClickAction()
                ui.waitUntil(10_000) { ui.onAllNodes(sourceRow).fetchSemanticsNodes().isNotEmpty() }
                ui.onNode(sourceRow).performScrollTo().performClick()
                assertSame(after, selected?.first)
                assertSame(after.flows.last(), selected?.second)
                ui.onNode(details and hasContentDescription("Close")).performClick()
                ui.onNodeWithText(StreamFixture.peer).assertDoesNotExist()
                ui.onNodeWithContentDescription("Swap captures").performClick()
                ui.awaitText("Only before · 1")
                ui.awaitText("No matching groups")
                ui.onNodeWithText("Only before · 1").performClick()
                ui.awaitText(address)
            }
        }
    }
}
