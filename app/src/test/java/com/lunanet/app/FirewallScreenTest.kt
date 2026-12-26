package com.lunanet.app

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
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
internal class FirewallScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val pkg = "example.reader"
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    private fun prepare(): Doc {
        app.vault.useTestKey()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        ui.awaitText("Activity")
        app.installSample("Reader", android.R.drawable.ic_menu_agenda, pkg = pkg)
        val cfg = initial()
        val profile = cfg.profiles.single().withDefault("direct").withInteractive(doc("mode" to "ask"))
        app.settings.value = cfg.withProfile(profile)
        return doc("id" to "a".repeat(32), "profile" to profile.id, "app" to pkg, "domain" to "books.example",
            "ip" to "192.0.2.3", "port" to 443, "protocol" to "tcp", "network" to "wifi", "ssid" to "Lab",
            "route" to "direct", "provider" to "", "operator" to "Example Networks", "asn" to "64501",
            "expires" to System.currentTimeMillis() + 90_000)
    }

    @Test fun notificationOpensAnEditableScopedDecisionWithoutSavingOnBack() {
        val request = prepare()
        app.firewall.queue.value = FirewallQueue(listOf(request))
        val notices = FirewallNotices(app)
        notices.update(listOf(request))
        val notification = manager.activeNotifications.single().notification
        assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
        assertEquals(2, notification.actions.size)
        val intent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(request.id, intent.firewallToken())
        assertNull(intent.extras)
        assertFalse(intent.action.orEmpty().contains(pkg))
        assertNull(Intent(intent).setAction(intent.action + ".allow").firewallToken())
        ui.activityRule.scenario.onActivity {
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, intent)
        }
        ui.awaitText("Allow once")
        ui.onNodeWithText("Direct (no VPN)").assertExists()
        ui.preview("firewall-question", dialogWithText("Firewall request"))
        ui.onNodeWithText("Always allow").performScrollTo().performClick()
        ui.onNodeWithText("Exact website").assertIsOn()
        ui.onNodeWithText("IP address").assertIsOff()
        ui.onNodeWithText("Network operator").performScrollTo().performClick()
        ui.onNodeWithText("This Wi-Fi network").performScrollTo().performClick()
        ui.onNodeWithText("Allow and remember").performScrollTo()
        ui.onNodeWithText("books.example  ·  Example Networks").assertExists()
        ui.preview("firewall-review", dialogWithText("Review decision"))
        ui.onAllNodesWithContentDescription("Close").onLast().performClick()
        ui.awaitText("Allow once")
        assertTrue(app.settings.value!!.profiles.single().interactive.rows("grants").isEmpty())
        notices.update(emptyList())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun lockedNotificationsHideIdentitiesAndCannotGrantAccess() {
        val request = prepare()
        val notices = FirewallNotices(app)
        notices.update(listOf(request))
        app.settings.value = app.settings.value!!.change("lock" to true)
        notices.update(listOf(request))
        val notice = manager.activeNotifications.single().notification
        assertTrue(notice.actions.isNullOrEmpty())
        assertEquals("Firewall request", notice.extras.getString(Notification.EXTRA_TITLE))
        assertFalse(notice.extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("books.example"))
        assertEquals(request.id, shadowOf(notice.contentIntent).savedIntent.firewallToken())
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h720dp-notnight")
    fun profileTimeoutAndManualGrantHaveIndependentReviewAndSave() {
        prepare()
        ui.onAllNodesWithText("Rules").onFirst().performClick()
        ui.awaitText("Firewall")
        ui.onNodeWithText("Firewall").performClick()
        ui.awaitText("Learn an allowlist")
        ui.preview("firewall-page")
        ui.onNodeWithText("Default for Personal").performClick()
        ui.onNodeWithText("Wait for an answer").performScrollTo().performClick()
        ui.onNodeWithText("Custom").performClick()
        ui.onNodeWithText("Seconds (5–120)").performTextReplacement("3")
        ui.onNodeWithText("Save").assertIsNotEnabled()
        ui.onNodeWithText("Seconds (5–120)").performTextReplacement("45")
        ui.onNodeWithText("Save").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().interactive.optInt("timeout") == 45 }
        ui.awaitDialogsClosed()
        ui.onNodeWithText("Saved decisions").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Add decision").performClick()
        ui.onNodeWithText("Save decision").assertIsNotEnabled()
        ui.onNodeWithText("Exact website name").performTextInput("BOOKS.example.")
        ui.onNodeWithText("Save decision").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().interactive.rows("grants").isNotEmpty() }
        val policy = app.settings.value!!.profiles.single().interactive
        assertEquals(45, policy.optInt("timeout"))
        assertEquals("books.example", policy.rows("grants").single().text("domain"))
    }
}
