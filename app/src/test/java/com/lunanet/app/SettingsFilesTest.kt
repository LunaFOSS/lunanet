package com.lunanet.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SettingsFilesTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val uri = Uri.parse("content://test/settings.backup")
    private val password = "temporary test password"
    private val app get() = ui.activity.application as NetApplication

    private fun open() {
        ui.awaitText("Activity")
        app.vault.useTestKey()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Export and import").performScrollTo().performClick()
    }

    private fun picker(action: String, cancel: Boolean = false, rotate: Boolean = false) {
        val picker = requireNotNull(shadowOf(ui.activity).nextStartedActivityForResult)
        assertEquals(action, picker.intent.action)
        if (action == Intent.ACTION_CREATE_DOCUMENT) {
            val name = requireNotNull(picker.intent.getStringExtra(Intent.EXTRA_TITLE))
            assertTrue(name.startsWith("LunaNet-settings-") && name.endsWith(".backup"))
        }
        if (rotate) ui.activityRule.scenario.recreate()
        val activity = ui.activity
        ui.runOnUiThread {
            assertTrue(activity.activityResultRegistry.dispatchResult(picker.requestCode,
                if (cancel) Activity.RESULT_CANCELED else Activity.RESULT_OK, Intent().setData(uri)))
        }
        ui.waitForIdle()
    }

    @Test fun exportChoiceSurvivesPickerCancellationAndRecreationAndLeavesOutOtherSettings() {
        open()
        val buffer = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStreamSupplier(uri) { buffer }
        val export = ui.onNodeWithText("Export settings").assertIsDisplayed()
        val windows = ShadowDialog.getShownDialogs().size
        export.performClick()
        ui.awaitText("Continue")
        assertEquals(windows + 1, ShadowDialog.getShownDialogs().size)
        ui.onNodeWithText("None").performClick()
        ui.onNodeWithText("Continue").assertIsNotEnabled()
        ui.onNode(hasText("Appearance") and hasAnyAncestor(isDialog())).performClick()
        ui.onNodeWithText("Interface size").performClick()
        ui.preview("transfer-export", dialogWithText("Continue"))
        ui.onNodeWithText("Continue").performClick()
        ui.onNodeWithText("Password").performTextInput(password)
        ui.onNodeWithText("Choose where to save").assertIsNotEnabled()
        ui.onNodeWithText("Confirm password").performTextInput(password)
        ui.onNodeWithText("Choose where to save").performClick()
        picker(Intent.ACTION_CREATE_DOCUMENT, cancel = true)
        assertEquals(0, buffer.size())
        ui.onNodeWithText("Choose where to save").performClick()
        picker(Intent.ACTION_CREATE_DOCUMENT, rotate = true)
        ui.awaitText("Encrypted backup saved")
        val archive = TransferCatalog.open(buffer.toByteArray(), password)
        assertEquals(setOf(SIZE), archive.all)
    }

    private fun openImport(data: ByteArray) {
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { data.inputStream() }
        ui.onNodeWithText("Import settings").performClick()
        picker(Intent.ACTION_OPEN_DOCUMENT)
        ui.onNodeWithText("Password").performTextInput(password)
        ui.onNodeWithText("Review settings").performClick()
    }

    @Test fun partialImportPreviewsChangesAndLeavesExistingNetworkAloneEvenWhileRunning() {
        open()
        val current = requireNotNull(app.settings.value)
        val cfg = initial().change("theme" to "DARK", "uiScale" to "1.2", "readWifi" to true)
            .replace("connections", doc("id" to newId(), "kind" to "tail", "name" to "Work"))
        app.phase.value = Phase.ON
        openImport(TransferCatalog(cfg).exportSettings(password))
        ui.awaitText("Import selected")
        ui.onNodeWithText("Import selected").assertIsNotEnabled()
        ui.preview("transfer-import", dialogWithText("Import selected"))
        ui.onNodeWithText("None").performClick()
        ui.onNodeWithContentDescription("Select Appearance").performClick()
        ui.onNode(hasText("Appearance") and hasAnyAncestor(isDialog())).performClick()
        ui.onNodeWithText("100% → 120%").assertExists()
        ui.onNodeWithText("Interface size").performClick()
        assertSame(current, app.settings.value)
        ui.onNodeWithText("Import selected").performClick()
        ui.awaitText("Settings imported")
        val imported = requireNotNull(app.settings.value)
        assertEquals("DARK", imported.text("theme"))
        assertFalse(imported.has("uiScale"))
        assertFalse(imported.optBoolean("readWifi"))
        assertSame(current.get("profiles"), imported.get("profiles"))
        assertSame(current.get("connections"), imported.get("connections"))
    }

    @Test fun wrongPasswordAndCancelingReplacementLeaveTheLocalProfileUntouched() {
        open()
        val current = requireNotNull(app.settings.value)
        val cfg = initial().createAndSwitch("Office", null)
        openImport(TransferCatalog(cfg).exportSettings("different password"))
        ui.awaitText("Couldn’t open this backup", substring = true)
        ui.onNodeWithText("Password").performTextReplacement("different password")
        ui.onNodeWithText("Review settings").performClick()
        ui.awaitText("Replace network setup")
        ui.onNodeWithText("Replace network setup").performClick()
        ui.onNodeWithText("Replace setup…").performClick()
        ui.onNodeWithText("Cancel").performClick()
        assertSame(current, app.settings.value)
        ui.onNodeWithText("Replace setup…").performClick()
        ui.onNodeWithText("Replace setup").performClick()
        ui.awaitText("Settings imported")
        assertEquals("Office", app.settings.value?.profile(doc())?.name)
    }
}
