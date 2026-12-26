package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w840dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class HistoryScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun liveFlowCanStartAnAppSpecificBlockRule() {
        val app = ui.activity.application as NetApplication
        app.phase.value = Phase.ON
        ui.waitUntil(10_000) { app.settings.value != null }
        val ip = "192.0.2.8"
        val pkg = "example.reader"
        app.history.recordEvent(doc(
            "id" to "flow", "time" to System.currentTimeMillis(), "status" to "active",
            "ip" to ip, "domain" to "reader.example", "visibility" to "inferred",
            "app" to pkg, "destPort" to 443, "protocol" to "tcp", "network" to "wifi",
        ))
        ui.awaitText("Activity")
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("reader.example")
        ui.onNode(hasText("reader.example") and hasText(pkg) and hasText("Active")).assertIsDisplayed().performClick()
        ui.onNodeWithText(ip).assertIsDisplayed()
        ui.onNodeWithText("Create a rule").performScrollTo().performClick()
        ui.onNodeWithText("Only this app").performScrollTo().performClick().assertIsOn()
        ui.onNodeWithText("Block IP").performScrollTo().performClick()
        ui.onNodeWithText("New rule").assertExists()
        ui.onNode(hasText("Block") and hasClickAction()).assertExists()
        ui.onNodeWithText("Enter package names").performScrollTo().performClick()
        ui.onNode(hasText(pkg) and hasSetTextAction()).assertExists()
        ui.onNodeWithText("IP addresses or ranges").assertTextContains(ip)
    }
}
