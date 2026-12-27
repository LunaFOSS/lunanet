package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConfigurationHistoryScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    private fun open(): Doc {
        ui.awaitText("Activity")
        app.vault.useTestKey()
        val cfg = initial()
        val rule = newRule().change("name" to "Block test server", "ips" to "192.0.2.1")
        val setup = cfg.withProfile(cfg.profiles.single().change("route" to "direct").replace("rules", rule))
        ui.runOnIdle { app.settings.value = setup }
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Configuration history").performScrollTo().performClick()
        ui.awaitText("Save snapshot")
        return setup
    }

    private fun save(name: String) {
        ui.onNodeWithText("Save snapshot").performClick()
        ui.onNodeWithText("Snapshot name").performTextInput(name)
        ui.onNodeWithText("Save").performClick()
        ui.awaitText(name)
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Snapshot name").fetchSemanticsNodes().isEmpty() }
    }

    private fun restore() {
        ui.awaitText("Apply changes")
        ui.onNodeWithText("Apply changes").assertIsEnabled().performClick()
        ui.onNodeWithText("Restore").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Compare settings").fetchSemanticsNodes().isEmpty() }
        ui.awaitText("Undo last restore")
    }

    @Test fun restoreOneRuleThenUndoPreservesTheOtherEditsAndTheDevicePreferences() {
        val cfg = open()
        save("Working setup")
        assertEquals(cfg.text("selected"), Doc(requireNotNull(app.vault.read("settings"))).text("selected"))
        val p = cfg.profiles.single()
        val changed = cfg.withProfile(p.change("name" to "New name").replace("rules",
            p.rows("rules").single().change("enabled" to false))).change("blockScreenshots" to true)
        ui.runOnIdle { app.settings.value = changed }
        ui.preview("configuration-history", dialogWithText("Save snapshot"))
        ui.onNodeWithText("Working setup").performClick()
        ui.awaitText("Restore setup")
        ui.preview("compare-settings", dialogWithText("Compare settings"))
        ui.onNodeWithText("Block test server").performScrollTo().performClick()
        ui.onNodeWithText("Restore rule").performClick()
        ui.awaitText("Apply changes")
        ui.preview("restore-selection", dialogWithText("Review restore"))
        restore()
        val saved = requireNotNull(app.settings.value)
        assertEquals("New name", saved.profiles.single().name)
        assertTrue(saved.profiles.single().rows("rules").single().getBoolean("enabled"))
        assertTrue(saved.getBoolean("blockScreenshots"))
        ui.onNodeWithText("Undo last restore").performClick()
        ui.awaitText("Restore setup")
        ui.onNodeWithText("Restore setup").performClick()
        restore()
        val after = requireNotNull(app.settings.value)
        assertEquals("New name", after.profiles.single().name)
        assertFalse(after.profiles.single().rows("rules").single().getBoolean("enabled"))
        assertTrue(after.getBoolean("blockScreenshots"))
        assertEquals(2, app.snapshots.load().entries.size)
    }

    @Test fun staleReviewCannotChangeLiveSettings() {
        val cfg = open()
        save("Previous rules")
        val changed = cfg.withProfile(cfg.profiles.single().change("name" to "Updated"))
        ui.runOnIdle { app.settings.value = changed }
        ui.onNodeWithText("Previous rules").performClick()
        ui.awaitText("Restore setup")
        ui.onNodeWithText("Restore setup").performClick()
        ui.awaitText("Apply changes")
        ui.onNodeWithText("Apply changes").assertIsEnabled().performClick()
        val newer = changed.change("readWifi" to true)
        ui.runOnIdle { app.settings.value = newer }
        ui.onNodeWithText("Restore").assertIsNotEnabled()
        assertSame(newer, app.settings.value)
        assertEquals(1, app.snapshots.load().entries.size)
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h680dp")
    fun automaticVersionsCanBeComparedAndKeptWhileCleaningUp() {
        val cfg = open()
        ui.onNodeWithText("Automatic snapshots").performClick()
        ui.onNodeWithText("Save before changes").performClick()
        ui.onNodeWithText("Keep latest").performClick()
        ui.onNodeWithText("Custom").performScrollTo().performClick()
        ui.onNodeWithText("Snapshots to keep").performTextReplacement("4")
        ui.onNodeWithText("Use limit").performClick()
        ui.onNodeWithText("Apply").performClick()
        ui.awaitText("Keep the latest 4")
        val profile = cfg.profiles.single()
        app.save { it.withProfile(profile.change("name" to "Renamed")) }
        ui.awaitText("Before editing profile", substring = true)
        save("After edit")
        ui.onNodeWithText("Before editing profile", substring = true).performClick()
        ui.awaitText("Restore setup")
        ui.onNodeWithText("Before").performClick()
        ui.onNode(hasText("After edit", substring = true) and hasClickAction() and
            hasAnyAncestor(dialogWithText("Before"))).performClick()
        ui.awaitText("Compare with current")
        ui.onNodeWithText("Restore setup").assertDoesNotExist()
        ui.preview("compare-versions", dialogWithText("Compare settings"))
        ui.onNodeWithContentDescription("Keep as named snapshot").performClick()
        ui.onNodeWithText("Snapshot name").performTextReplacement("Saved before edit")
        ui.onNodeWithText("Save changes").performClick()
        ui.waitUntil(10_000) { app.snapshots.load().entries.all { it.kind == SnapshotKind.NAMED } }
        ui.awaitText("Saved before edit")
        ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText("Compare settings"))).performClick()
        ui.onNodeWithContentDescription("Delete snapshot Saved before edit").performScrollTo().performClick()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals(2, app.snapshots.load().entries.size)
        ui.onNodeWithContentDescription("Delete snapshot Saved before edit").performClick()
        ui.onNodeWithText("Delete").performClick()
        ui.waitUntil(10_000) { app.snapshots.load().entries.size == 1 }
        assertEquals("After edit", app.snapshots.load().entries.single().name)
    }
}
