package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class RuleReviewTest {
    private val cfg = initial().replace("connections", exampleServer())
    private val profile = cfg.profiles.single().change("route" to "vpn")
    private val app = newRule().change("apps" to "example.reader", "route" to "direct")
    private val deny = newRule().change("apps" to "example.reader", "ips" to "192.0.2.1")

    private fun findings(vararg rules: Doc, p: Doc = profile) = runBlocking {
        reviewRules(cfg, p, rules.toList(), now = 100)
    }

    @Test fun skipsNeedProofIncludingTargetModeStopTypeAndLifetime() {
        val stop = app.change("stop" to "match")
        fun skipped(earlier: Doc, later: Doc = deny) = findings(earlier, later).any { it.check == RuleCheck.SKIPPED }
        assertTrue(skipped(stop))
        assertTrue(skipped(newRule().change("stop" to "match")))
        assertFalse(skipped(stop, deny.change("matchAnyTarget" to true)))
        assertFalse(skipped(stop.change("enabled" to false)))
        assertFalse(skipped(stop.change("expires" to 100)))
        assertFalse(skipped(stop.change("expires" to 150)))
        assertTrue(skipped(stop.change("expires" to 150), deny.change("expires" to 120)))
        assertFalse(skipped(stop.change("network" to "wifi")))
        val onWifi = stop.change("network" to "wifi")
        assertFalse(skipped(onWifi, app.change("network" to "wifi", "stop" to "miss")))
        assertFalse(skipped(onWifi.change("stop" to "miss"), app.change("network" to "wifi")))
    }

    @Test fun sameScopeLooksThroughNamesFoldersAndListOrderButHonorsIndependentActions() {
        val first = app.change("domains" to "news.example, ads.example", "dns" to "vpn")
        val second = first.change("name" to "Other", "domains" to "ADS.example news.example").withRuleGroup("Work")
        fun checks(other: Doc) = findings(first, other).filter { it.index == 1 }.map { it.check }
        assertEquals(listOf(RuleCheck.DUPLICATE), checks(second))
        assertEquals(listOf(RuleCheck.ROUTES, RuleCheck.DNS), checks(second.change("route" to "vpn", "dns" to "direct")))
        assertTrue(checks(second.change("route" to "vpn", "network" to "wifi")).isEmpty())
        assertTrue(checks(second.change("bypass" to true)).isEmpty())
        assertTrue(checks(second.change("enabled" to false)).isEmpty())
        assertTrue(checks(second.change("expires" to 100)).isEmpty())
    }

    @Test fun referencesAreCheckedIndependentlyAndDirectProtectionIsRespected() {
        val backup = app.change("route" to "vpn", "fallback" to "direct")
        assertEquals(RuleCheck.DIRECT, findings(backup).single().check)
        assertTrue(findings(backup, p = profile.change("noDirect" to true)).isEmpty())
        assertTrue(findings(backup, p = profile.change("route" to "direct")).isEmpty())
        assertEquals(RuleCheck.MISSING, findings(backup.change("fallback" to "missing")).single().check)
        assertEquals(RuleCheck.MISSING, findings(deny.change("route" to "default", "dns" to "missing")).single().check)
        assertEquals(RuleCheck.IMPOSSIBLE, findings(deny.change("network" to "mobile", "ssid" to "Home")).single().check)
        assertEquals(RuleCheck.REDUNDANT, findings(deny.change("domains" to "site.example, =ads.site.example")).single().check)
        assertTrue(findings(deny.change("domains" to "site.example, othersite.example")).isEmpty())
    }

    @Test fun dnsCanBePinnedSeparatelyOrFollowTheChosenRoute() {
        val route = app.change("route" to "default")
        assertTrue(findings(route.change("dns" to "route")).isEmpty())
        assertTrue(findings(route.change("dns" to "vpn")).isEmpty())
        val separate = route.change("dns" to "direct")
        assertEquals(listOf(RuleCheck.DIRECT, RuleCheck.SEPARATE_DNS), findings(separate).map { it.check })
        assertTrue(findings(separate, p = profile.change("noDirect" to true)).isEmpty())
    }

    @Test fun localAnswersAndDnsBackupPoliciesAreIndependentReviewChoices() {
        val home = newRule().change("route" to "", "domains" to "=nas.home", "dns" to LOCAL_ANSWER,
            "answer" to "192.168.1.40", "ssid" to "Home")
        val away = home.change("answer" to "100.64.0.40")
        assertTrue(findings(home, away.change("ssid" to "Away")).isEmpty())
        assertEquals(RuleCheck.DNS, findings(home, away).single().check)
        val remote = home.withDnsChoice("vpn")
        assertEquals(RuleCheck.DNS, findings(remote, remote.change("dnsNoFallback" to true)).single().check)
        val rules = listOf(home, away.change("route" to "vpn"), remote).withIndex().toList()
        assertEquals(listOf(0, 1), RuleQuery(action = LOCAL_ANSWER).filter(rules, profile, 100).map { it.index })
    }
}
