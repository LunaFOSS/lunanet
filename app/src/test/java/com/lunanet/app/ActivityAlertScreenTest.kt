package com.lunanet.app

import android.Manifest
import android.app.NotificationManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ActivityAlertScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val view = SavedActivityView(newId(), "Mobile data watch", HistorySource.EVENTS,
        HistoryQuery(period = HistoryPeriod.HOUR, filters = setOf(HistoryFilter.MOBILE)))

    private fun start(saved: SavedActivityView): NetApplication {
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready && app.alerts.ready.value }
        app.settings.value = initial().withActivityView(saved)
        app.history.refreshAlerts()
        return app
    }

    @Test fun saveCustomUploadAlertAndFollowTheNotificationToItsSource() {
        val app = start(view)
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.awaitText("Saved views")
        ui.onNodeWithText("Saved views").performScrollTo().performClick()
        ui.awaitText(view.name)
        ui.onNodeWithContentDescription("Alerts for " + view.name).performClick()
        ui.onNodeWithText("Alert me about").performClick()
        ui.onNodeWithText("Data uploaded").performClick()
        ui.onNodeWithText("Data limit").performTextReplacement("0")
        ui.onNodeWithText("Save alert").assertIsNotEnabled()
        ui.onNodeWithText("Data limit").performTextReplacement("2")
        ui.onNodeWithText("Check each app separately").performClick()
        ui.onNodeWithText("Time between alerts").performClick()
        ui.onNodeWithText("Custom").performClick()
        ui.onNodeWithText("Minutes (0–10,080)").performTextReplacement("3")
        ui.preview("activity-alert-editor", dialogWithText("Activity alert"))
        ui.onNodeWithText("Save alert").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.activityViews().single().alert != null }
        assertEquals(ActivityAlert(AlertKind.UPLOAD, 2L * 1024 * 1024, true, 3),
            app.settings.value!!.activityViews().single().alert)
        val trigger = HistoryEntry("hit", System.currentTimeMillis(), ip = "192.0.2.2", app = "example.reader",
            network = "mobile", status = "closed", up = 3L * 1024 * 1024)
        app.history.recordEvent(trigger.metadata())
        val manager = app.getSystemService(NotificationManager::class.java)
        ui.waitUntil(10_000) { manager.activeNotifications.isNotEmpty() }
        val pending = manager.activeNotifications.single().notification.contentIntent
        ui.activityRule.scenario.onActivity {
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, shadowOf(pending).savedIntent)
        }
        ui.awaitText("Connection")
        ui.onNode(hasText(trigger.ip) and hasAnyAncestor(dialogWithText("Connection"))).assertIsDisplayed()
        ui.onNodeWithText("Saved views").assertDoesNotExist()
    }

    @Test fun fromDataUsageOpenAnAlertAndGoBackToItsList() {
        val app = start(view.copy(alert = ActivityAlert()))
        app.history.recordEvent(HistoryEntry("hit", System.currentTimeMillis(), ip = "192.0.2.5",
            app = "example.reader", network = "mobile", status = "closed").metadata())
        ui.waitUntil(10_000) { app.alerts.records.value.size == 1 }
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithContentDescription("Saved views").performClick()
        ui.onNodeWithText("Alert history").performClick()
        ui.awaitText("192.0.2.5", substring = true)
        ui.preview("activity-alert-history", isDialog() and hasAnyDescendant(hasText("192.0.2.5", substring = true)))
        ui.onNodeWithText("192.0.2.5", substring = true).performClick()
        ui.awaitText("Connection")
        val activity = ui.activity
        ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("192.0.2.5", substring = true).assertIsDisplayed()
        ui.onNodeWithContentDescription("Clear alert history").performClick()
        ui.onNodeWithText("Clear").performClick()
        ui.awaitText("No alerts yet", substring = true)
        assertEquals("hit", app.history.state.value.events.single().id)
    }
}
