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
    @Test fun speedInputsKeepExactBytesAndRejectFractionalBytesAndOverflow() {
        assertEquals(187_500L, speedBytes("1.5", "Mbps"))
        assertEquals(1_500_000L, speedBytes("1,5", "MB/s"))
        assertEquals(1L, speedBytes("0.000008", "Mbps"))
        assertEquals(MAX_BANDWIDTH_RATE, speedBytes("8000000", "Mbps"))
        assertNull(speedBytes("0.000001", "Mbps"))
        assertNull(speedBytes("8000000.000008", "Mbps"))
        assertNull(speedBytes("9999999999999999999", "MB/s"))
        assertNull(speedBytes("1e6", "B/s"))
        assertNull(speedBytes("0", "B/s"))
    }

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
        assertEquals(listOf("current"), p.connectChosen(emptyMap(), targets).activeIds)
        val updated = p.connectChosen(mapOf("earlier" to 5, "selected" to 12), targets)
        assertEquals(listOf("current", "selected"), updated.activeIds)
        assertEquals(12, updated.onDemandMinutes("selected"))
        assertEquals(0, updated.savedIdleMinutes("earlier"))
        assertEquals("block", updated.internet)
    }

    @Test fun changingRoutesKeepsOnlyCompatibleBackupsAndClearsBypassWithoutAnAction() {
        val local = newRule().change("route" to "lan", "fallback" to TAIL_BACKUP, "bypass" to true)
        assertEquals(TAIL_BACKUP, local.withRuleRoute("direct").text("fallback"))
        assertEquals("", local.withRuleRoute("vpn").text("fallback"))
        val named = local.change("fallback" to "home")
        assertEquals("home", named.withRuleRoute("vpn").text("fallback"))
        for (route in listOf("home", "default", "block", "")) {
            assertEquals("", named.withRuleRoute(route).text("fallback"))
        }
        assertFalse(named.withRuleRoute("").optBoolean("bypass"))
    }

    @Test fun switchingBetweenCustomAndLocalDnsClearsTheIncompatibleFields() {
        val remote = newRule().change("route" to "", "domains" to "=nas.home", "dns" to "route",
            "resolver" to "192.168.1.1", "dnsNoFallback" to true)
        val local = remote.withDnsChoice(LOCAL_ANSWER)
        assertNotNull(local.ruleProblem(false))
        val saved = local.change("answer" to "192.168.1.40 fd00::40").preparedRule("My NAS")
        assertFalse(saved.has("resolver"))
        assertFalse(saved.has("dnsNoFallback"))
        assertNull(saved.ruleProblem(false))
        assertFalse(saved.withDnsChoice("direct").has("answer"))
        assertNotNull(saved.change("apps" to "example.news", "matchAnyTarget" to true).ruleProblem(false))
        assertNotNull(saved.change("ips" to "192.168.1.0/24").ruleProblem(false))
    }

    @Test fun localAnswersCheckTheAddressBytesAndNeverAcceptPortsOrTheVpnInterface() {
        val rule = newRule().change("route" to "", "domains" to "=nas.home", "dns" to LOCAL_ANSWER)
        for (value in listOf("192.168.1.42:8080", "::ffff:192.168.1.42", "fe80::4%3", "0.0.0.0",
            "fd91:7573:0001:0:0:0:0:1", "fd00::1, fd00:0:0:0:0:0:0:1", "::1", "224.0.0.1", "255.255.255.255")) {
            assertNotNull(value, rule.change("answer" to value).ruleProblem(false))
        }
        assertNull(rule.change("answer" to "2001:db8::a").ruleProblem(false))
        assertNotNull(rule.change("route" to "lan", "answer" to "2001:db8::a").ruleProblem(false))
        assertNull(rule.change("route" to "lan", "answer" to "192.168.1.42, fd00::a").ruleProblem(false))
    }

    @Test fun builtInDestinationsPrecedeEverySavedVpnAndGroup() {
        val cfg = initial().createVpnFolder("Europe").change("connections" to JSONArray((1..100).map { index ->
            exampleServer().change("id" to "vpn$index", "name" to "Server $index", "group" to "Europe")
        }))
        assertEquals(listOf("default", "direct", "lan", "block", ""), cfg.ruleChoices().keys.take(5))
        assertEquals("Keep existing routing rules", cfg.ruleChoices()[""])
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
