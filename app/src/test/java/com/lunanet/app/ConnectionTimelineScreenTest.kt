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
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConnectionTimelineScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun inspectAnotherAffectedAppThenReturnToTheFilteredTimeline() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val now = System.currentTimeMillis()
        val first = HistoryEntry("sample-a", now - 1_000, app = "example.reader", ip = "192.0.2.18", status = "failed")
        val next = first.copy(id = "sample-b", time = now, app = "example.player", ip = "192.0.2.19")
        app.history.recordEvent(first.metadata())
        app.history.recordEvent(next.metadata())
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(first.ip)
        ui.onNodeWithText(first.ip).performClick()
        ui.onNodeWithText("Related activity").performScrollTo().performClick()
        ui.onNodeWithText("Connection timeline").performScrollTo().performClick()
        ui.awaitText("2 failed or blocked in 2 apps", substring = true)
        ui.onNodeWithContentDescription("Timeline filters").performClick()
        ui.onNodeWithText("Show").performClick()
        ui.onNodeWithText("Failures and blocks").performClick()
        ui.onNodeWithText("Apply").performClick()
        ui.awaitText("Failures and blocks", substring = true)
        ui.onNode(hasText(next.ip) and hasAnyAncestor(dialogWithText("Timeline"))).performClick()
        ui.awaitText("Connection")
        ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText("Connection"))).performClick()
        ui.awaitText("Failures and blocks", substring = true)
        ui.onNode(hasText(next.ip) and hasAnyAncestor(dialogWithText("Timeline"))).assertIsDisplayed()
    }
}
