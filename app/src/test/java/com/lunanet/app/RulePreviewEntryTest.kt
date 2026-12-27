package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.json.JSONArray
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RulePreviewEntryTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val ip = "192.0.2.8"
    private val deny = newRule().change("name" to "Restrict reader", "ips" to ip)

    private fun prepare(vararg rules: Doc): Doc {
        ui.awaitText("Rules")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val base = initial()
        val cfg = base.withProfile(base.profiles.single().change("route" to "direct", "rules" to JSONArray(rules.toList())))
        app.settings.value = cfg
        val row = HistoryEntry("first", System.currentTimeMillis() - 2_000, app = "example.reader", ip = ip,
            status = "closed", network = "wifi", protocol = "tcp", destPort = 443, route = "direct")
        app.history.testState.value = HistoryState(ready = true, events = listOf(row, row.copy(id = "second", time = row.time + 500)))
        return cfg
    }

    private fun preview(category: String, count: String, label: String = "Preview changes") {
        val button = ui.onNodeWithText(label)
        if (label == "Preview changes") button.performScrollTo()
        button.performClick()
        ui.awaitText(category)
        ui.onNode(hasText(category) and hasText(count)).assertExists()
    }

    private fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }

    @Test fun disablingAndRemovingTheSameRuleAreSeparateFromSavingIt() {
        val saved = prepare(deny)
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText(deny.name).performClick()
        ui.onNodeWithText("Enabled after saving").performScrollTo().performClick().assertIsOff()
        preview("Newly allowed", "2")
        back()
        ui.onNodeWithText("Enabled after saving").assertIsOff().performScrollTo().performClick().assertIsOn()
        ui.onNodeWithText("Remove rule").performScrollTo().performClick()
        preview("Newly allowed", "2", "Preview removal")
        back()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithText("Enabled after saving").assertIsOn()
        assertSame(saved, app.settings.value)
    }

    @Test fun movingAStopBelowABlockShowsItsEffectWithoutReorderingTheSavedList() {
        val stop = newRule().change("name" to "Allow reader", "apps" to "example.reader", "route" to "direct", "stop" to "match")
        val saved = prepare(stop, deny)
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithContentDescription("Reorder rules").performClick()
        ui.onNodeWithContentDescription("Move rule 1").performClick()
        ui.onNodeWithText("Preview changes").assertIsNotEnabled()
        ui.onNodeWithText("Last").performClick()
        preview("Newly blocked", "2")
        back()
        ui.onNodeWithText("Move rule").assertIsEnabled()
        assertSame(saved, app.settings.value)
    }

    @Test fun activityStartsWithJustTheChosenEventAndBackRestoresTheDraft() {
        val saved = prepare()
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.awaitText(ip)
        ui.onAllNodesWithText(ip).onFirst().performClick()
        ui.onNodeWithText("Create a rule").performScrollTo().performClick()
        ui.onNodeWithText("Block IP").performScrollTo().performClick()
        ui.onNodeWithText("Preview changes").performScrollTo().performClick()
        ui.awaitText("#1 · $ip")
        ui.onNodeWithText("This event").assertExists()
        back()
        ui.onNodeWithText("IP addresses or ranges").assertTextContains(ip)
        back()
        ui.onNodeWithText("Block IP").assertIsDisplayed()
        assertSame(saved, app.settings.value)
    }

    @Test fun reviewFiltersKeepTheComparedRulesAndLeaveThePolicyUntouched() {
        val saved = prepare(
            deny.change("id" to newId(), "name" to "Direct", "route" to "direct"),
            deny,
            deny.change("id" to newId(), "name" to "Copy"),
        )
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Review").performClick()
        ui.awaitText("All findings")
        ui.onNodeWithText("Show").performClick()
        ui.onNodeWithText("Duplicate rules (1)").performClick()
        ui.onNodeWithText("1. Direct").assertDoesNotExist()
        ui.onNodeWithText("2. Restrict reader").assertExists()
        ui.onNodeWithText("3. Copy").performClick()
        ui.onNodeWithText("Rule name (optional)").assertTextContains("Copy")
        back()
        ui.onNodeWithText("Duplicate rules (1)").assertIsDisplayed()
        ui.onNodeWithText("Show").performClick()
        ui.onNodeWithText("All findings").performClick()
        ui.onNodeWithText("1. Direct").assertExists()
        assertSame(saved, app.settings.value)
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h690dp-night")
    fun reviewConnectsAnEarlierStopAndTheRuleItSkips() {
        val stop = newRule().change("name" to "Reader", "route" to "direct", "stop" to "match")
        val saved = prepare(stop, deny)
        app.settings.value = saved.change("uiScale" to "1.2")
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Review").assertIsDisplayed().performClick()
        ui.awaitText("Skipped by an earlier rule", substring = true)
        ui.preview("rule-review")
        ui.onNodeWithText("1. Reader").assertIsDisplayed()
        ui.onNodeWithText("2. Restrict reader").assertIsDisplayed().performClick()
        ui.onNodeWithText("Rule name (optional)").assertTextContains(deny.name)
        back()
        ui.onNodeWithText("Review").assertIsSelected()
        ui.onNodeWithText("1. Reader").performClick()
        ui.onNodeWithText("Rule name (optional)").assertTextContains(stop.name)
    }
}
