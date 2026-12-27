package com.lunanet.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w920dp-h400dp-land-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class LandscapeTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun tab(name: String) = ui.onNode(hasText(name) and hasClickAction())
    private fun node(name: String) = ui.onNodeWithText(name)
    private fun beside(first: String, second: String) {
        val left = node(first).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val right = node(second).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("$first $left beside $second $right", left.right < right.left &&
            left.center.x < 460 && right.center.x > 460)
    }

    @Test fun sideNavigationAndPagesUseTheLandscapeWindow() {
        ui.awaitText("Luna Net is off")
        val first = tab("Home").assertIsSelected().fetchSemanticsNode().boundsInRoot
        val last = tab("Tools").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(first.bottom <= last.top && first.right <= 100f && last.right <= 100f)
        ui.preview("landscape-home")
        beside("Luna Net is off", "Mode")
        ui.onNodeWithContentDescription("Choose mode").performClick()
        node("Firewall only").performScrollTo().performClick()
        node("Start firewall").assertIsDisplayed()
        tab("Network").performClick()
        ui.preview("landscape-network")
        beside("Default connection", "Import VPN file")
        node("Add Tailscale").performClick()
        node("Network name in Luna Net").assertExists()
        ui.onNodeWithContentDescription("Close").performClick()
        tab("Rules").performClick()
        ui.preview("landscape-rules")
        node("Add rule").performClick()
        node("Block a website").performScrollTo().performClick()
        beside("Rule name (optional)", "Conditions")
        ui.preview("landscape-rule-editor", isDialog())
        ui.onNodeWithContentDescription("Close").performClick()
        tab("Activity").performClick()
        ui.awaitText("History")
        ui.preview("landscape-activity")
        val usage = tab("Data usage").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val library = node("Bookmarks").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(usage.right <= library.left && library.right > 890f)
        tab("Tools").performClick()
        beside("Test a rule", "Current network")
        ui.preview("landscape-tools")
        node("Offline databases").performScrollTo().performClick()
        ui.awaitText("Choose regions")
        beside("IP details", "Tracker details")
        ui.preview("landscape-databases", isDialog())
        node("Choose regions").performScrollTo().performClick()
        beside("1 of 9 selected", countryLabel("US"))
        ui.preview("landscape-regions", dialogWithText("Tracker Radar regions"))
        node(countryLabel("GB")).performScrollTo().performClick()
        node("2 of 9 selected").assertIsDisplayed()
        ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText("Tracker Radar regions"))).performClick()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithContentDescription("Settings").performClick()
        beside("Profiles and automation", "Permissions and app lock")
        ui.preview("landscape-settings")
        node("Activity settings").performClick()
        beside("Save new activity", "Automatic cleanup")
        ui.preview("landscape-cleanup", isDialog())
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithContentDescription("Close settings").performClick()
        tab("Tools").assertIsSelected()
    }

    @Test fun canSearchRulesAndOpenFiltersWithResultsStillVisible() {
        ui.awaitText("Luna Net is off")
        val app = ui.activity.application as NetApplication
        val cfg = initial()
        val rules = listOf("Mail", "Browser", "Music").map { newRule().change("name" to it, "domains" to "example.test") }
        app.settings.value = cfg.withProfile(cfg.profiles.single().change("rules" to JSONArray(rules)))
        tab("Rules").performClick()
        ui.onNodeWithContentDescription("Search rules").performClick()
        node("Search rules").performTextInput("Mail")
        ui.onNodeWithContentDescription("Filter rules").performClick()
        node("Mail").assertIsDisplayed()
        node("Music").assertDoesNotExist()
        beside("Add rule", "Search rules")
        ui.preview("landscape-filter-rules")
    }

    @Test @Config(qualifiers = "en-rUS-w660dp-h320dp-land")
    fun smallWindowAndLargeInterfaceKeepAllTabsAndControlsReachable() {
        ui.awaitText("Luna Net is off")
        val app = ui.activity.application as NetApplication
        app.settings.value = initial().change("uiScale" to "1.35")
        ui.waitForIdle()
        tab("Tools").assertIsDisplayed().performClick()
        tab("Home").assertIsDisplayed()
        node("Offline databases").performScrollTo().assertIsDisplayed()
        ui.preview("landscape-small")
        tab("Home").performScrollTo().performClick()
        node("Luna Net is off").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("Choose mode").performScrollTo().performClick()
        node("VPN + Tailscale").performScrollTo().performClick()
        node("Import VPN file").performScrollTo().assertIsDisplayed()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w920dp-h400dp-land")
internal class LandscapeReflowTest {
    @get:Rule val ui = createComposeRule()

    @Test fun changingWindowShapeKeepsTheEditorOpenAndItsTextIntact() {
        var portrait by mutableStateOf(true)
        ui.setContent {
            val window = LocalWindowInfo.current
            val size = if (portrait) IntSize(400, 920) else IntSize(920, 400)
            val resized = object : WindowInfo by window { override val containerSize = size }
            CompositionLocalProvider(LocalWindowInfo provides resized) {
                Box(Modifier.width(size.width.dp)) {
                    Page {
                        PageColumns(first = { Caption("Summary") }, second = {
                            Disclosure("Options") {
                                var draft by remember { mutableStateOf("") }
                                Field("Draft", draft) { draft = it }
                            }
                        })
                    }
                }
            }
        }
        ui.onNodeWithText("Options").performClick()
        ui.onNodeWithText("Draft").performTextInput("Unsaved text")
        for (narrow in listOf(false, true)) {
            ui.runOnIdle { portrait = narrow }
            val editor = ui.onNodeWithText("Unsaved text").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(if (narrow) editor.right <= 400 else editor.left > 460)
        }
    }
}
