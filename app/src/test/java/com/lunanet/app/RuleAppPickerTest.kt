package com.lunanet.app

import androidx.activity.ComponentDialog
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RuleAppPickerTest {
    @get:Rule val ui = createComposeRule()
    private val original = listOf("?", "example.uninstalled", "example.mail")
    private var done: List<String>? = null
    private var cancelled = false

    private fun open() {
        val app = RuntimeEnvironment.getApplication() as NetApplication
        for ((pkg, name) in mapOf("example.mail" to "Mail", "example.maps" to "Maps",
            "example.media.music" to "Music", "example.media.books" to "Books")) {
            app.installSample(name, pkg = pkg)
        }
        ui.setContent {
            LunaTheme { RuleAppPicker(app, original, { cancelled = true }) { done = it } }
        }
        ui.awaitText("Mail")
    }

    @Test fun filteredBulkChangesRetainOtherSelectionsIncludingManualPackages() {
        open()
        ui.onNodeWithText("Search apps").performTextInput("EXAMPLE.MEDIA")
        ui.onNodeWithText("Select matches").performClick()
        ui.onNodeWithText("Music").assertIsOn()
        ui.onNodeWithText("Books").assertIsOn()
        ui.onNodeWithText("Selected (5)").assertExists()
        ui.onNodeWithText("Clear matches").performClick()
        ui.onNodeWithText("Selected (3)").assertExists()
        ui.onNodeWithText("Select matches").performClick()
        ui.onNodeWithContentDescription("Clear app search").performClick()
        ui.onNodeWithText("Selected (5)").performClick()
        ui.onNodeWithText("Maps").assertDoesNotExist()
        ui.onNodeWithText("Unknown apps").assertIsOn()
        ui.onNodeWithText("Music").performClick()
        ui.onNodeWithText("Music").assertDoesNotExist()
        assertNull(done)
        ui.onNodeWithText("Done").assertIsDisplayed().performClick()
        assertEquals(original + "example.media.books", done)
    }

    @Test fun backDiscardsTheEntireSelectionDraft() {
        open()
        ui.onNodeWithText("Select all").performClick()
        ui.onNodeWithText("Maps").assertIsOn()
        ui.onNodeWithText("Clear").performClick()
        ui.onNodeWithText("Selected (0)").assertIsDisplayed()
        ui.runOnIdle { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        assertTrue(cancelled)
        assertNull(done)
    }
}
