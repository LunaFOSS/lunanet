package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TrafficConditionsTest {
    private val cfg = initial()
    private val budget = doc("id" to newId(), "name" to "Work plan", "enabled" to true, "block" to false,
        "apps" to "example.work", "period" to "day", "limit" to 1_000_000_000, "warn" to 85)
    private val profile = cfg.profiles.single().withDefault("direct").withBudget(budget)
    private val upload = newRule().withTrafficMetric("upload").change("trafficLimit" to "100000000")
    private val opens = newRule().withTrafficMetric("connections").change("trafficLimit" to "50")

    @Test fun clearingOrChangingMetricsCannotBroadenARuleOrTreatBytesAsConnections() {
        val mobile = upload.change("trafficNetwork" to "mobile")
        assertTrue(mobile.ruleName(cfg, "", profile).contains("Upload ≥ 100 MB · Last hour"))
        assertNull(mobile.ruleProblem(false))
        val count = mobile.withTrafficMetric("connections")
        assertNotNull(count.ruleProblem(false))
        val cleared = count.withTrafficMetric("")
        assertNotNull(cleared.ruleProblem(false))
        assertTrue(trafficConditionFields.none { cleared.has(it) })
        val budgetOnly = mobile.change("budgetId" to budget.id).withTrafficMetric("")
        assertNull(budgetOnly.ruleProblem(false))
        assertTrue(budgetOnly.ruleName(cfg, "", profile).contains("Work plan"))
        assertNotNull(budgetOnly.sharedReferenceProblem(cfg.profiles.single(), cfg))
    }

    @Test fun malformedImportedConditionsCannotDisappearOrChangeMeaning() {
        fun check(rule: Doc) = cfg.withProfile(profile.replace("rules", rule)).checkStructure()
        check(upload)
        for (invalid in listOf(
            upload.change("trafficLimit" to 100), upload.change("trafficLimit" to Long.MAX_VALUE.toString() + "0"),
            upload.change("trafficLimit" to "+100"), upload.change("trafficLimit" to "0"),
            upload.change("trafficMetric" to null), upload.change("trafficWindow" to "week"),
            upload.change("trafficNetwork" to "unknown"), upload.change("TrafficLimit" to "1"),
        )) assertThrows(IllegalArgumentException::class.java) { check(invalid) }
    }

    @Test fun reviewDoesNotHideRulesWithDifferentCountersOrBudgetRequirements() = runBlocking {
        val stop = upload.change("stop" to "match")
        val rules = listOf(stop, upload.change("trafficLimit" to "1"), upload.change("trafficWindow" to "day"),
            upload.change("trafficNetwork" to "metered"), upload.change("budgetId" to budget.id), newRule())
        assertTrue(reviewRules(cfg, profile, rules, now = 100).isEmpty())
        val indexed = rules.withIndex().toList()
        assertEquals(rules.dropLast(1), RuleQuery(scope = RuleScope.USAGE).filter(indexed, profile, 100).map { it.value })
        assertEquals(listOf(rules.last()), RuleQuery(scope = RuleScope.ALL).filter(indexed, profile, 100).map { it.value })
        val paused = profile.withBudget(budget.change("enabled" to false))
        val issue = reviewRules(cfg, paused, rules, now = 100).single()
        assertEquals(budget.id, rules[issue.index].text("budgetId"))
        assertEquals(RuleCheck.IMPOSSIBLE, issue.check)
    }

    @Test fun traceUsesIndependentCountersAndChecksTheBudgetAfterEitherTarget() {
        val rule = upload.change("name" to "Back up later", "budgetId" to budget.id, "apps" to "example.backup",
            "domains" to "backup.example", "matchAnyTarget" to true)
        val other = opens.change("name" to "Pause bursts")
        val configured = profile.replace("rules", rule).replace("rules", other)
        fun trace(bytes: Long, count: Int, spent: Boolean, app: String = "example.reader", domain: String = "backup.example"): Doc {
            val sample = doc("app" to app, "domain" to domain, "ip" to "192.0.2.18", "protocol" to "tcp", "port" to 443,
                "trafficValue" to bytes.toString(), "trafficConnections" to count.toString(), "budgetSpent" to spent,
                "network" to "wifi")
            return Native.app.traceDecision(cfg, configured, doc("network" to "wifi"), sample)
        }
        fun Doc.route() = getJSONObject("decision").text("Route")
        assertEquals("direct", trace(99_999_999, 49, true).route())
        assertEquals("direct", trace(100_000_000, 49, false).route())
        assertEquals("direct", trace(100_000_000, 49, true, domain = "other.example").route())
        assertEquals("block", trace(100_000_000, 49, true, app = "example.backup", domain = "other.example").route())
        val matched = trace(100_000_000, 49, true)
        assertEquals("block", matched.route())
        assertTrue(matched.ruleTraceFields().toMap().getValue("App traffic rule").contains("100 MB"))
        val burst = trace(0, 50, false)
        assertEquals("Pause bursts", burst.getJSONObject("decision").text("Rule"))
        assertTrue(burst.ruleTraceFields().toMap().getValue("App traffic rule").contains("Last minute"))
    }

    @Test fun aBudgetStoppingAnOpenTransferKeepsTheDirectRouteInTheAudit() {
        val info = doc("budgetName" to "Mobile", "budgetBlocked" to true, "budgetSpent" to true)
        val blocked = HistoryEntry("row", 0L, protocol = "tcp", ip = "8.8.8.8", reason = "Data budget",
            status = "blocked", route = "direct", details = info.toString())
        val audit = RouteEvidence()
        assertEquals("", audit.value(blocked, HistoryField.DIRECT_STATE))
        val stopped = blocked.copy(up = 32, down = 70, details = info.change("openMs" to 4).toString())
        assertEquals(DirectState.USED.name, audit.value(stopped, HistoryField.DIRECT_STATE))
        assertTrue(HistoryFilter.DIRECT_PUBLIC.matches(stopped))
        assertTrue(HistoryFilter.BLOCKED.matches(stopped))
        assertEquals("Stopped by budget", stopped.statusLabel)
        val question = blocked.copy(dns = true, up = 56, down = 56)
        assertEquals("", audit.value(question, HistoryField.DIRECT_STATE))
        val sent = question.copy(details = info.change("budgetQuerySent" to true, "dnsResolver" to "8.8.8.8").toString())
        assertEquals(DirectState.USED.name, audit.value(sent, HistoryField.DIRECT_STATE))
        assertTrue(HistoryFilter.DIRECT_PUBLIC.matches(sent))
        assertTrue(info.change("budgetSpent" to false).budgetBlockExplanation().contains("enough"))
    }

    @Test fun recordedEvidenceKeepsBudgetEnforcementSeparateFromOrdinaryRules() {
        val info = doc("budgetName" to "Weekends", "budgetLimit" to 1_000_000_000, "budgetUsed" to 1_001_000_000,
            "budgetSpent" to true, "budgetBlocked" to true)
        val blocked = HistoryEntry("sample", 1_800_000_000_000L, reason = "Data budget", status = "blocked",
            details = info.toString())
        val saved = requireNotNull(blocked.metadata(forStorage = true).historyEntry(diskId = 44))
        val evidence = Doc(saved.diagnostics)
        assertTrue(saved.outcomeExplanation(evidence).contains("Weekends"))
        assertTrue(saved.copy(status = "closed", up = 340).outcomeExplanation(evidence).contains("Weekends"))
        assertTrue(saved.decisionFields(info = evidence).toMap().getValue("Data budget").contains("1 GB"))
        val byRule = saved.copy(reason = "Rule", rule = "Limit streaming")
        val conditional = evidence.change("budgetBlocked" to null)
        assertTrue(byRule.outcomeExplanation(conditional).contains("Limit streaming"))
        assertTrue(byRule.decisionFields(info = conditional).toMap().getValue("Data budget").contains("Exhausted"))
    }
}
