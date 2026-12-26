package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class RuleFolderModelTest {
    private val first = newRule().change("domains" to "home.example", "route" to "group:Work",
        "dns" to "group:Work", "fallback" to "block", "ruleGroup" to "Work")
    private val second = newRule().change("domains" to "*.example", "enabled" to false)
    private val third = newRule().change("apps" to "org.mozilla.firefox", "ruleGroup" to "Personal")
    private val grouped = initial().profiles.single().createRuleFolder("Work").createRuleFolder("Personal")
        .change("rules" to JSONArray(listOf(first, second, third)))

    @Test fun priorityMovesRejectStaleOrderOrChangedRulesAndPreserveFolderMembership() {
        val rules = grouped.rows("rules")
        val moved = grouped.moveRule(rules, 2, 0)
        assertEquals(listOf(third, first, second), moved.rows("rules"))
        assertEquals(grouped.ruleFolderNames(), moved.ruleFolderNames())
        assertEquals(listOf(first, second, third), grouped.rows("rules"))
        assertThrows(InvalidSettings::class.java) { moved.moveRule(rules, 0, 1) }
        assertThrows(InvalidSettings::class.java) { grouped.removeRule(first.id).moveRule(rules, 1, 0) }
        val edited = grouped.saveRule(second.change("enabled" to true), first = false)
        assertThrows(InvalidSettings::class.java) { edited.moveRule(rules, 0, 2) }
    }

    @Test fun filtersMatchTheSelectedFieldAndAppIdentity() {
        val query = RuleQuery(status = RuleStatus.DISABLED, action = "block", scope = RuleScope.DOMAINS,
            folder = "", app = "example.client")
        val match = second.change("apps" to "example.reader, example.client", "expires" to 100L)
        val enabled = match.change("enabled" to true)
        val dnsOnly = newRule().change("route" to "", "dns" to "direct")
        val rules = listOf(
            match.change("route" to "direct", "dns" to "block"),
            match.withRuleGroup("Work"),
            match.change("apps" to "example.client2"),
            enabled,
            match.change("domains" to ""),
            match,
            dnsOnly,
        ).withIndex().toList()
        fun RuleQuery.matches(now: Long) = filter(rules, grouped, now).map { it.value }
        assertEquals(listOf(match), query.matches(90))
        val expired = query.copy(status = RuleStatus.EXPIRED)
        assertTrue(expired.matches(99).isEmpty())
        assertEquals(listOf(enabled, match), expired.matches(100))
        assertEquals(listOf(dnsOnly), RuleQuery(action = "").matches(90))
    }

    @Test fun bulkMovesRenameAndRemovalKeepPriorityAndVpnTargets() {
        val moved = grouped.groupRules(setOf(third.id, first.id), "  Browsers  ")
        assertEquals(listOf("Browsers", "Personal", "Work"), moved.ruleFolderNames())
        assertEquals(listOf("Browsers", "", "Browsers"), moved.rows("rules").map { it.ruleGroup })
        val renamed = moved.renameRuleFolder("Browsers", "Sites")
        assertEquals(listOf("Sites", "", "Sites"), renamed.rows("rules").map { it.ruleGroup })
        val cleared = renamed.removeRuleFolder("Sites")
        assertEquals(listOf("Personal", "Work"), cleared.ruleFolderNames())
        assertEquals(listOf(first.id, second.id, third.id), cleared.rows("rules").map { it.id })
        assertTrue(cleared.rows("rules").all { it.ruleGroup.isEmpty() })
        val restored = cleared.groupRules(setOf(first.id), "Work").renameRuleFolder("Work", "Office")
        val renamedRule = restored.rows("rules").first()
        assertEquals("Office", renamedRule.ruleGroup)
        assertEquals("group:Work", renamedRule.text("route"))
        assertEquals("group:Work", renamedRule.text("dns"))
        assertEquals("block", renamedRule.text("fallback"))
        assertEquals(listOf("Personal", "Work"), grouped.ruleFolderNames())
    }

    @Test fun editorKeepsFoldersAfterMovingOrDeletingLastMember() {
        val edited = grouped.saveRule(third.withRuleGroup("Streaming"), first = true)
        assertEquals(listOf(first.id, second.id, third.id), edited.rows("rules").map { it.id })
        assertEquals(listOf("Personal", "Streaming", "Work"), edited.ruleFolderNames())
        val removed = grouped.removeRule(first.id)
        assertEquals(listOf("Personal", "Work"), removed.ruleFolderNames())
        assertEquals(listOf(second.id, third.id), removed.rows("rules").map { it.id })
        val added = newRule().withRuleGroup("Work")
        val result = removed.saveRule(added, first = true).groupRules(setOf(third.id), "")
        assertEquals(listOf(added.id, second.id, third.id), result.rows("rules").map { it.id })
        assertEquals(listOf("Work", "", ""), result.rows("rules").map { it.ruleGroup })
        assertEquals(listOf("Personal", "Work"), result.ruleFolderNames())
    }

    @Test fun profileCopiesAndBackupsKeepEmptyFoldersIndependent() {
        val base = initial()
        val personal = base.profiles.single().createRuleFolder("  Travel  ").createRuleFolder("Work")
        assertTrue(personal.rows("rules").isEmpty())
        val cfg = base.withProfile(personal).createAndSwitch("Office", personal.id)
        val copy = cfg.profile(doc())
        assertEquals(personal.ruleFolderNames(), copy.ruleFolderNames())
        val changed = cfg.withProfile(copy.renameRuleFolder("Work", "Clients").removeRuleFolder("Travel")
            .saveRule(first.withRuleGroup("Clients").change("stop" to "match"), first = false))
        val password = "a test backup password"
        val file = TransferCatalog.open(TransferCatalog(changed).exportSettings(password), password)
        val restored = initial().restoreSettings(file, file.all, replace = true)
        val source = restored.profiles.single { it.id == personal.id }
        assertEquals(listOf("Travel", "Work"), source.ruleFolderNames())
        assertTrue(source.rows("rules").isEmpty())
        assertEquals(listOf("Clients"), restored.profile(doc()).ruleFolderNames())
        assertEquals("Clients", restored.profile(doc()).rows("rules").single().ruleGroup)
        assertEquals("match", restored.profile(doc()).rows("rules").single().text("stop"))
        assertTrue(restored.createAndSwitch("New", null).profile(doc()).ruleFolderNames().isEmpty())
    }

    @Test fun reservedNamesDuplicatesAndStaleMovesAreRejected() {
        val profile = grouped.createRuleFolder("Empty")
        for (name in listOf("", " ", " Ungrouped ", "uNGROUPED", "Work", " work ", "eMpTy")) {
            assertNotNull(profile.ruleFolderNameError("", name))
            assertThrows(InvalidSettings::class.java) { profile.createRuleFolder(name) }
            assertThrows(InvalidSettings::class.java) { profile.renameRuleFolder("Personal", name) }
        }
        assertEquals("WORK", profile.renameRuleFolder("Work", "WORK").rows("rules").first().ruleGroup)
        assertThrows(InvalidSettings::class.java) { profile.groupRules(setOf(first.id, "missing"), "Empty") }
        assertThrows(InvalidSettings::class.java) { profile.groupRules(setOf(second.id), "empty") }
        assertThrows(InvalidSettings::class.java) { profile.saveRule(second.withRuleGroup("work"), first = false) }
        assertThrows(InvalidSettings::class.java) { profile.removeRuleFolder("Missing") }
        assertThrows(InvalidSettings::class.java) { profile.renameRuleFolder("Missing", "Office") }
    }
}
