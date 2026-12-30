package com.lunanet.app

import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ServerQualityTest {
    @get:Rule val ui = createComposeRule()

    @Test fun comparisonUsesOnlyTheSelectedFolderAndUpdatesLive() {
        fun server(id: String, folder: String) = doc("id" to id, "kind" to "wg", "name" to id, "group" to folder)
        val cfg = initial().replace("connections", server("North", "Media"))
            .replace("connections", server("South", "Media")).replace("connections", server("East", "Other"))
        val profile = cfg.profiles.single().toggleLink("North", true).toggleLink("South", true).toggleLink("East", true)
        fun load(id: String, down: Long, busy: Long) = doc("ID" to id, "State" to "Handshake",
            "Load" to doc("Down" to down, "Up" to 10L, "Busy" to busy))
        val south = load("South", 15, 3)
        val east = load("East", 190, 10)
        val links = mutableStateOf(listOf(load("North", 65, 2), south, east))
        ui.setContent { LunaTheme { Surface { Page { ServerQualityList(cfg, profile, links.value) } } } }
        fun checkNorth(percent: String, amount: String) {
            ui.onNode(hasText("North") and hasText(percent, substring = true) and hasText(amount, substring = true))
                .performScrollTo().assertIsDisplayed()
        }
        checkNorth("25%", "75 B")
        ui.onNodeWithText("Show traffic for").performClick()
        ui.onNodeWithText("Media", substring = true).performClick()
        ui.onNodeWithText("East").assertDoesNotExist()
        checkNorth("75%", "75 B")
        ui.onNodeWithText("Compare").performClick()
        ui.onNodeWithText("Open or pending").performClick()
        checkNorth("40%", "2 open or pending")
        ui.runOnIdle { links.value = listOf(south, east, load("North", 65, 9)) }
        checkNorth("75%", "9 open or pending")
    }

    @Test fun selectedWireGuardServersShowTheirOwnMeasurementsUntilTheyExpire() {
        val cfg = initial()
            .replace("connections", doc("id" to "n", "kind" to "wg", "name" to "North"))
            .replace("connections", doc("id" to "s", "kind" to "wg", "name" to "South"))
            .replace("connections", doc("id" to "e", "kind" to "wg", "name" to "East"))
            .replace("connections", doc("id" to "t", "kind" to "tail", "name" to "Work"))
        val profile = cfg.profiles.single().toggleLink("n", true).toggleLink("s", true).toggleLink("t", true)
        fun link(id: String) = doc("ID" to id, "State" to "Handshake")
        val north = link("n").change("Quality" to doc("Attempts" to 4, "Successes" to 3,
            "LatencyMs" to 25, "JitterMs" to 8, "DownBps" to 131072))
        val south = link("s").change("Quality" to doc("Attempts" to 2, "Successes" to 0, "Streak" to 2))
        val links = mutableStateOf(listOf(south, link("e"), link("t"), north))
        ui.setContent { LunaTheme { Surface { Page { ServerQualityList(cfg, profile, links.value) } } } }
        ui.onNodeWithText("East").assertDoesNotExist()
        ui.onNodeWithText("Work").assertDoesNotExist()
        ui.onNode(hasText("South") and hasText("0/2 TCP connections", substring = true)).assertIsDisplayed()
        ui.onNode(hasText("North") and hasText("3/4 TCP connections", substring = true)).performClick()
        ui.onNodeWithText("8 ms").assertIsDisplayed()
        ui.onNodeWithText("128.0 KiB/s").assertIsDisplayed()
        ui.onNodeWithText("Upload").assertDoesNotExist()
        ui.preview("server-quality")

        ui.runOnIdle { links.value = listOf(link("n"), south) }
        ui.onNodeWithText("No recent samples").assertIsDisplayed()
        ui.onNodeWithText("128.0 KiB/s").assertDoesNotExist()
        ui.onNodeWithText("8 ms").assertDoesNotExist()
    }

    @Test fun dnsHistoryKeepsSelectionEvidenceWhenTheRequestingAppWasUnknown() {
        val choice = doc("pool" to "provider:Example", "reason" to "performance", "strategy" to "speed",
            "stick" to "app", "minutes" to 30, "unknownApp" to true, "quality" to doc("UpBps" to 524288))
        val event = doc("id" to "dns", "status" to "closed", "dns" to true, "route" to "n", "tunnel" to "North",
            "details" to doc("kind" to "wg", "serverChoice" to choice)).historyEntry()!!
        val saved = event.withoutCapture().metadata(forStorage = true).historyEntry()!!
        ui.setContent { LunaTheme { Surface { Page { RouteDetails(saved, Doc(saved.diagnostics)) } } } }
        ui.onNodeWithText("Routing and firewall").performClick()
        ui.onNodeWithText("Server selection").performClick()
        ui.onNodeWithText("Example").assertIsDisplayed()
        ui.onNodeWithText("High transfer speeds").assertIsDisplayed()
        ui.onNodeWithText("identify the app", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("512.0 KiB/s").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Avg. connect time").assertDoesNotExist()
    }
}
