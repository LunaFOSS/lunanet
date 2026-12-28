package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RuleFolderScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    private fun openRules(rules: List<Doc> = emptyList()) {
        ui.awaitText("Rules")
        app.vault.useTestKey()
        val cfg = initial().change("theme" to "DARK")
        val folders = rules.map { it.ruleGroup }.filter(String::isNotEmpty).distinct()
        app.settings.value = cfg.withProfile(cfg.profiles.single().change(
            "rules" to JSONArray(rules), "ruleFolders" to JSONArray(folders),
        ))
        ui.onNodeWithText("Rules").performClick()
    }

    private fun newFolder(name: String) {
        ui.onNodeWithText("Folders").performClick()
        ui.onNodeWithText("New folder").performClick()
        ui.onNodeWithText("Folder name").performTextInput(name)
    }

    private fun dialogItem(label: String) = ui.onNode(hasText(label) and hasAnyAncestor(isDialog()))

    private fun savedProfile(): Doc {
        ui.awaitDialogsClosed()
        return Doc(requireNotNull(app.vault.read("settings"))).profiles.single()
    }

    private fun checkMove(original: List<Doc>, vararg folders: String) {
        val saved = savedProfile().rows("rules")
        assertEquals(original.map { it.id }, saved.map { it.id })
        assertEquals(folders.toList(), saved.map { it.ruleGroup })
        assertEquals(original.map { it.toString() }, saved.map { it.withRuleGroup("").toString() })
    }

    @Test fun optionsMenuMakesAnEditableCopyAndConfirmsRemoval() {
        val original = newRule().change("name" to "Reports", "domains" to "reports.example",
            "description" to "Private dashboards", "route" to "direct").withRuleGroup("Work")
        openRules(listOf(original))
        ui.onNodeWithText("Work").performClick()
        ui.onNodeWithContentDescription("Options for Reports").performClick()
        ui.onNodeWithText("Duplicate rule").performClick()
        ui.onNodeWithText("Rule name (optional)").performTextReplacement("Analytics")
        ui.onNodeWithText("Website names").performScrollTo().performTextReplacement("analytics.example")
        ui.onNodeWithText("If that fails").performScrollTo().performClick()
        ui.onNodeWithText("Use the default connection").performClick()
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        val saved = savedProfile().rows("rules")
        assertEquals(2, saved.size)
        assertTrue(sameContent(original, saved.last()))
        val copy = saved.first()
        assertTrue(copy.id.isNotBlank() && copy.id != original.id)
        assertEquals("analytics.example", copy.text("domains"))
        assertEquals("Work", copy.ruleGroup)
        assertEquals("Private dashboards", copy.text("description"))
        assertEquals("default", copy.text("fallback"))

        fun removeCopy() {
            ui.onNodeWithContentDescription("Options for Analytics").performScrollTo().performClick()
            ui.onNodeWithText("Delete rule").performClick()
            ui.onNodeWithText("Remove Analytics?").assertIsDisplayed()
            ui.onNodeWithText("Preview removal").assertIsDisplayed()
        }
        removeCopy()
        ui.onNodeWithText("Cancel").performClick()
        ui.awaitDialogsClosed()
        removeCopy()
        ui.onNodeWithText("Remove").performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().rows("rules").size == 1 }
        assertEquals(original.id, savedProfile().rows("rules").single().id)
    }

    @Test fun makeFolderBeforeFirstRuleAndKeepItAfterDeletingItsLastRule() {
        openRules()
        ui.onNodeWithText("No rules yet").assertIsDisplayed()
        newFolder("Privacy")
        ui.onNodeWithText("Create folder").performClick()
        assertEquals(listOf("Privacy"), savedProfile().ruleFolderNames())
        ui.onNodeWithText("Empty").assertIsDisplayed()
        ui.onNodeWithText("New rule").performClick()
        ui.onNodeWithText("Block a website").performClick()
        ui.onNodeWithText("Rule name (optional)").performTextInput("Analytics")
        ui.onNodeWithText("Website names").performTextInput("analytics.example")
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        assertEquals("Privacy", savedProfile().rows("rules").single().ruleGroup)
        ui.onNodeWithText("Analytics").performClick()
        ui.onNodeWithText("Remove rule").performScrollTo().performClick()
        ui.onNodeWithText("Remove").performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().rows("rules").isEmpty() }
        val saved = savedProfile()
        assertTrue(saved.rows("rules").isEmpty())
        assertEquals(listOf("Privacy"), saved.ruleFolderNames())
        ui.onNode(hasText("Privacy") and hasText("Empty")).assertIsDisplayed()
        ui.onNodeWithText("New rule").assertIsDisplayed()
    }

    @Test fun savingFromTheEditorRevealsTheRuleInItsClosedFolder() {
        openRules(listOf(newRule().change("name" to "Office", "domains" to "office.example").withRuleGroup("Work")))
        ui.onNodeWithText("Office").assertDoesNotExist()
        ui.onNodeWithText("Add rule").performClick()
        dialogItem("Block a website").performClick()
        ui.onNodeWithText("Rule name (optional)").performTextInput("Reports")
        ui.onNodeWithText("Website names").performTextInput("reports.example")
        ui.onNodeWithText("Description, icon and folder").performScrollTo().performClick()
        ui.onNodeWithText("Add to folder").performScrollTo().performClick()
        dialogItem("Work").performClick()
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        assertEquals(listOf("Work", "Work"), savedProfile().rows("rules").map { it.ruleGroup })
        ui.onNodeWithText("1. Reports").assertIsDisplayed()
        ui.onNodeWithText("2. Office").assertIsDisplayed()
    }

    @Test fun createWithSelectedRulesThenMoveMoreIntoTheOpenFolder() {
        val rules = listOf(
            newRule().change("name" to "Printer", "ips" to "192.168.1.15", "route" to "lan"),
            newRule().change("name" to "Block trackers", "domains" to "metrics.example"),
            newRule().change("name" to "Media server", "ips" to "192.168.1.42", "route" to "direct"),
            newRule().change("name" to "Home storage", "ips" to "192.168.1.11", "route" to "lan", "enabled" to false),
        )
        openRules(rules)
        newFolder("Home network")
        dialogItem("1. Printer").performClick()
        dialogItem("4. Home storage").performClick()
        ui.preview("new-rule-folder", dialogWithText("Add rules (optional)"))
        ui.onNodeWithText("Create folder").performClick()
        checkMove(rules, "Home network", "", "", "Home network")
        ui.onNodeWithText("2 rules · 1 enabled").assertIsDisplayed()
        ui.onNodeWithText("Move rules here").performClick()
        dialogItem("1. Printer").assertDoesNotExist()
        dialogItem("4. Home storage").assertDoesNotExist()
        dialogItem("3. Media server").performClick()
        ui.onNodeWithText("Add (1)").performClick()
        checkMove(rules, "Home network", "", "Home network", "Home network")
        ui.onNodeWithText("3 rules · 2 enabled").assertIsDisplayed()
        ui.onNodeWithText("3. Media server").assertIsDisplayed()
        ui.preview("rule-folder-open")
    }

    @Test fun moveSingleRuleIntoEmptyFolderAndBackFromItsOptionsMenu() {
        val rules = listOf(
            newRule().change("name" to "Allow printer", "ips" to "192.168.1.15", "route" to "lan"),
            newRule().change("name" to "Block other devices", "ips" to "192.168.1.0/24"),
        )
        openRules(rules)
        newFolder("Devices")
        ui.onNodeWithText("Create folder").performClick()
        checkMove(rules, "", "")
        ui.onNodeWithText("Empty").assertIsDisplayed()
        fun moveTo(destination: String) {
            ui.onNodeWithContentDescription("Options for Allow printer").performScrollTo().performClick()
            ui.onNodeWithText("Move to folder").performClick()
            dialogItem(destination).performClick()
        }
        moveTo("Devices")
        checkMove(rules, "Devices", "")
        ui.onNode(hasText("Devices") and hasText("1 rule · 1 enabled")).assertIsDisplayed()
        moveTo("Remove from folder")
        checkMove(rules, "", "")
        ui.onNode(hasText("Devices") and hasText("Empty")).assertIsDisplayed()
        ui.onNodeWithText("1. Allow printer").assertIsDisplayed()
    }
}
