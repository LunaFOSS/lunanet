package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class BudgetModelTest {
    private val base = initial()
    private val apps = doc("id" to newId(), "name" to "Readers", "apps" to "example.reader, example.paper")
    private val profile = base.profiles.single().saveSharedGroup(SharedGroup.APPS, null, apps)
    private val budget = doc("id" to newId(), "name" to "Travel", "network" to "metered", "appGroup" to apps.id,
        "limit" to 5_000_000_000L, "warn" to 85, "block" to true, "enabled" to true, "period" to "month", "day" to 31)
    private val policy = profile.withBudget(budget)
    private val condition = newRule().change("budgetId" to budget.id)
    private val rule = condition.preparedRule(condition.ruleName(base, "", policy))
    private val saved = policy.saveRule(rule, first = true)

    @Test fun renamingAndDisablingKeepRulesBoundAndPreventDeletionOfSharedSettings() {
        val manual = rule.change("id" to newId(), "generatedName" to false)
        val edited = saved.saveRule(manual, first = false)
            .withBudget(budget.change("name" to "Abroad", "enabled" to false))
        val auto = edited.rows("rules").first()
        assertTrue(auto.name.contains("Abroad"))
        assertTrue(rule.name.contains("Travel"))
        assertSame(manual, edited.rows("rules").last())
        assertEquals(budget.id, auto.text("budgetId"))
        assertFalse(edited.rows(BUDGETS).single().optBoolean("enabled"))
        base.withProfile(edited).checkStructure()
        assertThrows(InvalidSettings::class.java) { edited.removeSharedGroup(SharedGroup.APPS, apps.id) }
        assertThrows(InvalidSettings::class.java) { edited.removeBudget(budget.id) }
        val removed = edited.removeRule(auto.id).removeRule(manual.id).removeBudget(budget.id)
            .removeSharedGroup(SharedGroup.APPS, apps.id)
        assertNull(removed.appGroup(apps.id))
        assertNull(removed.budget(budget.id))
    }

    @Test fun invalidImportsCannotWidenAScopeOrResolveAReferenceInAnotherProfile() {
        fun reject(p: Doc) {
            assertThrows(IllegalArgumentException::class.java) { base.withProfile(p).checkStructure() }
        }
        for ((field, value) in listOf(
            "id" to "invalid", "name" to " ", "limit" to 0, "limit" to 1.5, "limit" to "500",
            "day" to 32, "day" to 4_294_967_297L, "period" to "year", "period" to "week",
            "apps" to "example.app", "appGroup" to newId(), "network" to "other", "route" to "block",
            "route" to "group:Missing", "route" to "provider:", "warn" to -1, "warn" to 100,
            "enabled" to "true", "block" to null, "reset" to "invalid", "used" to 123L, "Limit" to 1,
        )) reject(profile.replace(BUDGETS, budget.change(field to value)))
        reject(policy.change(BUDGETS to JSONArray(listOf(budget, budget.change("name" to "Other")))))
        reject(policy.replace(BUDGETS, budget.change("id" to newId(), "name" to "travel")))
        reject(profile.change("Budgets" to JSONArray(listOf(budget))))
        reject(profile.replace("rules", rule.change("budgetId" to null, "BudgetId" to budget.id)))
        val other = saved.copyProfile("Other")
        val both = base.withProfile(saved).withProfile(other)
        both.checkStructure()
        assertThrows(IllegalArgumentException::class.java) {
            both.withProfile(other.without(BUDGETS, budget.id)).checkStructure()
        }
        assertThrows(IllegalArgumentException::class.java) {
            both.withProfile(other.without("appGroups", apps.id)).checkStructure()
        }
    }

    @Test fun selectingAProfileTransfersItsInactiveTunnelAndIsolatesItsFolderAndUsage() {
        val tail = doc("kind" to "tail", "id" to newId(), "name" to "Private")
        val folder = budget.change("id" to newId(), "name" to "Lab", "route" to "group:Lab",
            "period" to "week", "day" to 7, "appGroup" to null, "apps" to "example.one, ?")
        val p = saved.withBudget(budget.change("route" to tail.id, "reset" to newId())).withBudget(folder)
        val cfg = base.replace("connections", tail).createVpnFolder("Lab").withProfile(p)
        val catalog = TransferCatalog(cfg)
        assertEquals(setOf(tail.id), catalog.required(setOf(p.id)))
        val password = "synthetic budget backup"
        val file = TransferCatalog.open(catalog.exportSettings(password, setOf(p.id)), password)
        assertFalse(file.profiles.single().rows(BUDGETS).first().has("reset"))
        val merged = cfg.restoreSettings(file, file.all, replace = false)
        val added = merged.profiles.last()
        assertNotEquals(p.id, added.id)
        assertNotEquals(tail.id, merged.connections.last().id)
        val imported = requireNotNull(added.budget(added.rows("rules").single().text("budgetId")))
        assertEquals(merged.connections.last().id, imported.text("route"))
        assertEquals(apps.name, imported.groupLabel(SharedGroup.APPS, added))
        assertEquals(5_000_000_000L, imported.getLong("limit"))
        assertEquals("group:Lab (2)", added.budget(folder.id)?.text("route"))
        assertFalse(merged.canDeleteVpnFolder("Lab (2)"))
        val renamed = merged.renameVpnGroup("Lab (2)", "Bench")
        assertEquals("group:Bench", renamed.profiles.last().budget(folder.id)?.text("route"))
        assertEquals("group:Lab", renamed.profiles.first().budget(folder.id)?.text("route"))
        val vpn = exampleServer().change("id" to newId(), "group" to "Bench")
        val moved = renamed.replace("connections", vpn).moveToVpnGroup(setOf(vpn.id), "Lab")
        assertFalse(moved.canDeleteVpnFolder("Bench"))
        assertEquals("group:Bench", moved.profiles.last().budget(folder.id)?.text("route"))
        assertFalse(p.copyProfile("Copy").rows(BUDGETS).first().has("reset"))
        moved.checkStructure()
    }

    @Test fun restoresKeepLocalResetsAndExposePolicyChangesWithoutReplayingCounters() {
        val earlier = saved.withBudget(budget.change("reset" to newId()))
        val old = base.withProfile(earlier)
        val snapshot = old.snapshotNetwork()
        val local = newId()
        val current = base.withProfile(saved.withBudget(budget.change("reset" to local, "limit" to 10L)))
        assertFalse(snapshot.profiles.single().rows(BUDGETS).single().has("reset"))
        val target = RestoreTarget(RestoreKind.BUDGET, profile.id, budget.id)
        val changed = snapshotDifferences(current, snapshot).single { it.target == target }
        assertEquals("5 GB", changed.fields.single().after)
        val imported = TransferCatalog(old)
        val plans = listOf(target, RestoreTarget(RestoreKind.PROFILE, profile.id), RestoreTarget(RestoreKind.NETWORK))
        val restored = plans.map { planRestore(current, snapshot, it).proposed } +
            current.restoreSettings(imported, imported.all, replace = true)
        for (settings in restored) {
            val result = settings.profiles.single().rows(BUDGETS).single()
            assertEquals(local, result.text("reset"))
            assertEquals(budget.getLong("limit"), result.getLong("limit"))
            assertTrue(snapshotDifferences(settings, snapshot).isEmpty())
        }
    }

    @Test fun ruleRevisionsTrackBudgetEnforcementAndManualResetsButOnlyDefinitionsAppearInSnapshots() {
        val revisions = RuleRevisions()
        val current = base.withProfile(saved)
        revisions.applied(current, saved, revisions.next(saved))
        val renamed = saved.withBudget(budget.change("name" to "Away"))
        assertEquals(1L, revisions.next(renamed))
        val reset = saved.withBudget(budget.change("reset" to newId()))
        assertEquals(2L, revisions.next(reset))
        assertTrue(snapshotDifferences(current, base.withProfile(reset)).isEmpty())
        val warnOnly = saved.withBudget(budget.change("block" to false))
        assertEquals(2L, revisions.next(warnOnly))
        val changed = snapshotDifferences(current, base.withProfile(warnOnly)).single { it.kind == "Data budget" }
        assertEquals("Off", changed.fields.single().after)
    }

    @Test fun changingTheBillingDayRestartsTheCounterEvenWhenBothDatesFallOnTheEndOfFebruary() {
        val original = budget.change("reset" to newId())
        val active = profile.withBudget(original)
        val narrowed = active.withBudget(budget.change("network" to "mobile"))
        assertEquals(original.text("reset"), narrowed.budget(budget.id)?.text("reset"))
        val rescheduled = active.withBudget(original.change("day" to 30))
        val current = base.withProfile(active)
        val old = base.withProfile(rescheduled)
        val snapshot = old.snapshotNetwork()
        val file = TransferCatalog(old)
        val targets = listOf(RestoreTarget(RestoreKind.BUDGET, profile.id, budget.id),
            RestoreTarget(RestoreKind.PROFILE, profile.id), RestoreTarget(RestoreKind.NETWORK))
        val restored = targets.map {
            val plan = planRestore(current, snapshot, it)
            assertTrue(plan.warnings.isNotEmpty())
            plan.proposed
        }
        for (cfg in restored + old + current.restoreSettings(file, file.all, replace = true)) {
            val revised = cfg.profiles.single().rows(BUDGETS).single()
            assertEquals(30, revised.getInt("day"))
            assertTrue(revised.has("reset"))
            assertNotEquals(original.text("reset"), revised.text("reset"))
        }
    }

    @Test fun aRemovedVpnDoesNotTurnABudgetIntoAnAllRoutesLimit() {
        val vpn = exampleServer().change("id" to newId())
        val cfg = base.replace("connections", vpn).withProfile(profile.withBudget(budget.change("route" to vpn.id)))
        val missing = cfg.removeConnection(vpn)
        missing.checkStructure()
        assertEquals(vpn.id, missing.profiles.single().budget(budget.id)?.text("route"))
        val target = RestoreTarget(RestoreKind.BUDGET, profile.id, budget.id)
        val result = planRestore(base.withProfile(profile), cfg.snapshotNetwork(), target)
        assertTrue(result.blockers.isNotEmpty())
        val file = TransferCatalog(missing)
        val imported = cfg.restoreSettings(file, file.all, replace = false).profiles.last()
        val route = imported.budget(budget.id)?.text("route")
        assertFalse(route.isNullOrEmpty())
        assertNotEquals(vpn.id, route)
    }

    @Test fun selectiveRestoresRequireTheGroupThenTheBudgetBeforeTheRule() {
        val snapshot = base.withProfile(saved).snapshotNetwork()
        val group = RestoreTarget(RestoreKind.GROUP, profile.id, apps.id)
        val allowance = RestoreTarget(RestoreKind.BUDGET, profile.id, budget.id)
        val routing = RestoreTarget(RestoreKind.RULE, profile.id, rule.id)
        assertTrue(planRestore(base, snapshot, allowance).blockers.isNotEmpty())
        val grouped = planRestore(base, snapshot, group).proposed
        assertTrue(planRestore(grouped, snapshot, routing).blockers.isNotEmpty())
        val budgeted = planRestore(grouped, snapshot, allowance).proposed
        assertTrue(planRestore(budgeted, base.snapshotNetwork(), group).blockers.isNotEmpty())
        val renamed = budgeted.updateProfile(profile.id) { it.withBudget(budget.change("name" to "Roaming")) }
        val restored = planRestore(renamed, snapshot, routing)
        assertTrue(restored.warnings.any { it.contains("Roaming") })
        assertTrue(restored.proposed.profiles.single().rows("rules").single().name.contains("Roaming"))
        assertTrue(planRestore(restored.proposed, base.snapshotNetwork(), allowance).blockers.isNotEmpty())
    }
}
