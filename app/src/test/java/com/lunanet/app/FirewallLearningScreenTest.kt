package com.lunanet.app

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class FirewallLearningScreenTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication

    @Test fun observeWithoutChangingPolicyThenApproveOnlyChosenDestinations() {
        app.vault.useTestKey()
        ui.waitUntil(10_000) { app.history.state.value.ready && app.settings.value != null }
        val reader = app.installSample("Reader", android.R.drawable.ic_menu_agenda, pkg = "example.reader")
        app.settings.value = initial()
        ui.setContent {
            val cfg by app.settings.collectAsState()
            LunaTheme { FirewallLearning(app, cfg!!.profiles.single()) {} }
        }
        ui.onNodeWithText("Choose an app").performClick()
        ui.awaitText("Reader")
        ui.onNodeWithText("Reader").performClick()
        ui.onNodeWithText("Observe from now").performClick()
        ui.onNodeWithText("Start observation").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().learningWindows().isNotEmpty() }
        val before = app.settings.value!!.profiles.single()
        assertFalse(before.has("interactive"))
        val window = before.learningWindows().single()
        assertEquals(7 * 86_400_000L, window.until - window.from)
        val entry = HistoryEntry("event", window.from, app = reader, visibility = "tls", status = "closed",
            domain = "books.example", ip = "192.0.2.4", up = 80)
        app.history.testState.value = HistoryState(ready = true, events = listOf(entry,
            entry.copy(id = "other", domain = "ads.example")))
        // Settings publish before the save callback and app label reach the UI.
        val review = hasContentDescription("Review Reader") and isEnabled() and hasClickAction()
        ui.waitUntil(10_000) { ui.onAllNodes(review).fetchSemanticsNodes().size == 1 }
        ui.onNode(review).performClick()
        ui.awaitText("books.example")
        ui.onNodeWithText("Review (0)").assertIsNotEnabled()
        ui.onNodeWithText("books.example").assertIsOff().performClick()
        ui.onNodeWithText("ads.example").assertIsOff()
        ui.onNodeWithText("Add").performClick()
        ui.onNodeWithText("Exact domain or IP address").performTextInput("192.0.2.10")
        ui.onNodeWithText("Add to selection").performClick()
        ui.preview("firewall-learning", dialogWithText("Choose destinations"))
        ui.onNodeWithText("Review (2)").performClick()
        ui.onNodeWithText("Other destinations").performClick()
        ui.onNodeWithText("Block").performClick()
        ui.onNodeWithText("Preview changes").assertExists()
        assertSame(before, app.settings.value!!.profiles.single())
        ui.onNodeWithText("Apply allowlist").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().learningWindows().isEmpty() }
        val saved = Doc(requireNotNull(app.vault.read("settings"))).profiles.single().interactive
        assertEquals("block", saved.rows("watches").single().text("mode"))
        assertEquals(setOf(LookupTarget("books.example", false), LookupTarget("192.0.2.10", true)),
            saved.exactDecisions(reader).keys)
    }
}
