package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OldDestinationsTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication
    private val selected = newId()
    private val requests = CopyOnWriteArrayList<String>()
    private val question = "Forget this destination?"

    private fun open(count: Int, reply: (String, Doc) -> Doc) {
        val home = doc("id" to newId(), "kind" to "tail", "name" to "Tailscale")
        val work = home.change("id" to selected)
        val cfg = initial().replace("connections", work).replace("connections", home)
        val p = cfg.profiles.single().toggleLink(home.id, true).toggleLink(work.id, true)
        fun running(id: String, old: Int) = doc("ID" to id, "Remembered" to old,
            "State" to "Running", "Tail" to doc("State" to "Running"))
        app.phase.value = Phase.ON
        app.links.value = listOf(running(home.id, 0), running(work.id, count))
        ui.setContent {
            LunaTheme(mapOf("accent" to "TEAL")) {
                TailRuleSheet(app, cfg, p, {}, doc()) { op, args ->
                    requests.add(op)
                    assertEquals(selected, args.text("id"))
                    reply(op, args)
                }
            }
        }
        assertTrue(requests.isEmpty())
        ui.onNodeWithText("Review old destinations").performClick()
    }

    private fun confirm() {
        ui.onNode(hasText("Forget") and hasAnyAncestor(dialogWithText(question))).performClick()
    }

    @Test fun onlyTheConfirmedEntryIsForgottenAndTheListUpdatesInPlace() {
        val old = doc("Kind" to "suffix", "Value" to "previous.ts.net")
        val address = doc("Kind" to "address", "Value" to "192.0.2.0/24")
        open(2) { op, args ->
            if (op == "remembered") doc("items" to JSONArray(listOf(old, address))) else {
                assertEquals("forgetDestination", op)
                assertEquals("suffix", args.text("record"))
                assertEquals("previous.ts.net", args.text("text"))
                doc("items" to JSONArray(listOf(address)))
            }
        }
        ui.awaitText("previous.ts.net")
        ui.onAllNodesWithText("Forget").onFirst().performClick()
        ui.onNodeWithText("Another network or your default connection", substring = true).assertExists()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("remembered"), requests)
        ui.onAllNodesWithText("Forget").onFirst().performClick()
        confirm()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("previous.ts.net").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithText("192.0.2.0/24").assertIsDisplayed()
        assertEquals(listOf("remembered", "forgetDestination"), requests)
    }

    @Test fun staleConfirmationNeverRetriesAWriteAndDisconnectHidesTheList() {
        val names = (1..50).map { doc("Kind" to "name", "Value" to "device-$it") }
        open(names.size) { op, args ->
            if (op == "remembered") doc("items" to JSONArray(names)) else {
                assertEquals("device-50", args.text("text"))
                throw InvalidSettings("Device list changed")
            }
        }
        ui.awaitText("Search destinations")
        val list = ui.onNode(hasScrollToIndexAction() and hasAnyAncestor(dialogWithText("Old destinations")))
        list.performScrollToNode(hasText("device-50"))
        ui.onNodeWithText("device-50").assertIsDisplayed()
        list.performScrollToIndex(0)
        ui.onNodeWithText("Search destinations").performTextInput("device-50")
        ui.onNodeWithText("Forget").performClick()
        confirm()
        ui.awaitText("Couldn’t forget this destination.", substring = true)
        ui.onNodeWithText("Forget").assertDoesNotExist()
        ui.onNodeWithContentDescription("Refresh old destinations").performClick()
        ui.awaitText("Forget")
        ui.onNodeWithText("Forget").performClick()
        ui.runOnIdle { app.links.value = emptyList() }
        ui.awaitText("This network is no longer connected.")
        ui.onNodeWithText(question).assertDoesNotExist()
        ui.onNodeWithText("device-50").assertDoesNotExist()
        assertEquals(listOf("remembered", "forgetDestination", "remembered"), requests)
    }
}
