package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class BandwidthModelTest {
    private val cfg = initial()
    private val profile = cfg.profiles.single().withDefault("direct")
    private val draft = newRule().change("route" to "", "task" to "bandwidth")
    private val shared = draft.change("downloadRate" to 1_250_000L, "apps" to "example.reader, example.video")
        .preparedRule("Readers and video")

    @Test fun activityDistinguishesConfiguredLimitsFromActualWaitingAndKeepsRecordedEvidence() {
        val rates = doc("downloadRate" to 1_250_000L, "downloadRule" to "Shared", "trafficPriority" to "high",
            "priorityRule" to "Calls")
        val trace = doc("route" to "direct", "bandwidth" to rates)
        val fields = trace.ruleTraceFields().toMap()
        assertTrue(fields.getValue("Download limit").contains("10 Mbps"))
        assertTrue(fields.getValue("Traffic priority").contains("Calls"))
        assertEquals(fields["Download limit"], trace.previewDecisionFields(cfg, false)["Download limit"])
        val row = HistoryEntry(id = "sample", time = 1L, details = trace.toString())
        assertTrue(row.bandwidthNote().isEmpty())
        rates.put("waitingForBandwidth", true)
        assertTrue(row.copy(details = trace.toString()).bandwidthNote().contains("Waiting"))
        rates.remove("waitingForBandwidth")
        rates.put("uploadWaitMs", 120L)
        val saved = row.copy(details = trace.toString(), status = "closed").metadata(forStorage = true).historyEntry()!!
        assertTrue(saved.bandwidthNote().isNotEmpty())
        val recorded = saved.decisionFields(info = Doc(saved.diagnostics)).toMap()
        assertTrue(recorded.getValue("Bandwidth wait").contains("120 ms"))
        assertTrue(recorded.getValue("Download limit").contains("Shared"))
    }

    @Test fun bandwidthIsAnIndependentActionAndOnlySelectorsNarrowTheRule() {
        assertNotNull(draft.ruleProblem(true))
        val priority = draft.change("trafficPriority" to "normal", "bandwidthRoute" to "direct")
        assertNotNull(priority.ruleProblem(false))
        assertNull(priority.ruleProblem(true))
        val targeted = priority.change("countries" to "DE", "asns" to "AS1234")
        assertNull(targeted.ruleProblem(false))
        assertNull(targeted.change("route" to "default").ruleProblem(false))
        assertNotNull(targeted.change("dns" to "direct").ruleProblem(false))
        val name = targeted.ruleName(cfg, "", profile)
        assertFalse(name.contains("DNS"))
        assertEquals("", targeted.preparedRule(name).getString("route"))
        val combo = shared.change("route" to "direct", "dns" to "block", "uploadRate" to 125,
            "trafficPriority" to "high").withTrafficMetric("download").change("trafficLimit" to "1000000")
        assertNull(combo.ruleProblem(false))
        assertTrue(combo.bandwidthSummary(cfg).contains("10 Mbps"))
        assertTrue(combo.bandwidthSummary(cfg).contains("1 kbps"))
        cfg.withProfile(profile.replace("rules", combo)).checkStructure()
        assertNotNull(combo.change("route" to "block").ruleProblem(false))
    }

    @Test fun importedLimitsCannotBeTruncatedOrSilentlyLoseTheirRouteFilter() {
        fun check(rule: Doc) = cfg.withProfile(profile.replace("rules", rule)).checkStructure()
        check(shared.change("uploadRate" to MAX_BANDWIDTH_RATE, "downloadRate" to 1))
        for ((key, value) in listOf(
            "uploadRate" to -1, "uploadRate" to "42", "uploadRate" to 0, "downloadRate" to 1.5,
            "downloadRate" to MAX_BANDWIDTH_RATE + 1, "UploadRate" to 100, "DownloadRate" to 100,
            "TrafficPriority" to "normal", "trafficPriority" to "medium", "trafficPriority" to 1,
            "bandwidthRoute" to "provider:", "bandwidthRoute" to "lan", "bandwidthRoute" to "group:Missing",
            "BandwidthRoute" to "direct", "bandwidthRoute" to 42, "route" to "block",
        )) assertThrows(IllegalArgumentException::class.java) { check(shared.change(key to value)) }
        assertThrows(IllegalArgumentException::class.java) {
            check(shared.change("downloadRate" to null, "bandwidthRoute" to "direct", "route" to "default"))
        }
    }

    @Test fun priorityRequiresAnEnabledUnexpiredLimitInTheSameProfile() = runBlocking {
        val calls = draft.change("id" to newId(), "trafficPriority" to "high", "apps" to "example.call")
        val upload = shared.change("downloadRate" to null, "uploadRate" to 500, "expires" to 100L)
        val disabled = shared.change("id" to newId(), "enabled" to false)
        val rules = listOf(calls, upload, disabled)
        assertTrue(reviewRules(cfg, profile, rules, now = 99).isEmpty())
        val warning = reviewRules(cfg, profile, rules, now = 100).single()
        assertEquals(RuleCheck.NO_LIMIT, warning.check)
        assertEquals(0, warning.index)
        assertTrue(reviewRules(cfg, profile, rules + shared.change("id" to newId()), now = 100).isEmpty())
        val inactive = listOf(calls.change("enabled" to false), calls.change("id" to newId(), "expires" to 100L))
        assertTrue(reviewRules(cfg, profile, inactive, now = 100).isEmpty())
    }

    @Test fun reviewSeparatesStackedLimitsFromCompetingPrioritiesAndRouting() = runBlocking {
        val vpn = exampleServer().change("id" to newId())
        val settings = cfg.replace("connections", vpn)
        val low = shared.change("id" to newId(), "trafficPriority" to "low", "bandwidthRoute" to "direct")
        val high = low.change("id" to newId(), "trafficPriority" to "high")
        val routed = high.change("id" to newId(), "bandwidthRoute" to vpn.id, "route" to vpn.id)
        val dns = low.change("id" to newId(), "trafficPriority" to null, "bandwidthRoute" to null,
            "downloadRate" to null, "dns" to "direct")
        val upload = shared.change("id" to newId(), "downloadRate" to null, "uploadRate" to 500)
        val rows = listOf(shared, upload, low, routed, high, dns, upload.change("id" to newId()))
        val checks = reviewRules(settings, profile, rows, now = 100)
        assertEquals(listOf(RuleCheck.PRIORITY, RuleCheck.DUPLICATE), checks.map { it.check })
        assertEquals(listOf(2, 1), checks.map { it.earlier })
        fun matching(action: String) = RuleQuery(action = action).filter(rows.withIndex().toList(), profile, 100).map { it.index }
        assertEquals(listOf(0, 1, 2, 3, 4, 6), matching("bandwidth"))
        assertEquals(listOf(5), matching(""))
        assertEquals(listOf(3), matching(vpn.id))
        val conflicting = listOf(high.change("bandwidthRoute" to null), low)
        assertEquals(RuleCheck.PRIORITY, reviewRules(settings, profile, conflicting, 100).single().check)
    }

    @Test fun partialBackupsKeepInactiveTunnelsAndIsolateFolderFilters() {
        val tail = doc("id" to newId(), "name" to "Private", "kind" to "tail")
        val byTunnel = shared.change("bandwidthRoute" to tail.id, "downloadRate" to 5_000_000_000L)
        val byFolder = shared.change("id" to newId(), "bandwidthRoute" to "group:Lab")
        val source = cfg.createVpnFolder("Lab").replace("connections", tail)
            .withProfile(profile.replace("rules", byTunnel).replace("rules", byFolder))
        val catalog = TransferCatalog(source)
        assertEquals(setOf(tail.id), catalog.required(setOf(profile.id)))
        val password = "synthetic bandwidth backup"
        val file = TransferCatalog.open(catalog.exportSettings(password, setOf(profile.id)), password)
        val merged = source.restoreSettings(file, file.all, replace = false)
        val imported = merged.profiles.last().rows("rules")
        assertNotEquals(tail.id, imported.first().text("bandwidthRoute"))
        assertEquals(merged.connections.last().id, imported.first().text("bandwidthRoute"))
        assertEquals(5_000_000_000L, imported.first().getLong("downloadRate"))
        assertEquals("group:Lab (2)", imported.last().text("bandwidthRoute"))
        val renamed = merged.renameVpnGroup("Lab (2)", "Bench")
        val vpn = exampleServer().change("id" to newId(), "group" to "Bench")
        val changed = renamed.replace("connections", vpn).moveToVpnGroup(setOf(vpn.id), "Lab")
        assertFalse(changed.canDeleteVpnFolder("Bench"))
        assertEquals(listOf("group:Lab", "group:Bench"), changed.profiles.map { it.rows("rules").last().text("bandwidthRoute") })
        changed.checkStructure()
    }

    @Test fun restoringARouteFilterNeedsItsOriginalVpnButDoesNotActivateIt() = runBlocking {
        val vpn = exampleServer().change("id" to newId(), "provider" to "Example")
        val filter = shared.change("bandwidthRoute" to vpn.id, "trafficPriority" to "high")
        val settings = cfg.replace("connections", vpn).withProfile(profile)
        val prior = settings.withProfile(profile.replace("rules", filter))
        assertTrue(prior.connectionUse(prior.profiles.single(), vpn).contains("Bandwidth"))
        assertNull(prior.disconnectWarning(prior.profiles.single(), vpn, running = true))
        val missing = prior.removeConnection(vpn)
        missing.checkStructure()
        val savedRule = missing.profiles.single().rows("rules").single()
        assertEquals(vpn.id, savedRule.text("bandwidthRoute"))
        assertNotNull(savedRule.bandwidthRouteProblem(missing))
        assertEquals(RuleCheck.MISSING, reviewRules(missing, profile, listOf(savedRule), 100).single().check)
        val snapshot = prior.snapshotNetwork()
        val target = RestoreTarget(RestoreKind.RULE, profile.id, filter.id)
        assertTrue(planRestore(cfg, snapshot, target).blockers.isNotEmpty())
        val current = settings.withProfile(profile.replace("rules", shared.change("uploadRate" to 1)))
        val changes = snapshotDifferences(current, snapshot).single { it.target == target }
        assertEquals("Unlimited", changes.fields.single { it.label == "Upload limit" }.after)
        assertEquals("High", changes.fields.single { it.label == "Traffic priority" }.after)
        assertEquals(vpn.name, changes.fields.single { it.label == "Bandwidth route" }.after)
        val result = planRestore(current, snapshot, target)
        assertTrue(result.blockers.isEmpty())
        assertTrue(result.proposed.profiles.single().activeIds.isEmpty())
        assertTrue(snapshotDifferences(result.proposed, snapshot).isEmpty())

        val providerRule = filter.change("bandwidthRoute" to "provider:Example")
        val saved = settings.withProfile(profile.replace("rules", providerRule)).snapshotNetwork()
        val disabled = planRestore(settings, saved, target)
        assertTrue(disabled.blockers.isEmpty() && disabled.warnings.isEmpty())
        assertEquals("provider:Example", disabled.proposed.profiles.single().rows("rules").single().text("bandwidthRoute"))
        val changed = settings.replace("connections", vpn.change("id" to newId()))
        assertTrue(planRestore(changed, saved, target).warnings.any { it.contains("Example") })
    }
}
