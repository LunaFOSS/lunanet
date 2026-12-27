package com.lunanet.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.net.Uri
import android.service.quicksettings.TileService
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AppLockTimeoutTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val scenario get() = ui.activityRule.scenario

    private fun securePhone() {
        ui.awaitText("Import VPN file")
        shadowOf(ui.activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
    }

    private fun openTimeout() {
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Permissions and app lock").performScrollTo().performClick()
        ui.onNodeWithText("App lock timeout").performScrollTo().performClick()
    }

    private fun openCustom() {
        ui.onNode(hasScrollToIndexAction() and hasAnyAncestor(dialogWithText("30 seconds")))
            .performScrollToNode(hasText("Custom…"))
        ui.onNodeWithText("Custom…").performClick()
    }

    @Test fun choosePresetAndSaveCustomDurationOnThisDevice() {
        securePhone()
        val application = app
        application.vault.useTestKey()
        openTimeout()
        ui.onNode(hasText("Immediately") and hasAnyAncestor(dialogWithText("30 seconds"))).assertIsDisplayed()
        ui.preview("lock-timeout", dialogWithText("30 seconds"))
        ui.onNodeWithText("30 seconds").performClick()
        ui.waitUntil(10_000) { application.settings.value?.lockTimeoutSeconds == 30 }
        ui.onNodeWithText("App lock timeout").performScrollTo().performClick()
        openCustom()
        ui.onNodeWithText("Hours").performTextReplacement("1")
        ui.onNodeWithText("Minutes").performTextReplacement("60")
        ui.onNodeWithText("Save").assertIsNotEnabled()
        ui.onNodeWithText("Minutes").performTextReplacement("2")
        ui.onNodeWithText("Seconds").performTextReplacement("3")
        ui.preview("lock-custom", dialogWithText("Custom timeout"))
        ui.onNodeWithText("Save").performClick()
        ui.awaitText("1 h 2 min 3 s")
        assertEquals(3723, Doc(requireNotNull(application.vault.read("settings"))).lockTimeoutSeconds)
        ui.onNodeWithText("Require screen lock").assertIsOff()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night")
    fun customTimeoutCanBeCancelledAtLargeScaleWithoutChangingTheSetting() {
        securePhone()
        app.settings.value = initial().change("uiScale" to "1.2", "lockTimeoutSeconds" to 62)
        openTimeout()
        openCustom()
        ui.onNodeWithText("Hours").performScrollTo().performTextReplacement("9999999999")
        ui.onNodeWithText("Save").assertIsNotEnabled()
        ui.onNodeWithText("Seconds").performScrollTo().assertIsDisplayed()
        ui.preview("lock-custom-small", dialogWithText("Custom timeout"))
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithText("1 min 2 s").performScrollTo().assertIsDisplayed()
    }

    private fun unlock(result: Int = Activity.RESULT_OK) {
        ui.awaitText("Unlock")
        ui.onNodeWithText("Luna Net is locked").assertIsDisplayed()
        ui.onNodeWithText("Unlock").performClick()
        val activity = ui.activity
        ui.runOnIdle {
            val request = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, result, null))
        }
    }

    private fun returnAfter(seconds: Long) {
        scenario.moveToState(Lifecycle.State.CREATED)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))
        scenario.moveToState(Lifecycle.State.RESUMED)
    }

    @Test fun appSwitchKeepsNestedSettingsAndBackOrderEvenAfterUnlock() {
        securePhone()
        app.settings.value = initial().change("lock" to true, "lockTimeoutSeconds" to 30)
        unlock()
        ui.awaitText("Rules")
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Lists & groups").performClick()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Appearance").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Custom accent").performClick()
        ui.onNodeWithText("Hex").performTextReplacement("#234567")
        returnAfter(4)
        ui.onNodeWithText("Hex").assertTextContains("#234567")

        returnAfter(31)
        ui.onNodeWithText("Unlock").assertIsDisplayed()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.runOnIdle { assertFalse(ui.activity.onBackPressedDispatcher.hasEnabledCallbacks()) }
        unlock(Activity.RESULT_CANCELED)
        scenario.recreate()
        ui.onNodeWithText("Unlock").assertIsDisplayed()
        ui.onNode(isDialog()).assertDoesNotExist()
        unlock()
        ui.awaitText("Hex")
        ui.onNodeWithText("Hex").assertTextContains("#234567")
        fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        back()
        ui.onNodeWithText("Accent color").assertIsDisplayed()
        back()
        ui.onNodeWithContentDescription("Close settings").assertIsDisplayed()
        back()
        ui.onNodeWithText("Lists & groups").assertIsSelected()
        back()
        ui.onNodeWithText("Your rules").assertIsSelected()
    }

    @Test fun recentsResumesTheRuleDraftButAnExplicitTileRequestReplacesItAfterUnlock() {
        securePhone()
        app.settings.value = initial().change("lock" to true, "lockTimeoutSeconds" to 30)
        unlock()
        ui.awaitText("Rules")
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Add rule").performClick()
        ui.onNodeWithText("Block a website").performScrollTo().performClick()
        ui.onNodeWithText("Website names").performTextInput("testing.example")
        val save = ui.onNodeWithText("Save rule")
        val top = save.performScrollTo().fetchSemanticsNode().boundsInRoot.top
        fun deliver(flags: Int) = scenario.onActivity {
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it,
                Intent(TileService.ACTION_QS_TILE_PREFERENCES).addFlags(flags))
        }
        returnAfter(31)
        deliver(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        ui.onNodeWithText("testing.example").assertDoesNotExist()
        unlock()
        ui.awaitText("testing.example")
        assertEquals(top, save.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        returnAfter(31)
        deliver(0)
        ui.onNodeWithText("Home").assertDoesNotExist()
        unlock()
        ui.awaitText("Home")
        ui.onNodeWithText("Home").assertIsSelected()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Your rules").assertIsSelected()
        ui.onNode(isDialog()).assertDoesNotExist()
    }

    @Test fun browserReturnWithinTimeoutKeepsTheLookupAndItsPosition() {
        securePhone()
        app.settings.value = initial().change("lock" to true, "lockTimeoutSeconds" to 60)
        unlock()
        ui.awaitText("Tools")
        scenario.onActivity {
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, Intent(TileService.ACTION_QS_TILE_PREFERENCES))
        }
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Domain & IP lookup").performClick()
        ui.onNodeWithText("Domain or IP address").performTextInput("sub.google-analytics.com")
        ui.awaitText("Netify")
        val link = ui.onNodeWithText("Netify")
        val top = link.performScrollTo().fetchSemanticsNode().boundsInRoot.top
        for (recreate in listOf(false, true)) {
            link.performClick()
            assertEquals(Intent.ACTION_VIEW, shadowOf(ui.activity).nextStartedActivity.action)
            if (recreate) scenario.recreate() else returnAfter(5)
            ui.onNodeWithText("sub.google-analytics.com").assertExists()
            ui.awaitText("Netify")
            assertEquals(top, link.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        }
        returnAfter(60)
        ui.onNodeWithText("Unlock").assertIsDisplayed()
        ui.onNodeWithText("Netify").assertDoesNotExist()
        unlock()
        ui.awaitText("Netify")
        ui.onNodeWithText("sub.google-analytics.com").assertExists()
    }

    @Test fun unlockReopensTheExpandedBytesAtTheSelectedSearchMatch() {
        securePhone()
        val application = app
        application.settings.value = initial().change("lock" to true)
        unlock()
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { application.history.state.value.ready }
        val bytes = byteArrayOf(23, 3, 3, 0, 4, 65, 66, 65, 66)
        val event = HistoryEntry("sample", 1000, app = "example.reader", domain = "reader.example",
            ip = "192.0.2.1", protocol = "tcp", destPort = 443, status = "closed", up = bytes.size.toLong(),
            payload = CapturedBytes.read(doc("sentPreview" to java.util.Base64.getEncoder().encodeToString(bytes))))
        application.history.testState.value = HistoryState(ready = true, events = listOf(event))
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(event.domain)
        ui.onNodeWithText(event.domain).performClick()
        ui.onNodeWithText("Request and response data").performScrollTo().performClick()
        ui.awaitText("Raw bytes (hex)")
        ui.onNodeWithContentDescription("Expand bytes").performScrollTo().performClick()
        val viewer = hasAnyAncestor(dialogWithText("Raw bytes"))
        ui.onNode(viewer and hasContentDescription("Find on this page")).performClick()
        ui.onNode(viewer and hasSetTextAction()).performTextInput("AB")
        ui.awaitText("2 matches")
        ui.onNode(viewer and hasContentDescription("Next match")).performClick()
        val range = viewer and hasText("0x7–0x8 · 2 bytes")
        ui.onNode(range).assertIsDisplayed()
        returnAfter(5)
        ui.awaitText("Unlock")
        ui.onNodeWithText("Raw bytes").assertDoesNotExist()
        unlock()
        ui.awaitText("2 matches")
        ui.onNode(range).assertIsDisplayed()
        ui.onNode(viewer and hasSetTextAction()).assertTextContains("AB")
    }

    @Test fun browserReturnWithinTimeoutRestoresTheExpandedConnection() {
        securePhone()
        val application = app
        application.settings.value = initial().change("lock" to true, "lockTimeoutSeconds" to 30)
        unlock()
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { application.history.state.value.ready }
        val event = HistoryEntry("sample", 1000, app = "example.reader", domain = "app-measurement.com",
            ip = "192.0.2.1", visibility = "tls", status = "closed")
        application.history.testState.value = HistoryState(ready = true, events = listOf(event))
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(event.domain)
        ui.onNodeWithText(event.domain).performClick()
        ui.onNodeWithText("About this domain").performScrollTo().performClick()
        ui.awaitText("Netify")
        val link = ui.onNodeWithText("Netify")
        val top = link.performScrollTo().fetchSemanticsNode().boundsInRoot.top
        link.performClick()
        assertEquals(Intent.ACTION_VIEW, shadowOf(ui.activity).nextStartedActivity.action)
        scenario.recreate()
        ui.onNodeWithText("Connection").assertExists()
        ui.awaitText("Netify")
        assertEquals(top, link.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("History").assertIsSelected()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h568dp-night")
    fun lockMessageAndUnlockButtonFitANarrowScreenAtLargeScale() {
        securePhone()
        app.settings.value = initial().change("lock" to true, "uiScale" to "1.4")
        ui.awaitText("Luna Net is locked")
        val title = ui.onNodeWithText("Luna Net is locked").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val button = ui.onNodeWithText("Unlock").assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot
        assertTrue(title.bottom < button.top)
        ui.onNodeWithText("Import VPN file").assertDoesNotExist()
        ui.preview("locked-small")
    }

    @Test fun immediateRequiresUnlockOnEveryReturnAndCancellationNeverGrantsAccess() {
        securePhone()
        app.settings.value = initial().change("lock" to true)
        unlock()
        ui.awaitText("Import VPN file")
        ui.onNodeWithText("Luna Net is locked").assertDoesNotExist()
        returnAfter(0)
        unlock(Activity.RESULT_CANCELED)
        ui.onNodeWithText("Unlock").assertIsDisplayed()
        ui.onNodeWithText("Luna Net is locked").assertIsDisplayed()
        ui.onNodeWithText("Import VPN file").assertDoesNotExist()
        ui.preview("locked")
    }

    @Test fun expiredPickerResultWaitsForSuccessfulUnlock() {
        securePhone()
        val application = app
        application.settings.value = initial().change("lock" to true, "lockTimeoutSeconds" to 15)
        unlock()
        ui.awaitText("Import VPN file")
        val reads = AtomicInteger()
        val uri = Uri.parse("content://test/empty.conf")
        shadowOf(application.contentResolver).registerInputStreamSupplier(uri) {
            reads.incrementAndGet()
            byteArrayOf().inputStream()
        }
        ui.onNodeWithText("Import VPN file").performClick()
        val activity = ui.activity
        val picker = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
        scenario.moveToState(Lifecycle.State.CREATED)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
        ui.runOnUiThread {
            assertTrue(activity.activityResultRegistry.dispatchResult(picker.requestCode, Activity.RESULT_OK, Intent().setData(uri)))
        }
        scenario.moveToState(Lifecycle.State.RESUMED)
        unlock(Activity.RESULT_CANCELED)
        assertEquals(0, reads.get())
        unlock()
        ui.waitUntil(10_000) { reads.get() == 1 && !application.importing.value }
    }

    @Test fun onlyTimeAwayCountsAndTheFirstLeaveStartsTheClock() {
        securePhone()
        app.settings.value = initial().change("lock" to true, "lockTimeoutSeconds" to 30)
        unlock()
        ui.awaitText("Import VPN file")
        ui.onNodeWithText("Rules").performClick()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        returnAfter(29)
        ui.onNodeWithText("Your rules").assertIsDisplayed()
        scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnUserLeaving(it) }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        returnAfter(10)
        ui.onNodeWithText("Unlock").assertIsDisplayed()
        ui.onNodeWithText("Your rules").assertDoesNotExist()
        returnAfter(1)
        ui.onNodeWithText("Unlock").assertIsDisplayed()
    }

    @Test fun recreationCanReuseGraceButTurningLockOffAndOnRequiresAuthentication() {
        securePhone()
        app.settings.value = initial().change("lock" to true, "lockTimeoutSeconds" to 60)
        unlock()
        ui.awaitText("Import VPN file")
        scenario.recreate()
        ui.awaitText("Import VPN file")
        val application = app
        ui.runOnIdle { application.settings.value = initial().change("lock" to false) }
        ui.runOnIdle { application.settings.value = initial().change("lock" to true, "lockTimeoutSeconds" to 60) }
        ui.onNodeWithText("Unlock").assertIsDisplayed()
    }
}
