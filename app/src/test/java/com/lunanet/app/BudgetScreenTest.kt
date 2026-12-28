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
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class BudgetScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun start(cfg: Doc): NetApplication {
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        ui.runOnIdle { app.settings.value = cfg }
        return app
    }

    private fun edit(label: String) = ui.onNode(hasText(label) and hasAnyAncestor(dialogWithText("Save budget")))
        .performScrollTo()

    @Test fun dailyTotalPreselectsItsAppAndNetworkWithoutChargingPastUsage() {
        val app = start(initial())
        val row = HistoryEntry("daily", System.currentTimeMillis(), app = "example.reader", status = "total",
            network = "wifi", route = "direct", up = 4_000_000L)
        app.history.testState.value = HistoryState(ready = true, daily = listOf(row))
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.onNodeWithText("Data usage").performClick()
        ui.awaitText(row.app)
        ui.onNodeWithText(row.app).performScrollTo().performClick()
        ui.awaitText("Records  ·  Most data used")
        ui.onNode(hasText(row.app) and hasText("Direct (no VPN)", substring = true)).performScrollTo().performClick()
        ui.onNodeWithText("Create data budget").performScrollTo().performClick()
        edit("Budget name").performTextReplacement("Reading")
        edit("Data limit").performTextReplacement("1")
        edit("Warn before the limit").performClick()
        ui.onNodeWithText("Save budget").performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().rows(BUDGETS).isNotEmpty() }
        val profile = app.settings.value!!.profiles.single()
        val budget = profile.rows(BUDGETS).single()
        assertEquals(listOf(row.app), budget.packages())
        assertEquals("wifi", budget.text("network"))
        assertEquals(0, budget.getInt("warn"))
        assertFalse(budget.getBoolean("block"))
        assertNull(app.budgetUsage.value[budgetKey(profile.id, budget.id)])
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h760dp-night")
    fun createSharedMeteredFolderLimitWithLargeTextAndPausedHistory() {
        val group = doc("id" to newId(), "name" to "Media", "apps" to "example.music, example.radio")
        val cfg = initial().createVpnFolder("Travel").change("uiScale" to "1.2")
        val app = start(cfg.withProfile(cfg.profiles.single().replace("appGroups", group)))
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithText("Data budgets").performScrollTo().performClick()
        ui.onNodeWithText("New budget").performScrollTo().performClick()
        edit("Budget name").performTextReplacement("Travel plan")
        edit("Data limit").performTextReplacement("999999999999")
        ui.onNodeWithText("Save budget").assertIsDisplayed().assertIsNotEnabled()
        edit("Data limit").performTextReplacement("2")
        edit("Billing day (1–31)").performTextReplacement("32")
        ui.onNodeWithText("Save budget").assertIsNotEnabled()
        edit("Billing day (1–31)").performTextReplacement("31")
        edit("Warning percentage (1–99)").performTextReplacement("100")
        ui.onNodeWithText("Save budget").assertIsNotEnabled()
        edit("Warning percentage (1–99)").performTextReplacement("75")
        edit("Block at the limit").performClick()
        edit("Count traffic from").performClick()
        ui.onNodeWithText("An app group").performClick()
        ui.onNodeWithText("Save budget").assertIsNotEnabled()
        edit("App group").performClick()
        ui.onNodeWithText(group.name).performScrollTo().performClick()
        edit("Network").performClick()
        ui.onNodeWithText("Metered networks").performClick()
        edit("Route").performClick()
        ui.onNodeWithText("Folder · Travel").performClick()
        ui.preview("budget-editor", dialogWithText("Save budget"))
        ui.onNodeWithText("Save budget").assertIsDisplayed().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().rows(BUDGETS).isNotEmpty() }
        val budget = app.settings.value!!.profiles.single().rows(BUDGETS).single()
        assertEquals(group.id, budget.text("appGroup"))
        assertTrue(budget.packages().isEmpty())
        assertEquals("group:Travel", budget.text("route"))
        assertEquals("metered", budget.text("network"))
        assertEquals(2_000_000_000L, budget.getLong("limit"))
        assertEquals(31, budget.getInt("day"))
        assertEquals(75, budget.getInt("warn"))
        assertTrue(budget.getBoolean("block"))
        assertFalse(app.history.state.value.options.persistent)
    }

    @Test fun searchShowsIndependentProgressAndResetRequiresConfirmation() {
        val cfg = initial()
        val day = if (LocalDate.now().dayOfMonth == 1) 15 else 1
        val budget = doc("id" to newId(), "name" to "Radio", "period" to "month", "day" to day,
            "limit" to 2_000_000_000L, "warn" to 0, "enabled" to true, "block" to false)
        val profile = cfg.profiles.single().withBudget(budget)
        val app = start(cfg.withProfile(profile))
        val now = System.currentTimeMillis()
        val (start, end) = budget.budgetCycle(now)
        val key = budgetKey(profile.id, budget.id)
        val usage = doc("start" to start + 3_600_000L, "end" to end, "used" to 500_000_000L, "since" to start)
        app.budgetUsage.value = mapOf(key to usage)
        ui.onNodeWithContentDescription("Search Luna Net").performClick()
        ui.onNode(hasSetTextAction()).performTextReplacement("billing quota")
        ui.onNodeWithText("Data budgets").performClick()
        ui.awaitText("25% used", substring = true)
        ui.onNodeWithText("Projected at reset", substring = true).performScrollTo().assertIsDisplayed()
        app.budgetUsage.value = mapOf(key to usage.change("used" to 1_500_000_000L))
        ui.awaitText("75% used", substring = true)
        ui.preview("data-budgets", dialogWithText("Data budgets"))
        ui.onNodeWithText("Reset counter").performScrollTo().performClick()
        ui.onNodeWithText("Cancel").performClick()
        assertSame(budget, app.settings.value!!.profiles.single().budget(budget.id))
        ui.onNodeWithText("Reset counter").performScrollTo().performClick()
        ui.onNodeWithText("Reset").performClick()
        ui.awaitText("0 B of 2 GB")
        assertTrue(app.settings.value!!.profiles.single().budget(budget.id)!!.text("reset").isNotEmpty())
        ui.onNodeWithContentDescription("Edit Radio").performScrollTo().performClick()
        edit("Reset schedule").performClick()
        ui.onNodeWithText("Weekly").performClick()
        ui.onNodeWithText("Save budget").performClick()
        ui.onNodeWithText("Change and reset").performClick()
        ui.awaitText("Weekly · Resets", substring = true)
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Edit budget").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithContentDescription("Edit Radio").performScrollTo().performClick()
        edit("Delete budget").performClick()
        ui.onNodeWithText("Delete").performClick()
        ui.awaitText("No budgets yet")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class BudgetHistoryTest {
    @Test fun shortcutKeepsSharedAppsInTheirProfileAndRejectsPartialMatches() {
        val cfg = initial()
        val group = doc("id" to newId(), "name" to "Media", "apps" to "example.radio, ?")
        val profile = cfg.profiles.single().replace("appGroups", group)
        val query = HistoryQuery(appGroup = profile.activityGroup(group), filters = setOf(HistoryFilter.MOBILE, HistoryFilter.DIRECT))
        val filters = requireNotNull(query.budgetFilters(cfg, profile))
        assertEquals(group.id, filters.text("appGroup"))
        val other = requireNotNull(query.budgetFilters(cfg, profile.change("id" to newId())))
        assertEquals(setOf("example.radio", "?"), other.packages().toSet())
        assertTrue(other.text("appGroup").isEmpty())
        assertNull(query.copy(excludeApps = true).budgetFilters(cfg, profile))
        assertNull(query.copy(filters = query.filters + HistoryFilter.WIFI).budgetFilters(cfg, profile))
        val now = System.currentTimeMillis()
        val match = HistoryEntry("radio", now, app = "example.radio", network = "mobile", route = "direct",
            details = doc("profile" to profile.name).toString())
        val history = filters.budgetHistory(cfg.withProfile(profile), profile, now, now)
        val result = history.run(listOf(match, match.copy(id = "other", details = doc("profile" to "Work").toString()),
            match.copy(id = "vpn", route = "server"), match.copy(id = "wifi", network = "wifi"),
            match.copy(id = "browser", app = "example.browser")), now, java.time.ZoneId.systemDefault())
        assertEquals(listOf(match), result?.matching)
    }
}
