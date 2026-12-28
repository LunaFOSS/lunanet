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
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RuleIconTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun backReturnsToTheDraftAndClosingTheEditorDiscardsTheIcon() {
        ui.awaitText("Rules")
        val app = ui.activity.application as NetApplication
        val pkg = app.installSample("Reader", android.R.drawable.ic_menu_agenda)
        val rule = newRule().change("name" to "Reading", "apps" to pkg)
        val cfg = initial().change("uiScale" to "1.2", "theme" to "DARK")
        app.settings.value = cfg.withProfile(cfg.profiles.single().replace("rules", rule))
        fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Reading").performClick()
        ui.onNodeWithText("Description, icon and folder").performScrollTo().performClick()
        ui.onNodeWithText("Rule icon").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Night").performScrollTo().assertIsDisplayed().performClick()
        ui.onNodeWithText("Rule icon").performScrollTo().performClick()
        ui.onNodeWithText("Installed app").performScrollTo().performClick()
        ui.awaitText("Search apps")
        back()
        ui.onNodeWithContentDescription("Night").performScrollTo().assertIsSelected()
        ui.preview("rule-icons-compact", dialogWithText("Choose a rule icon"))
        back()
        ui.onNodeWithText("Rule icon").assertIsDisplayed()
        back()
        ui.awaitDialogsClosed()
        val saved = requireNotNull(app.settings.value).profiles.single()
        assertEquals(RuleIcon.App(pkg), saved.rows("rules").single().ruleIcon(saved))
    }

    @Test fun websiteRuleCanUseASymbolOrAnUnrelatedAppAndReturnToAutomatic() {
        ui.awaitText("Rules")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        val pkg = app.installSample("Sketchbook", android.R.drawable.ic_menu_edit)
        fun saveIcon(): RuleIcon? {
            ui.onNodeWithText("Save rule").performScrollTo().performClick()
            ui.awaitDialogsClosed()
            val profile = Doc(requireNotNull(app.vault.read("settings"))).profiles.single()
            val rule = profile.rows("rules").single()
            assertEquals("news.example", rule.text("domains"))
            assertTrue(rule.packages().isEmpty())
            return rule.ruleIcon(profile)
        }
        fun icons() {
            ui.onNodeWithText("Description, icon and folder").performScrollTo().performClick()
            ui.onNodeWithText("Rule icon").performScrollTo().performClick()
        }

        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Add rule").performClick()
        ui.onNodeWithText("Block a website").performScrollTo().performClick()
        ui.onNodeWithText("Rule name (optional)").performTextInput("News")
        icons()
        ui.onNodeWithContentDescription("Shield").performScrollTo().performClick()
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
        ui.onNodeWithText("Website names").performScrollTo().performTextInput("news.example")
        assertEquals(RuleIcon.Symbol.SHIELD, saveIcon())

        ui.onNodeWithText("News").performClick()
        icons()
        ui.onNodeWithContentDescription("Shield").assertIsSelected()
        ui.onNodeWithText("Shield").assertDoesNotExist()
        ui.preview("rule-icons", dialogWithText("Choose a rule icon"))
        ui.onNodeWithText("Installed app").performScrollTo().performClick()
        ui.awaitText("Sketchbook")
        ui.onNodeWithText("Sketchbook").performClick()
        assertEquals(RuleIcon.App(pkg), saveIcon())

        ui.onNodeWithText("News").performClick()
        icons()
        ui.awaitText("Current icon · Sketchbook")
        ui.onNodeWithText("Automatic").performScrollTo().performClick()
        assertNull(saveIcon())
    }
}
