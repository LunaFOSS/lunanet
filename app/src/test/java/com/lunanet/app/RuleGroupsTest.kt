package com.lunanet.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RuleGroupsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    @Before fun start() {
        ui.awaitText("Rules")
        app.vault.useTestKey()
    }

    private fun openRules(rules: List<Doc>) {
        val cfg = initial()
        val folders = rules.map { it.ruleGroup }.filter(String::isNotEmpty).distinct()
        app.settings.value = cfg.withProfile(cfg.profiles.single().change(
            "rules" to JSONArray(rules), "ruleFolders" to JSONArray(folders),
        ))
        ui.onNodeWithText("Rules").performClick()
    }

    private fun stored() = Doc(requireNotNull(app.vault.read("settings"))).profiles.single().rows("rules")

    private fun drag(from: Int, to: Int, drop: Boolean = true) {
        val handle = ui.onNodeWithContentDescription("Move rule $from")
        val target = ui.onNodeWithContentDescription("Move rule $to")
        val dy = target.fetchSemanticsNode().boundsInRoot.center.y - handle.fetchSemanticsNode().boundsInRoot.center.y
        handle.performTouchInput {
            if (drop) swipe(center, center + Offset(0f, dy))
            else {
                down(center)
                moveBy(Offset(0f, dy))
                cancel()
            }
        }
    }

    @Test fun filtersCombineAcrossClosedFoldersAndRestoreTheOriginalView() {
        val rules = listOf(
            newRule().change("name" to "Inbox", "domains" to "mail.example").withRuleGroup("Work"),
            newRule().change("name" to "Mail abroad", "countries" to "FR", "enabled" to false).withRuleGroup("Private"),
            newRule().change("name" to "Mail access", "countries" to "FR", "route" to "direct").withRuleGroup("Work"),
        )
        openRules(rules)
        ui.onNodeWithText("Work").performClick()
        ui.onNodeWithContentDescription("Filter rules").performClick()
        ui.onNodeWithText("Scope").performScrollTo().performClick()
        ui.onNodeWithText("Countries").performClick()
        ui.onNodeWithText("2 of 3").assertIsDisplayed()
        ui.onNodeWithText("1. Inbox").assertDoesNotExist()
        ui.onNodeWithText("2. Mail abroad").assertIsDisplayed()
        ui.onNodeWithText("Status").performScrollTo().performClick()
        ui.onNodeWithText("Disabled").performClick()
        ui.onNodeWithText("1 of 3").assertIsDisplayed()
        ui.onNodeWithText("3. Mail access").assertDoesNotExist()
        ui.onNodeWithContentDescription("Search rules").performClick()
        val search = ui.onNode(hasText("Search rules") and hasSetTextAction())
        search.performTextInput("France")
        ui.onNodeWithText("2. Mail abroad").assertIsDisplayed()
        ui.preview("rule-filters")
        search.performTextReplacement("Canada")
        ui.onNodeWithText("No matches").assertIsDisplayed()
        ui.onNodeWithText("Lists & groups").performClick()
        ui.onNodeWithText("Your rules").performClick()
        search.assertTextContains("Canada")
        ui.onNodeWithText("No matches").assertIsDisplayed()
        ui.onNodeWithContentDescription("Clear filters").performClick()
        ui.onNodeWithText("1. Inbox").assertIsDisplayed()
        ui.onNodeWithText("2. Mail abroad").assertDoesNotExist()
        assertEquals(rules, app.settings.value!!.profiles.single().rows("rules"))
    }

    @Test fun handlesSupportCancelledDragsLongMovesAndDirectPositionEntry() {
        val rules = (1..20).map { newRule().change("name" to "Item $it", "domains" to "site$it.example") }
        openRules(rules)
        ui.onNodeWithContentDescription("Reorder rules").performClick()
        drag(4, 1, drop = false)
        ui.onNodeWithContentDescription("Move rule 1").assertIsDisplayed()
        assertEquals(rules, app.settings.value!!.profiles.single().rows("rules"))
        drag(1, 4)
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().rows("rules")[3] === rules.first() }
        val moved = rules.toMutableList().apply { add(3, removeAt(0)) }
        assertEquals(moved.map { it.id }, stored().map { it.id })
        ui.onNodeWithContentDescription("Move rule 4").performClick()
        val input = ui.onNode(hasSetTextAction() and hasAnyAncestor(dialogWithText("Set priority")))
        input.performTextInput("21")
        ui.onNodeWithText("Move rule").assertIsNotEnabled()
        ui.onNodeWithText("Last").performClick()
        ui.onNodeWithText("Move rule").assertIsEnabled().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().rows("rules").last() === rules.first() }
        assertEquals((rules.drop(1) + rules.first()).map { it.id }, stored().map { it.id })
    }

    @Test fun holdingAHandleAtTheEdgeScrollsPastTheVisibleRulesBeforeSaving() {
        val rules = (1..40).map { newRule().change("name" to "Item $it", "domains" to "site$it.example") }
        openRules(rules)
        ui.onNodeWithContentDescription("Reorder rules").performClick()
        val list = ui.onNode(hasScrollToIndexAction() and hasAnyAncestor(dialogWithText("Rule priority")))
        val first = ui.onNodeWithContentDescription("Move rule 1").fetchSemanticsNode().boundsInRoot
        val start = first.center - list.fetchSemanticsNode().boundsInRoot.topLeft
        val visible = ui.onAllNodes(hasContentDescription("Move rule ", substring = true)).fetchSemanticsNodes().size
        ui.mainClock.autoAdvance = false
        try {
            list.performTouchInput {
                down(start)
                moveTo(Offset(start.x, bottom - 2f))
            }
            ui.mainClock.advanceTimeBy(900)
            assertEquals(rules, app.settings.value!!.profiles.single().rows("rules"))
            list.performTouchInput { up() }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.waitUntil(5_000) { app.settings.value!!.profiles.single().rows("rules") != rules }
        val saved = stored()
        assertTrue(saved.indexOfFirst { it.id == rules.first().id } >= visible)
        assertEquals(rules.drop(1).map { it.id }, saved.filter { it.id != rules.first().id }.map { it.id })
    }

    @Test fun bulkGroupByDomainAcross100RulesThenSearchClosedGroups() {
        val rules = (1..100).map { i ->
            newRule().change("name" to "Filter $i", "enabled" to (i != 10),
                "domains" to if (i % 2 == 0) "metrics.example" else "other.example")
        }
        openRules(rules)
        ui.onNodeWithText("Lists & groups").assertIsDisplayed()
        ui.onNodeWithText("1. Filter 1").assertIsDisplayed()
        ui.onNodeWithText("Folders").performClick()
        ui.onNodeWithText("Move rules").performClick()
        val input = ui.onNode(hasText("Search rules") and hasSetTextAction())
        input.performTextInput("metrics.example")
        ui.onNodeWithText("Select matches").performClick()
        ui.onNodeWithText("Move (50)").performClick()
        ui.onNodeWithText("New folder").performClick()
        ui.onNodeWithText("Folder name").performTextInput(" Privacy ")
        ui.onNodeWithText("Create").performClick()
        ui.awaitDialogsClosed()
        val saved = stored()
        assertEquals(rules.map { it.id }, saved.map { it.id })
        assertEquals(rules.map { it.toString() }, saved.map { it.withRuleGroup("").toString() })
        assertEquals(rules.filter { it.text("domains") == "metrics.example" }.map { it.id },
            saved.filter { it.ruleGroup == "Privacy" }.map { it.id })
        ui.onNodeWithText("Privacy").assertIsDisplayed()
        ui.onNodeWithText("50 rules · 49 enabled").assertIsDisplayed()
        ui.onNodeWithText("Ungrouped").assertIsDisplayed()
        ui.onNodeWithText("2. Filter 2").assertDoesNotExist()
        ui.preview("rule-groups")

        ui.onNodeWithContentDescription("Search rules").performClick()
        input.performTextInput("Filter 100")
        val result = ui.onNodeWithText("100. Filter 100")
        result.assertIsDisplayed().performClick()
        ui.onNodeWithText("Edit rule").assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        result.assertIsDisplayed()
        input.assertTextContains("Filter 100")
    }

    @Test fun skippingLaterRulesFollowsPriorityAcrossFolders() {
        val direct = newRule().change("name" to "Office", "ips" to "192.168.1.42", "route" to "direct").withRuleGroup("Work")
        val block = newRule().change("name" to "Block access", "ips" to "192.168.1.42").withRuleGroup("Blocklist")
        openRules(listOf(direct, block))
        fun route(): String {
            val cfg = app.settings.value!!
            val packet = doc("ip" to "192.168.1.42", "port" to 443, "protocol" to "tcp")
            return Native.request("trace", doc("settings" to cfg.payload(cfg.profiles.single(), doc()), "packet" to packet))
                .getJSONObject("decision").text("Route")
        }
        assertEquals("block", route())
        ui.onNodeWithText("Work").performClick()
        ui.onNodeWithText("1. Office").performScrollTo().performClick()
        ui.onNodeWithText("More options").performScrollTo().performClick()
        ui.onNodeWithText("Later rules").performScrollTo().performClick()
        ui.onNodeWithText("Skip when a condition fails").assertDoesNotExist()
        ui.onNodeWithText("Skip when this rule matches").performClick()
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        assertEquals("match", stored().first().text("stop"))
        assertEquals("direct", route())
        ui.onNodeWithContentDescription("Rename folder Work").performScrollTo().performClick()
        val name = ui.onNodeWithText("Folder name")
        val rename = ui.onNode(hasText("Rename") and hasAnyAncestor(isDialog()))
        name.performTextReplacement("blocklist")
        rename.assertIsNotEnabled()
        name.performTextReplacement("Exceptions")
        rename.assertIsEnabled().performClick()
        ui.awaitText("Exceptions")
        ui.onNodeWithContentDescription("Delete folder Exceptions").performScrollTo().performClick()
        ui.onNode(hasText("Delete folder") and hasAnyAncestor(isDialog())).performClick()
        ui.awaitText("Ungrouped")
        assertEquals(listOf("", "Blocklist"), stored().map { it.ruleGroup })
        assertEquals("direct", route())
        ui.onNodeWithContentDescription("Reorder rules").performClick()
        ui.preview("rule-priority", dialogWithText("Rule priority"))
        drag(1, 2)
        ui.waitUntil(10_000) { app.settings.value!!.profiles.single().rows("rules").first().id == block.id }
        assertEquals(listOf(block.id, direct.id), stored().map { it.id })
        assertEquals("block", route())
    }

    @Test fun stopOnFailedConditionAffectsOnlyTheSelectedTargetAndClearsWithTheLastCondition() {
        val ip = "192.0.2.15"
        val filter = newRule().change("name" to "Service", "ips" to ip, "protocol" to "tcp")
        val allow = newRule().change("name" to "Other traffic", "route" to "direct")
        openRules(listOf(filter, allow))
        fun udpRoute(ip: String): String {
            val cfg = app.settings.value!!
            val packet = doc("ip" to ip, "port" to 443, "protocol" to "udp")
            return Native.request("trace", doc("settings" to cfg.payload(cfg.profiles.single(), doc()), "packet" to packet))
                .getJSONObject("decision").text("Route")
        }
        assertEquals("direct", udpRoute(ip))
        ui.onNodeWithText("1. Service").performClick()
        ui.onNodeWithText("More options").performScrollTo().performClick()
        ui.onNodeWithText("Later rules").performScrollTo().performClick()
        ui.onNodeWithText("Skip when a condition fails").performClick()
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        assertEquals("miss", stored().first().text("stop"))
        assertEquals("block", udpRoute(ip))
        assertEquals("direct", udpRoute("192.0.2.16"))
        ui.onNodeWithText("1. Service").performClick()
        ui.onNodeWithText("Conditions").performScrollTo().performClick()
        ui.onNodeWithText("Protocol").performScrollTo().performClick()
        ui.onNodeWithText("TCP and UDP").performClick()
        ui.onNodeWithText("More options").performScrollTo().performClick()
        ui.onNodeWithText("Keep checking").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        assertFalse(stored().first().has("stop"))
    }

    @Test fun addRuleInGroupAndChangeMembershipInEditor() {
        val original = newRule().change("name" to "Work sites", "domains" to "one.example").withRuleGroup("Work")
        openRules(listOf(original))
        ui.onNodeWithText("Work").performClick()
        ui.onNodeWithText("New rule").performClick()
        ui.onNodeWithText("Block a website").performClick()
        ui.onNodeWithText("Rule name (optional)").performTextInput("Alerts")
        ui.onNodeWithText("Website names").performTextInput("alerts.example")
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        assertEquals(listOf("Work", "Work"), stored().map { it.ruleGroup })
        ui.onNodeWithText("1. Alerts").performScrollTo().performClick()
        ui.onNodeWithText("Description, icon and folder").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Rule folder").performScrollTo().performClick()
        ui.onNodeWithText("Remove from folder").performClick()
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        assertEquals(listOf("", "Work"), stored().map { it.ruleGroup })
    }
}
