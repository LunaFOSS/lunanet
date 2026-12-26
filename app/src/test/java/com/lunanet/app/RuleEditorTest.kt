package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RuleEditorTest {
    @Test fun automaticIconsFollowTheFirstAppAndManualIconsAreIndependentOfRuleScope() {
        val apps = doc("id" to newId(), "name" to "Readers", "apps" to "example.three, example.four")
        val profile = initial().profiles.single().saveSharedGroup(SharedGroup.APPS, null, apps)
        val rule = newRule().change("apps" to "example.one, example.two", "appGroup" to apps.id)
        assertEquals(RuleIcon.App("example.three"), rule.change("apps" to null).ruleIcon(profile))
        assertEquals(RuleIcon.App("example.one"), rule.ruleIcon(profile))
        assertEquals(RuleIcon.App("example.one"), rule.change("icon" to "unknown").ruleIcon(profile))
        val manual = newRule().change("icon" to "app:example.other")
        assertEquals(RuleIcon.App("example.other"), manual.ruleIcon(profile))
        assertNotNull(manual.ruleProblem(allTraffic = false))
        assertEquals(RuleIcon.App("example.other"), manual.change("apps" to "example.three").ruleIcon(profile))
    }

    @Test fun anExpiryOrLabelCannotSilentlyCreateAGlobalRule() {
        val draft = newRule().change("name" to "Limited", "description" to "Only while away",
            "expires" to 1700000000L, "apps" to " ")
        assertNotNull(draft.ruleProblem(allTraffic = false))
        assertNull(draft.ruleProblem(allTraffic = true))
        assertNull(draft.change("network" to "mobile", "phase" to "background").ruleProblem(allTraffic = false))
    }

    @Test fun presetsRequireTheSelectionTheyPromise() {
        val app = newRule().change("task" to "app", "ports" to "443")
        assertNotNull(app.ruleProblem(false))
        val chosen = app.change("apps" to "one.app, two.app\none.app")
        assertEquals(listOf("one.app", "two.app"), chosen.packages())
        assertNull(chosen.ruleProblem(false))
        val route = chosen.change("task" to "route", "route" to "")
        assertNotNull(route.ruleProblem(false))
        assertNull(route.change("route" to "server").ruleProblem(false))
        val routing = chosen.change("task" to "targets", "route" to null, "dns" to "server")
        assertEquals("Choose a connection.", routing.ruleProblem(false))
        assertNull(routing.change("route" to "").ruleProblem(false))
        val website = newRule().change("task" to "site")
        assertNotNull(website.ruleProblem(false))
        assertNull(website.change("domains" to "example.org").ruleProblem(false))
    }

    @Test fun onlyRequestedAndStillSelectedConnectionsAreActivated() {
        val p = initial().profiles.single().toggleLink("current", true)
        val targets = listOf("selected", "backup")
        assertEquals(listOf("current"), p.connectChosen(emptySet(), targets).activeIds)
        val updated = p.connectChosen(setOf("earlier", "selected"), targets)
        assertEquals(listOf("current", "selected"), updated.activeIds)
        assertEquals("block", updated.internet)
    }

    @Test fun builtInDestinationsPrecedeEverySavedVpnAndGroup() {
        val cfg = initial().createVpnFolder("Europe").change("connections" to JSONArray((1..100).map { index ->
            exampleServer().change("id" to "vpn$index", "name" to "Server $index", "group" to "Europe")
        }))
        assertEquals(listOf("default", "direct", "lan", "block", ""), cfg.ruleChoices().keys.take(5))
        assertEquals("Change DNS only", cfg.ruleChoices()[""])
        assertEquals("Regular internet · no VPN", cfg.ruleChoices()["direct"])
        assertEquals(listOf("route", "direct", "lan", "block"), cfg.lookupChoices().keys.take(4))
        assertEquals(listOf("", "direct", "lan"), cfg.failureChoices().keys.take(3))
        assertEquals("Server 100", cfg.accessChoices()["vpn100"])
    }

    @Test fun listPreviewsAreBoundedAndAlternativesAreExplicit() {
        val cfg = initial()
        val p = cfg.profiles.single()
        val rule = newRule().change("apps" to "one two,three\ntwo", "domains" to "first.example, second.example",
            "ips" to (1..2000).joinToString { "2001:db8::${it.toString(16)}" },
            "ports" to "443 8000-8001, 8443", "matchAnyTarget" to true)
        assertEquals(listOf("one", "two", "three"), rule.packages())
        val summary = cfg.rulePreview(rule, "3 apps", p)
        assertTrue(summary.contains("3 apps or from any app to 2 websites or 2000 IP entries"))
        assertEquals("3 port entries", rule.ruleConditions(p, cfg))
        assertFalse(cfg.rulePreview(rule.change("matchAnyTarget" to false), "3 apps", p).contains(" or "))
        assertNotNull(newRule().change("task" to "targets", "route" to "direct").ruleProblem(false))
        assertNotNull(newRule().change("task" to "ip", "ips" to "  , ").ruleProblem(false))
    }

    @Test fun directFallbackAndMissingDnsAreNamedUpFront() {
        val cfg = initial().replace("connections", doc("id" to "vpn", "name" to "Home", "kind" to "wg"))
        val p = cfg.profiles.single().toggleLink("vpn", true).change("route" to "vpn")
        assertTrue(cfg.accessDescription(p).contains("Block if unavailable"))
        assertTrue(cfg.accessDescription(p.change("fallback" to "direct")).contains("without a VPN"))
        assertEquals("Missing DNS server", cfg.ruleDnsDescription(p))
    }

    @Test fun dnsSummaryDistinguishesProviderDirectAndCustomResolvers() {
        val cfg = initial().replace("connections", exampleServer())
        val p = cfg.profiles.single().toggleLink("vpn", true).change("route" to "vpn")
        val chosen = cfg.lookupExplanation(p)
        assertTrue(chosen.contains("Zürich"))
        assertTrue(chosen.contains("Proton VPN"))
        assertEquals("Proton VPN DNS", cfg.ruleDnsDescription(p))
        assertTrue(cfg.lookupExplanation(p.change("dns" to "direct")).contains("outside any VPN"))
        assertTrue(cfg.lookupExplanation(p.change("dns" to "direct", "noDirect" to true)).contains("blocks direct"))
        assertTrue(cfg.lookupExplanation(p.change("route" to "direct", "dns" to "vpn")).contains("Proton VPN"))
        val custom = cfg.lookupExplanation(p.change("resolver" to "192.0.2.8#dns.example.org"))
        assertTrue(custom.contains("Zürich"))
        assertTrue(custom.contains("192.0.2.8"))
        assertFalse(custom.contains("Proton VPN"))
    }
}
