package com.lunanet.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.provider.Settings
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class NotificationPermissionTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication
    private val permission = Manifest.permission.POST_NOTIFICATIONS

    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val config = runBlocking { withTimeout(10_000) { app.settings.filterNotNull().first() } }
            app.settings.value = config.change("lock" to true)
            shadowOf(app).denyPermissions(permission)
        }
    }).around(ui)

    private fun openHome() {
        ui.onNodeWithText("Unlock").assertExists()
        assertNull(shadowOf(ui.activity).lastRequestedPermission)
        app.settings.value = requireNotNull(app.settings.value).change("lock" to false)
        ui.awaitText("Import VPN file")
    }

    @Test fun asksOnlyOnceAfterUnlockAndProvidesAShortcutIfDenied() {
        openHome()
        val request = requireNotNull(shadowOf(ui.activity).lastRequestedPermission)
        assertArrayEquals(arrayOf(permission), request.requestedPermissions)
        assertFalse(app.connectionNotificationsEnabled())
        ui.activityRule.scenario.recreate()
        ui.onNodeWithContentDescription("Choose mode").performClick()
        ui.onNodeWithText("Firewall only").performClick()
        ui.onNodeWithText("Start firewall").assertIsEnabled()
        assertNull(shadowOf(ui.activity).lastRequestedPermission)
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Connection notification").performScrollTo().performClick()
        val intent = shadowOf(ui.activity).nextStartedActivity
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(app.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }

    @Test fun alreadyAllowedSkipsPromptAndMutedChannelLinksToChannelSettings() {
        shadowOf(app).grantPermissions(permission)
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(true)
        openHome()
        assertNull(shadowOf(ui.activity).lastRequestedPermission)
        assertTrue(app.connectionNotificationsEnabled())
        manager.createNotificationChannel(NotificationChannel(CONNECTION_CHANNEL, "Connection", NotificationManager.IMPORTANCE_NONE))
        assertFalse(app.connectionNotificationsEnabled())
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Connection notification").performScrollTo().performClick()
        val intent = shadowOf(ui.activity).nextStartedActivity
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(CONNECTION_CHANNEL, intent.getStringExtra(Settings.EXTRA_CHANNEL_ID))
        assertEquals(app.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }
}
