package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class DestinationTargetsTest {
    private val cfg = initial()
    private val group = doc("id" to newId(), "name" to "Services", "domains" to "example.test", "ips" to "192.0.2.0/24")
    private val profile = cfg.profiles.single().saveSharedGroup(SharedGroup.DESTINATIONS, null, group)

    @Test fun changesReachRulesAcrossFoldersWithoutReorderingOrRetargeting() {
        val first = newRule().change("destinationGroup" to group.id, "generatedName" to true,
            "name" to "Block group “Services”").withRuleGroup("Games")
        val second = newRule().change("destinationGroup" to group.id, "name" to "My choice",
            "route" to "direct").withRuleGroup("Work")
        val before = profile.saveRule(first, false).saveRule(second, false)
        val renamed = group.change("name" to "Sites", "ips" to "192.0.2.1")
        val after = before.saveSharedGroup(SharedGroup.DESTINATIONS, group, renamed)
        val rules = after.rows("rules")
        assertEquals(listOf(first.id, second.id), rules.map { it.id })
        assertEquals(listOf("Games", "Work"), rules.map { it.ruleGroup })
        assertEquals(listOf("Block group “Sites”", "My choice"), rules.map { it.name })
        assertTrue(rules.all { after.sharedGroup(SharedGroup.DESTINATIONS, it.text("destinationGroup")) === renamed })
        assertTrue(rules.all { cfg.rulePreview(it, "", after).contains("Sites") })
        val indexed = rules.withIndex().toList()
        for (scope in listOf(RuleScope.GROUPS, RuleScope.DOMAINS, RuleScope.IPS)) {
            assertEquals(indexed, RuleQuery(scope = scope).filter(indexed, after, 0L))
        }
        assertTrue(RuleQuery(scope = RuleScope.ALL).filter(indexed, after, 0L).isEmpty())
        assertNull(first.ruleProblem(false))
        assertSame(group, before.sharedGroup(SharedGroup.DESTINATIONS, group.id))
        assertThrows(InvalidSettings::class.java) { after.saveSharedGroup(SharedGroup.DESTINATIONS, group, group) }
        assertThrows(InvalidSettings::class.java) { after.removeSharedGroup(SharedGroup.DESTINATIONS, group.id) }
        assertThrows(InvalidSettings::class.java) { after.saveSharedGroup(SharedGroup.DESTINATIONS, null, renamed.change("id" to newId())) }
    }

    @Test fun grantsKeepGroupsAliveAndCopiesKeepReferencesInTheRightProfile() {
        val scope = doc("app" to "example.app", "destinationGroup" to group.id)
        val decision = profile.withInteractive(Doc().withGrant(scope, "allow", newId()))
        assertThrows(InvalidSettings::class.java) { decision.removeSharedGroup(SharedGroup.DESTINATIONS, group.id) }
        val catalog = TransferCatalog(cfg.withProfile(decision))
        val restored = cfg.restoreSettings(catalog, catalog.network, replace = false).profiles.last()
        restored.checkSharedGroups()
        val ref = restored.interactive.rows("grants").single().text("destinationGroup")
        assertEquals(group.name, restored.sharedGroup(SharedGroup.DESTINATIONS, ref)?.name)
        assertThrows(IllegalArgumentException::class.java) {
            restored.without("destinationGroups", ref).checkSharedGroups()
        }
        assertTrue(profile.removeSharedGroup(SharedGroup.DESTINATIONS, group.id).rows("destinationGroups").isEmpty())
    }

    @Test fun networkNumbersAndOperatorNamesRespectPunctuationAndBoundaries() {
        val rule = newRule().change("asns" to "AS13335, 13335\nAs4000000001 ?", "operators" to "Example, Inc.\nEXAMPLE, INC.")
        assertEquals(listOf("13335", "4000000001", "?"), rule.networkNumbers())
        assertEquals(listOf("Example, Inc."), rule.operatorNames())
        assertNull(rule.ruleProblem(false))
        val indexed = listOf(IndexedValue(0, rule))
        assertEquals(indexed, RuleQuery(scope = RuleScope.OPERATORS).filter(indexed, profile, 0L))
        assertTrue(RuleQuery(scope = RuleScope.ALL).filter(indexed, profile, 0L).isEmpty())
        for (bad in listOf("AS", "AS?", "+12", "0", "AS4294967296", ", ,", "Example")) {
            assertNotNull(bad, rule.change("asns" to bad).ruleProblem(false))
        }
        assertNotNull(rule.change("dns" to "direct").ruleProblem(false))
        assertNotNull(rule.change("route" to "", "dns" to "route").ruleProblem(false))
        assertTrue(profile.saveRule(rule, true).needsOperators())
        assertFalse(profile.saveRule(rule.change("enabled" to false), true).needsOperators())
        assertTrue(cfg.rulePreview(rule, "", profile).contains("Example, Inc."))
    }

    @Test fun reviewComparesWholeGroupsAndCanonicalNetworkLists() = runBlocking {
        val first = newRule().change("asns" to "AS123, 99", "operators" to "A, B\nC", "destinationGroup" to group.id)
        val duplicate = first.change("id" to newId(), "asns" to "99,123", "operators" to "c\na, b")
        val different = first.change("id" to newId(), "operators" to "A\nB\nC")
        val findings = reviewRules(cfg, profile, listOf(first, duplicate, different), now = 0L)
        assertEquals(listOf(1), findings.filter { it.check == RuleCheck.DUPLICATE }.map { it.index })
    }
}
