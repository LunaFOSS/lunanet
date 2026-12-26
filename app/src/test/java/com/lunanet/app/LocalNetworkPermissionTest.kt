package com.lunanet.app

import android.Manifest
import android.os.Build
import android.provider.Settings
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class LocalNetworkPermissionTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication
    private val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
    private val shortcut = "Allow local network access"

    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            runBlocking { withTimeout(10_000) { app.settings.filterNotNull().first() } }
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(app).denyPermissions(permission)
        }
    }).around(ui)

    // Robolectric 4.16 has no Android 17 image. Exercise the API gate and prompt
    // flow against simulated grants. The OS network enforcement needs a device.
    private fun simulateApi37(test: () -> Unit) {
        ui.awaitText("Import VPN file")
        val sdk = Build.VERSION.SDK_INT
        try {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 37)
            test()
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        }
    }

    private fun activateFirewall() {
        val config = requireNotNull(app.settings.value)
        val firewall = config.commitMode(config.profiles.single(), ModeChoice(NetMode.FIREWALL))
        ui.runOnIdle {
            app.settings.value = firewall
            app.phase.value = Phase.STARTING
        }
        ui.onNodeWithText("Starting…").assertExists()
        assertNull(shadowOf(ui.activity).lastRequestedPermission)
        ui.runOnIdle {
            app.appliedProfile.value = firewall.profiles.single()
            app.phase.value = Phase.ON
        }
        ui.onNodeWithText("Firewall is on").assertIsDisplayed()
    }

    @Test fun onlyAsksWhenRunningAndRecoversFromSettings() = simulateApi37 {
        ui.onNodeWithContentDescription("Choose mode").performClick()
        ui.onNodeWithText("Firewall only").performClick()
        ui.onNodeWithText("allow Nearby devices", substring = true).assertIsDisplayed()
        assertNull(shadowOf(ui.activity).lastRequestedPermission)
        activateFirewall()
        val request = requireNotNull(shadowOf(ui.activity).lastRequestedPermission)
        assertArrayEquals(arrayOf(permission), request.requestedPermissions)
        assertTrue(app.network().getBoolean("localAccessDenied"))
        ui.runOnIdle {
            assertTrue(ui.activity.activityResultRegistry.dispatchResult(request.requestCode, false))
        }
        ui.activityRule.scenario.recreate()
        ui.onNodeWithText(shortcut).assertIsDisplayed()
        assertNull(shadowOf(ui.activity).lastRequestedPermission)
        ui.preview("local-access")
        ui.onNodeWithText(shortcut).performClick()
        val intent = shadowOf(ui.activity).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:" + app.packageName, intent.dataString)
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(app).grantPermissions(permission)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.onNodeWithText(shortcut).assertDoesNotExist()
        assertFalse(app.network().getBoolean("localAccessDenied"))
        ui.onNodeWithText("Firewall is on").assertIsDisplayed()
    }

    @Test fun existingPermissionIsRespected() = simulateApi37 {
        shadowOf(app).grantPermissions(permission)
        activateFirewall()
        ui.onNodeWithText(shortcut).assertDoesNotExist()
        assertNull(shadowOf(ui.activity).lastRequestedPermission)
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(app).denyPermissions(permission)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.onNodeWithText(shortcut).assertIsDisplayed()
        assertNull(shadowOf(ui.activity).lastRequestedPermission)
    }

    @Test fun switchFromVpnAsksOnceAndGrantRemovesShortcutWithoutRestart() = simulateApi37 {
        val start = initial()
        val vpn = doc("id" to newId(), "name" to "Sample", "kind" to "wg")
        val config = start.change("connections" to org.json.JSONArray(listOf(vpn)))
        val usingVpn = config.commitMode(config.profiles.single(), ModeChoice(NetMode.VPN, vpn.id))
        ui.runOnIdle {
            app.settings.value = usingVpn
            app.appliedProfile.value = usingVpn.profiles.single()
            app.phase.value = Phase.ON
        }
        ui.onNodeWithContentDescription("Choose mode").performClick()
        ui.onNodeWithText("Firewall only").performClick()
        ui.onNodeWithText(shortcut).assertDoesNotExist()
        assertNull(shadowOf(ui.activity).lastRequestedPermission)
        val direct = usingVpn.commitMode(usingVpn.profiles.single(), ModeChoice(NetMode.FIREWALL))
        ui.runOnIdle {
            app.settings.value = direct
            app.appliedProfile.value = direct.profiles.single()
            app.environment.value = app.network()
        }
        ui.onNodeWithText("Firewall is on").assertExists()
        val request = requireNotNull(shadowOf(ui.activity).lastRequestedPermission)
        assertArrayEquals(arrayOf(permission), request.requestedPermissions)
        ui.runOnIdle {
            shadowOf(app).grantPermissions(permission)
            assertTrue(ui.activity.activityResultRegistry.dispatchResult(request.requestCode, true))
            app.environment.value = app.network()
        }
        ui.onNodeWithText(shortcut).assertDoesNotExist()
        ui.onNodeWithText("Firewall is on").assertIsDisplayed()
    }

    @Test fun olderAndroidDoesNotNeedThePermission() {
        activateFirewall()
        ui.onNodeWithText(shortcut).assertDoesNotExist()
        assertFalse(app.network().getBoolean("localAccessDenied"))
        assertNull(shadowOf(ui.activity).lastRequestedPermission)
    }
}
