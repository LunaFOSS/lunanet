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
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class HistoryDomainScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun reportOpensServicesAndEventsAndBackRestoresTheOriginalView() {
        val activity = ui.activity
        val app = activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        app.settings.value = initial().change("uiScale" to "1.2")
        val reader = app.installSample("Reader", android.R.drawable.ic_menu_agenda)
        val now = System.currentTimeMillis()
        val sample = HistoryEntry("sample", now, app = reader, domain = "app-measurement.com",
            visibility = "tls", status = "closed", up = 15, down = 100)
        val inferred = sample.copy(id = "inferred", domain = "api.app-measurement.com", visibility = "inferred")
        val unrelated = sample.copy(id = "other", domain = "reader.example")
        app.history.testState.value = HistoryState(ready = true, events = listOf(sample, inferred, unrelated),
            daily = listOf(HistoryEntry("total", now, app = reader, status = "total", count = 3)))
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.awaitText(unrelated.domain)
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.onNodeWithText("Ads & tracking by app").performClick()
        ui.awaitText("Ads & tracking")
        ui.awaitText("Reader")
        val includesInferred = hasContentDescription("Includes inferred names") and hasText("2 events", substring = true)
        ui.onNode(hasText("Reader") and includesInferred).assertIsDisplayed().performClick()
        ui.awaitText("Firebase")
        ui.preview("activity-tracker-services")
        ui.onNode(hasText("Firebase") and includesInferred).assertIsDisplayed().performClick()
        ui.awaitText(inferred.domain)
        ui.onNodeWithText(sample.domain).assertIsDisplayed()
        ui.onNodeWithText(unrelated.domain).assertDoesNotExist()
        fun back() = ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        back()
        ui.awaitText("Firebase")
        back()
        ui.awaitText("Reader")
        ui.onNode(hasText("Reader") and includesInferred).assertIsDisplayed()
        back()
        ui.awaitText(unrelated.domain)
        ui.onNodeWithContentDescription("Filters and sort").performClick()
        ui.onNodeWithText("Category").performScrollTo().performClick()
        ui.onNodeWithText("Mobile analytics").performScrollTo().performClick().assertIsSelected()
        ui.awaitText("2 events")
        ui.onNodeWithText("Group by").performScrollTo().performClick()
        ui.onNodeWithText("Company").performScrollTo().performClick()
        ui.awaitText("Google")
        ui.onNode(hasText("Google") and hasContentDescription("Includes inferred names")).assertIsDisplayed()
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithContentDescription("Filters and sort").performClick()
        ui.onNodeWithText("Category").assertDoesNotExist()
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.onNodeWithText("Activity settings").assertIsDisplayed()
        ui.onNodeWithText("Ads & tracking by app").assertDoesNotExist()
    }
}
