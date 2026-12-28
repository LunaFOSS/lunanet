package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.runBlocking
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
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h700dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class FailureScenarioTest {
    @get:Rule val ui = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication() as NetApplication
    private val primary = newId()
    private val alternate = newId()
    private val base = initial()
    private val profile = base.profiles.first().change("route" to primary, "fallback" to "direct",
        "dns" to "route", "dnsFallback" to alternate, "enabled" to JSONArray(listOf(primary, alternate)))
    private val cfg = base.withProfile(profile)
        .replace("connections", doc("id" to primary, "kind" to "wg", "name" to "Office",
            "dns" to JSONArray(listOf("10.1.0.1"))))
        .replace("connections", doc("id" to alternate, "kind" to "wg", "name" to "Spare",
            "dns" to JSONArray(listOf("10.2.0.1"))))
    private val event = HistoryEntry("one", System.currentTimeMillis() - 1_000, app = "example.reader",
        ip = "192.0.2.8", destPort = 443, protocol = "tcp", network = "wifi", ssid = "Lab", status = "closed")

    @Test fun rulePreviewCombinesDnsTimeoutAndOfflineBackupWithoutForgettingCurrentProtections() = runBlocking {
        val guard = doc("id" to newId(), "name" to "Keep private", "apps" to event.app,
            "enabled" to true, "requirement" to "vpn")
        val proposal = cfg.replace("protections", guard)
        val scenario = FailureScenario(down = setOf(alternate), dns = "primary", network = "mobile", expected = "protected")
        val plan = RulePreviewPlan(cfg, profile, proposal, app.ipDatabases.value, scenario = scenario)
        val query = event.copy(id = "dns", dns = true, destPort = 53, domain = "service.example", protocol = "udp")
        val result = plan.previewRuleDetails(query)
        assertEquals("met", result.text("expectation"))
        assertTrue("failed" in result.values("changes"))
        assertEquals("10.1.0.1", result.getJSONObject("current").getJSONObject("outcome").text("server"))
        val outcome = result.getJSONObject("proposed").getJSONObject("outcome")
        assertEquals(listOf("10.1.0.1"), outcome.values("skipped"))
        assertTrue(outcome.text("route").isEmpty())

        val handoff = RulePreviewPlan(cfg, profile, proposal, app.ipDatabases.value,
            scenario = scenario.copy(down = setOf(primary))).previewRuleDetails(event)
        assertEquals("Keep private", handoff.getJSONObject("proposed").text("protectedBackup"))
        assertFalse("direct" in handoff.values("changes"))
        assertSame(profile, cfg.profiles.single())
    }

    @Test fun localDnsTraceTestsEveryReturnedAddressAgainstTheConnectionPort() {
        val host = "lab.example"
        val rule = newRule().change("name" to "Lab", "domains" to "=$host", "route" to "",
            "dns" to "answer", "answer" to "192.168.8.10, fd00::10")
        val deny = newRule().change("name" to "Block lab port", "ips" to "192.168.8.10", "ports" to "8443")
        val p = profile.withDefault("direct").replace("rules", rule).replace("rules", deny)
        val setup = cfg.withProfile(p)
        val env = doc("network" to "wifi")
        ui.setContent { LunaTheme { Trace(app, setup, p, env, {}, TraceTarget(dnsName = host)) } }
        fun tap(label: String) = ui.onNodeWithText(label).performScrollTo().performClick()
        tap("Connection after DNS")
        val port = ui.onNodeWithText("Destination port").performScrollTo()
        port.performTextReplacement("53")
        ui.onNodeWithText("Run test").assertIsNotEnabled()
        port.performTextReplacement("8443")
        tap("Run test")
        ui.awaitText("After DNS · TCP 8443")
        ui.onNodeWithText("Local DNS answer").performScrollTo().assertIsDisplayed()
        ui.onNode(hasText("192.168.8.10", substring = true) and hasText("Blocked", substring = true))
            .performScrollTo().assertIsDisplayed()
        ui.onNode(hasText("fd00::10", substring = true) and hasText("Direct internet", substring = true))
            .performScrollTo().assertIsDisplayed()
        ui.preview("local-dns-follow-up", dialogWithText("After DNS · TCP 8443"))
    }

    @Test fun dnsSamplesExplainRefusalAndOnlyTryConnectionsForReturnedAnswers() {
        val list = doc("name" to "Test list", "enabled" to true, "text" to "ads.example")
        val p = profile.withDefault("direct").change("cnamePolicy" to "warn", "rebindPolicy" to "block",
            "lists" to JSONArray().put(list))
        val setup = cfg.withProfile(p)
        val env = doc("network" to "wifi", "servers" to JSONArray().put("192.0.2.53"))
        ui.setContent { LunaTheme { Trace(app, setup, p, env, {}, TraceTarget(dnsName = "reader.example")) } }
        fun tap(label: String) = ui.onNodeWithText(label).performScrollTo().performClick()
        tap("Simulate a DNS answer")
        val aliases = ui.onNodeWithText("CNAME targets")
        aliases.performScrollTo().performTextReplacement("edge.example, ads.example")
        val addresses = ui.onNodeWithText("Answer IPs")
        addresses.performScrollTo().performTextReplacement("192.0.2.12 fd00::12")
        tap("Run test")
        ui.awaitText("DNS answer refused")
        ui.onNodeWithText("Direct internet").assertExists()
        ui.onNodeWithText("Warning · ads.example · Test list").assertExists()
        ui.onNodeWithText("Answer refused · fd00::12").assertExists()
        ui.onNodeWithText("After DNS", substring = true).assertDoesNotExist()

        addresses.performScrollTo().performTextReplacement("192.0.2.12")
        ui.onNodeWithText("DNS answer refused").assertDoesNotExist()
        tap("Run test")
        ui.awaitText("After DNS · TCP 443")
        ui.onNodeWithText("The sample answer would be returned to the app.").assertExists()
        aliases.performScrollTo().performTextReplacement("reader.example")
        tap("Run test")
        ui.awaitText("CNAME targets without loops", substring = true)
        ui.onNodeWithText("After DNS · TCP 443").assertDoesNotExist()
    }

    @Test fun aPrimaryTimeoutCanReachAnotherEncryptedResolverOnTheSameVpn() = runBlocking {
        val first = "192.0.2.53#https://dns.example/dns-query"
        val backup = "192.0.2.54#quic://other.example"
        val after = cfg.withProfile(profile.change("dns" to primary, "resolver" to first,
            "dnsFallback" to primary, "backupResolver" to backup))
        val plan = RulePreviewPlan(cfg, profile, after, app.ipDatabases.value, scenario = FailureScenario(servers = setOf(first)))
        val result = plan.previewRuleDetails(event.copy(dns = true, destPort = 53, protocol = "udp", domain = "example.org"))
        val proposed = result.getJSONObject("proposed")
        val outcome = proposed.getJSONObject("outcome")
        assertTrue(outcome.optBoolean("backup"))
        assertEquals(primary, outcome.text("route"))
        assertEquals(backup, outcome.text("server"))
        val fields = proposed.previewDecisionFields(after, true)
        assertTrue(fields.getValue("DNS timeouts").contains("HTTPS"))
        assertTrue(fields.getValue("Selected server").contains("QUIC"))
    }

    @Test fun refusedAnswersKeepTheResolverAndBackupPathInFailurePreviews() = runBlocking {
        val after = cfg.withProfile(profile.change("rebindPolicy" to "block"))
        val scenario = FailureScenario(dns = "primary")
        val plan = RulePreviewPlan(cfg, profile, after, app.ipDatabases.value, scenario = scenario)
        val evidence = doc("at" to event.time, "private" to "10.0.0.42")
        val query = event.copy(dns = true, destPort = 53, domain = "reader.example", protocol = "udp",
            details = doc("dnsEvidence" to evidence).toString())
        val result = plan.previewRuleDetails(query)
        assertTrue("blocked" in result.values("changes"))
        val fields = result.getJSONObject("proposed").previewDecisionFields(after, true)
        assertEquals("DNS answer refused", fields["Test result"])
        assertEquals("Office", fields["DNS route"])
        assertEquals("Spare", fields["Backup DNS route"])
        assertTrue(fields.getValue("Selected server").contains("10.2.0.1"))
    }

    @Test fun simulatedBackupCanBeReviewedAcrossHistoryWithoutChangingTheActiveProfile() {
        ui.waitUntil(10_000) { app.history.state.value.ready && app.settings.value != null }
        app.settings.value = cfg
        app.history.testState.value = HistoryState(ready = true, events = listOf(event))
        ui.setContent { LunaTheme { Trace(app, cfg, profile, doc("network" to "wifi"), {}) } }
        fun tap(label: String) = ui.onNodeWithText(label).performScrollTo().performClick()
        ui.onNodeWithText("IP address").performTextInput(event.ip)
        tap("Simulate failures")
        tap("Disconnected VPNs")
        tap("Office")
        tap("Spare")
        ui.onNodeWithText("Done").performClick()
        tap("Expected result")
        tap("Never go outside a VPN")
        ui.preview("failure-simulation", dialogWithText("Apply to test"))
        tap("Apply to test")
        tap("Run test")
        ui.awaitText("Unexpected result")
        ui.onNodeWithText("Backup · Direct internet").performScrollTo().assertIsDisplayed()
        tap("Compare with History")
        ui.awaitText("New traffic outside the VPN")
        ui.onNode(hasText("Unexpected result") and hasText("1")).performScrollTo().performClick()
        ui.awaitText("1 event")
        ui.onNode(hasText(event.ip, substring = true) and hasClickAction() and !hasSetTextAction()).performClick()
        ui.awaitText("Backup · Direct (no VPN)")
        assertSame(cfg, app.settings.value)
    }
}
