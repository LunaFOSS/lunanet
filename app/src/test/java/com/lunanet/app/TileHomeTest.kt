package com.lunanet.app

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.service.quicksettings.TileService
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
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TileHomeTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    private fun longPress() = Intent(TileService.ACTION_QS_TILE_PREFERENCES)
        .setPackage(app.packageName)
        .putExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName(app, NetTileService::class.java))

    private fun deliver(intent: Intent) {
        val activity = ui.activity
        ui.runOnUiThread { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, intent) }
        ui.waitForIdle()
    }

    @Test fun androidCanResolveTheTileLongPressToTheLauncher() {
        val match = app.packageManager.resolveActivity(longPress(), PackageManager.MATCH_DEFAULT_ONLY)
        val target = requireNotNull(match?.activityInfo)
        assertEquals(MainActivity::class.java.name, target.name)
        assertTrue(target.exported)
    }

    @Test fun longPressClosesOpenSheetsAndReturnsHomeWithoutTogglingTheService() {
        ui.awaitText("Activity")
        val cfg = initial()
        val active = cfg.commitMode(cfg.profiles.single(), ModeChoice(NetMode.FIREWALL))
        app.settings.value = active
        app.appliedProfile.value = active.profiles.single()
        app.environment.value = doc("network" to "mobile")
        app.phase.value = Phase.ON
        ui.onNodeWithText("Activity").performClick()
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Appearance").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Custom accent").performClick()

        deliver(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
        ui.onNodeWithText("Hex").assertIsDisplayed()
        deliver(longPress())
        ui.awaitDialogsClosed()
        ui.onNodeWithText("Home").assertIsSelected()
        ui.onNodeWithText("Firewall is on").assertIsDisplayed()
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Data usage").assertIsSelected()

        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Your rules").assertIsDisplayed()
        deliver(longPress())
        ui.onNodeWithText("Home").assertIsSelected()
        assertEquals(Phase.ON, app.phase.value)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun longPressDismissesTheHomePickerWithoutApplyingAChange() {
        ui.awaitText("Activity")
        val cfg = initial()
        app.settings.value = cfg.commitMode(cfg.profiles.single(), ModeChoice(NetMode.FIREWALL))
        ui.awaitText("Start firewall")
        ui.onNodeWithContentDescription("Choose mode").performClick()
        ui.onNodeWithText("VPN + Tailscale").assertIsDisplayed()
        deliver(longPress())
        ui.onNodeWithText("Home").assertIsSelected()
        ui.onNodeWithText("VPN + Tailscale").assertDoesNotExist()
        assertEquals(Phase.OFF, app.phase.value)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun longPressClosesTheFirewallInboxWithoutAnsweringTheRequest() {
        ui.awaitText("Activity")
        val profile = requireNotNull(app.settings.value).profiles.single()
        val request = doc("id" to "a".repeat(32), "profile" to profile.id, "app" to "example.player",
            "ip" to "192.0.2.1", "protocol" to "tcp", "port" to 443, "expires" to System.currentTimeMillis() + 90_000)
        app.firewall.queue.value = FirewallQueue(listOf(request))
        ui.onNodeWithContentDescription("Firewall requests (1)").performClick()
        ui.awaitText("Firewall requests")

        deliver(longPress())
        ui.awaitDialogsClosed()
        ui.onNodeWithText("Home").assertIsSelected()
        ui.onNodeWithContentDescription("Firewall requests (1)").assertExists()
    }

    @Test fun longPressKeepsALockedAppLockedAndAnIdleServiceOff() {
        ui.awaitText("Activity")
        app.settings.value = requireNotNull(app.settings.value).change("lock" to true)
        ui.awaitText("Unlock")
        deliver(longPress())
        ui.onNodeWithText("Unlock").assertIsDisplayed()
        ui.onNodeWithText("Home").assertDoesNotExist()
        assertEquals(Phase.OFF, app.phase.value)
        assertNull(shadowOf(app).nextStartedService)
    }
}
