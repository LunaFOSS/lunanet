package com.lunanet.app

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class CapturePagerTest {
    @get:Rule val ui = createComposeRule()

    private fun capture(chunks: Int): CaptureParts {
        val tail = CapturedBytes.read(doc("sentPreview" to "U3luYw==", "receivedPreview" to "RG9uZQ=="))
        return CaptureParts(mapOf("received" to chunks), tail) { _, index ->
            ByteArray(STREAM_CHUNK_BYTES) { (it + index).toByte() }
        }
    }

    @Test fun directionPageAndOffsetSurviveLiveUpdatesAndReturningFromAnotherScreen() {
        val visit = SheetVisit()
        val visible = mutableStateOf(true)
        val snapshot = mutableStateOf(capture(9))
        ui.setContent {
            LunaTheme(mapOf("accent" to "TEAL")) {
                if (visible.value) CompositionLocalProvider(LocalSaveableStateRegistry provides visit.registry) {
                    Surface {
                        Page {
                            Section("Connection")
                            Disclosure("Request and response data", initiallyOpen = true) {
                                val data = snapshot.value
                                ByteView(data, 4, data.streamSize("received"), "tcp")
                            }
                        }
                    }
                }
            }
        }
        ui.awaitText("Sync", substring = true)
        ui.onNodeWithContentDescription("Next page").assertDoesNotExist()
        ui.onNodeWithText("Received").performClick()
        ui.onNodeWithContentDescription("Previous page").assertIsNotEnabled()
        ui.onNodeWithContentDescription("Last page").performClick()
        ui.awaitText("Done", substring = true)
        ui.onNodeWithContentDescription("Next page").assertIsNotEnabled()
        ui.onNodeWithText("Bytes 1,179,649–1,179,652 of 1,179,652").assertIsDisplayed()
        ui.onNodeWithContentDescription("Previous page").performClick()
        ui.awaitText("100000  08 09", substring = true)
        ui.runOnIdle { snapshot.value = capture(10) }
        ui.onNodeWithText("Page 9 of 11").assertIsDisplayed()
        ui.onNodeWithText("Sent").performClick()
        ui.awaitText("Sync", substring = true)
        ui.onNodeWithText("Received").performClick()
        ui.awaitText("100000  08 09", substring = true)

        ui.runOnIdle { visit.leave(); visible.value = false }
        ui.runOnIdle { visible.value = true }
        ui.awaitText("100000  08 09", substring = true)
        ui.onNodeWithText("Page 9 of 11").assertIsDisplayed()
        ui.preview("capture-pages")
        ui.onNodeWithContentDescription("First page").performClick()
        ui.awaitText("0000  00 01", substring = true)
        ui.onNodeWithContentDescription("Next page").performClick()
        ui.awaitText("20000  01 02", substring = true)
    }
}
