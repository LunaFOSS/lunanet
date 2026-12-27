package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AppPoliciesTest {
    @get:Rule val ui = createComposeRule()
    private val pkg = "example.reader"
    private val other = "example.music"

    @Test fun includeOnlyPossibleMatchesAndKeepPriorityAcrossAppAndDestinationLists() {
        val another = newRule().change("apps" to other)
        val either = another.change("matchAnyTarget" to true)
        val rules = listOf(
            another.change("ips" to "local"),
            newRule().change("apps" to "$other, $pkg", "enabled" to false),
            newRule().change("domains" to "shared.example", "expires" to 100L),
            either.change("domains" to "also.example"),
            either.change("ips" to "192.0.2.99"),
            either.change("destinationGroup" to "shared"),
            another.change("category" to "Advertising"),
            newRule().change("apps" to "?"),
        )
        val firewall = doc("mode" to "ask", "apps" to JSONArray(listOf(other)))
            .withWatch("?", "block")
            .withGrant(doc("app" to other), "allow", "another")
            .withGrant(doc("ip" to "192.0.2.3"), "block", "global")
            .withGrant(doc("app" to pkg), "allow", "reader")
            .withGrant(doc("app" to "?"), "allow", "unknown")
        val profile = doc("rules" to JSONArray(rules)).withInteractive(firewall)
        val reader = profile.appPolicies(pkg)
        assertEquals(listOf(1, 2, 3, 4, 5), reader.rules.map { it.index })
        assertEquals(listOf("global", "reader"), reader.decisions.map { it.id })
        assertEquals("off", reader.mode)
        assertEquals("ask", profile.appPolicies(other).mode)
        val unknown = profile.appPolicies("")
        assertEquals(listOf(2, 3, 4, 5, 7), unknown.rules.map { it.index })
        assertEquals(listOf("global", "unknown"), unknown.decisions.map { it.id })
        assertEquals("block", unknown.mode)
    }

    @Test fun currentProfileOpensOriginalRuleAndSharedDecisionAndShowsInactiveApprovals() {
        val app = RuntimeEnvironment.getApplication() as NetApplication
        app.vault.useTestKey()
        ui.waitUntil(10_000) { app.settings.value != null }
        app.installSample("Reader", pkg = pkg)
        val cfg = initial()
        val firewall = doc("mode" to "ask").withWatch(pkg, "off")
            .withGrant(doc("domain" to "shared.example"), "block", "global")
            .withGrant(doc("app" to pkg, "ip" to "192.0.2.3"), "allow", "local")
        val rule = newRule().change("apps" to pkg, "name" to "Reader access", "enabled" to false)
        val profile = cfg.profiles.single().withDefault("direct").withInteractive(firewall)
            .replace("rules", newRule().change("apps" to other)).replace("rules", rule)
        app.settings.value = cfg.withProfile(profile)
        var opened: RuleDraft? = null
        ui.setContent { LunaTheme { AppPolicies(app, profile, pkg, { opened = it }) {} } }

        ui.awaitText("Reader")
        ui.onNodeWithText("Firewall only", substring = true).assertExists()
        ui.onNodeWithText("App override", substring = true).assertExists()
        ui.onNodeWithText("Disabled").assertExists()
        ui.onNodeWithText("2. Reader access").performClick()
        ui.runOnIdle { assertSame(rule, opened?.rule) }
        ui.onNodeWithText("Unfamiliar traffic").performClick()
        ui.awaitText("App access")
        ui.onAllNodesWithContentDescription("Close").onLast().performClick()
        ui.onNodeWithText("Decisions (2)").performClick()
        ui.onNodeWithText("Decisions inactive").assertExists()
        ui.onNodeWithText("All apps", substring = true).assertExists()
        ui.onNodeWithText("This app", substring = true).assertExists()
        ui.preview("app-policies", dialogWithText("Rules and approvals"))
        ui.onNodeWithText("shared.example").performClick()
        ui.awaitText("Edit decision")
        ui.onNodeWithText("Exact website name").assertTextContains("shared.example")
        assertSame(profile, app.settings.value!!.profiles.single())
    }

    @Test fun globalProtectionsIncludeSharedLimitsAndStartNewDraftsForTheViewedApp() {
        val app = RuntimeEnvironment.getApplication() as NetApplication
        ui.waitUntil(10_000) { app.settings.value != null }
        app.installSample("Reader", pkg = pkg)
        fun limit(name: String, apps: String) = doc("id" to newId(), "enabled" to true,
            "requirement" to "vpn", "name" to name, "apps" to apps)
        val cfg = initial().change("protections" to JSONArray(listOf(
            limit("Shared", "$pkg, $other"), limit("Music only", other), limit("All traffic", ""))))
        app.settings.value = cfg
        ui.setContent { LunaTheme { AppPolicies(app, cfg.profiles.single(), pkg, {}) {} } }

        ui.onNodeWithText("Global protections").performClick()
        ui.onNodeWithText("Shared").assertExists()
        ui.onNodeWithText("All traffic").assertExists()
        ui.onNodeWithText("Music only").assertDoesNotExist()
        ui.onNodeWithText("Add protection").performClick()
        ui.onNodeWithContentDescription("Remove $pkg").assertExists()
        ui.onNodeWithText("Apply to all traffic").assertDoesNotExist()
    }
}
