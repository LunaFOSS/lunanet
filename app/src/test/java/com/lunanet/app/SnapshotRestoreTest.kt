package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class SnapshotRestoreTest {
    private val base = initial()
    private val profile = base.profiles.single()
    private val network = RestoreTarget(RestoreKind.NETWORK)
    private val restoreProfile = RestoreTarget(RestoreKind.PROFILE, profile.id)
    private val vpn = exampleServer().change("id" to newId(), "config" to "synthetic", "name" to "Central")
    private val apps = doc("id" to newId(), "name" to "Readers", "apps" to "example.books")
    private val restoreGroup = RestoreTarget(RestoreKind.GROUP, profile.id, apps.id)

    @Test fun restoringAWholeNetworkNeverReattachesARetiredIdentityOrRevertsDeviceControls() {
        val retired = doc("id" to newId(), "kind" to "tail", "name" to "Office", "exit" to "old-exit")
        val kept = retired.change("id" to newId(), "name" to "Personal", "exit" to "my-exit")
        val before = profile.toggleLink(retired.id, true).toggleLink(kept.id, true)
            .change("route" to retired.id, "dnsFallback" to retired.id, "lastTails" to JSONArray(listOf(retired.id, kept.id)))
        val source = base.change("connections" to JSONArray(listOf(retired, kept, vpn)))
            .withProfile(before.change("customPlan" to before.routingChoices())
                .replace("rules", newRule().change("route" to "direct", "fallback" to retired.id, "tunnelId" to retired.id))
                .replace("lists", doc("id" to newId(), "via" to retired.id, "auto" to true)))
        val replacement = retired.change("id" to newId())
        val live = base.change("lock" to true, "blockScreenshots" to true,
            "connections" to JSONArray(listOf(replacement, kept.change("recent" to 117L))))
            .withProfile(profile.withLearningWindows(listOf(LearningWindow("example.books", 10L, 100L))))
        val plan = planRestore(live, source.snapshotNetwork(), network)
        assertTrue(plan.blockers.isEmpty())
        assertTrue(plan.warnings.any { it.contains("Office") })
        val restored = plan.proposed
        val p = restored.profiles.single()
        val id = p.internet
        assertTrue(id !in setOf(retired.id, kept.id, replacement.id))
        assertEquals("", restored.connection(id)?.text("exit"))
        assertEquals("my-exit", restored.connection(kept.id)?.text("exit"))
        assertEquals(117L, restored.connection(kept.id)?.optLong("recent"))
        assertEquals(listOf(kept.id), p.activeIds)
        assertEquals(listOf(kept.id), p.values("lastTails"))
        assertEquals(id, p.text("dnsFallback"))
        assertEquals(id, p.getJSONObject("customPlan").internet)
        assertEquals(listOf(kept.id), p.getJSONObject("customPlan").activeIds)
        assertEquals(id, p.rows("rules").single().text("fallback"))
        assertEquals(id, p.rows("rules").single().text("tunnelId"))
        assertEquals(id, p.rows("lists").single().text("via"))
        assertFalse(p.rows("lists").single().optBoolean("auto"))
        assertEquals("synthetic", restored.connection(vpn.id)?.text("config"))
        assertFalse(plan.warnings.any { it.contains("synthetic") })
        assertTrue(restored.optBoolean("lock") && restored.optBoolean("blockScreenshots"))
        assertEquals(live.profiles.single().learningWindows(), p.learningWindows())
    }

    @Test fun aSameNamedServerCannotSilentlyReplaceAMissingVpnOrAuthorizeItsDirectBackup() {
        val rule = newRule().change("apps" to "example.books", "route" to vpn.id, "fallback" to "direct")
        val source = base.replace("connections", vpn)
            .withProfile(profile.toggleLink(vpn.id, true).replace("rules", rule))
        val current = base.replace("connections", vpn.change("id" to newId()))
        for (target in listOf(restoreProfile, RestoreTarget(RestoreKind.RULE, profile.id, rule.id))) {
            val result = planRestore(current, source.snapshotNetwork(), target)
            assertTrue(result.blockers.any { it.contains("Central") })
            assertSame(current, result.proposed)
        }
        val restored = planRestore(current, source.snapshotNetwork(), network).proposed
        assertEquals(vpn.id, restored.profiles.single().rows("rules").single().internet)
        assertEquals(vpn.id, restored.connections.single().id)
    }

    @Test fun aRouteMissingEvenInTheSnapshotKeepsItsBackupAndWarnsAboutDirectTraffic() {
        val rule = newRule().change("route" to vpn.id, "fallback" to "direct", "apps" to "example.books")
        val source = base.withProfile(profile.replace("rules", rule))
        val plan = planRestore(base, source.snapshotNetwork(), network)
        assertTrue(plan.blockers.isEmpty())
        val restored = plan.proposed.profiles.single().rows("rules").single()
        assertEquals(vpn.id, restored.internet)
        assertEquals("direct", restored.text("fallback"))
        assertTrue(plan.warnings.any { it.contains("unavailable") })
        assertTrue(plan.warnings.any { it.contains("outside the VPN") })
    }

    @Test fun profilesCanBeRestoredOrRemovedWithoutChangingTheDefaultOrManualOverride() {
        val current = base.createAndSwitch("Travel", null)
        val travel = current.profiles.last()
        val target = RestoreTarget(RestoreKind.PROFILE, travel.id)
        val active = current.change("selected" to profile.id, "automatic" to true, "manualProfile" to travel.id)
        for (cfg in listOf(current, active)) {
            assertTrue(planRestore(cfg, base.snapshotNetwork(), target).blockers.isNotEmpty())
        }
        val removed = planRestore(current.switchProfile(profile.id), base.snapshotNetwork(), target).proposed
        assertEquals(listOf(profile.id), removed.profiles.map { it.id })
        val added = planRestore(removed, current.snapshotNetwork(), target).proposed
        assertEquals(profile.id, added.profile(doc()).id)
        assertEquals(travel.id, added.profiles.last().id)
    }

    @Test fun restoringADnsOnlyRuleRecognizesBuiltInsAndChecksStatusAndFolderDependencies() {
        val rule = newRule().change("domains" to "service.example", "route" to "", "dns" to "route",
            "tunnelId" to vpn.id, "tunnelState" to "up")
        val cfg = base.replace("connections", vpn)
        val target = RestoreTarget(RestoreKind.RULE, profile.id, rule.id)
        val source = cfg.withProfile(profile.replace("rules", rule))
        assertTrue(planRestore(cfg, source.snapshotNetwork(), target).blockers.isEmpty())
        assertTrue(planRestore(base, source.snapshotNetwork(), target).blockers.isNotEmpty())
        val byFolder = cfg.createVpnFolder("Work").moveToVpnGroup(setOf(vpn.id), "Work")
            .withProfile(profile.toggleLink(vpn.id, true).replace("rules", rule.change("dns" to "group:Work")))
        val moved = cfg.withProfile(profile.toggleLink(vpn.id, true))
        assertTrue(planRestore(moved, byFolder.snapshotNetwork(), target).blockers.any { it.contains("Work") })
    }

    @Test fun restoringOneRuleUsesItsFolderAndPriorityWithoutReorderingUnrelatedRules() {
        val a = newRule().change("domains" to "a.example")
        val b = newRule().change("domains" to "b.example", "ruleGroup" to "Media")
        val c = newRule().change("domains" to "c.example")
        val extra = newRule().change("domains" to "d.example")
        val source = base.withProfile(profile.createRuleFolder("Media").change("rules" to JSONArray(listOf(a, b, c))))
        val edited = b.withRuleGroup("").change("route" to "direct")
        val current = base.withProfile(profile.change("rules" to JSONArray(listOf(extra, a, c, edited))))
        val target = RestoreTarget(RestoreKind.RULE, profile.id, b.id)
        val restored = planRestore(current, source.snapshotNetwork(), target).proposed.profiles.single()
        assertEquals(listOf(extra.id, a.id, b.id, c.id), restored.rows("rules").map { it.id })
        assertEquals("block", restored.rows("rules")[2].internet)
        assertEquals("Media", restored.rows("rules")[2].ruleGroup)
        assertEquals(listOf("Media"), restored.ruleFolderNames())
        val undoAdd = planRestore(current, source.snapshotNetwork(), target.copy(itemId = extra.id))
        assertEquals(listOf(a.id, c.id, b.id), undoAdd.proposed.profiles.single().rows("rules").map { it.id })
    }

    @Test fun aRequiredGroupMustExistInTheSameProfileBeforeItsRuleCanReturn() {
        val rule = newRule().change("name" to "Block app group “Readers”", "generatedName" to true, "appGroup" to apps.id)
        val source = base.withProfile(profile.replace("appGroups", apps).replace("rules", rule))
        val current = source.createAndSwitch("Other", profile.id).withProfile(profile)
        val target = RestoreTarget(RestoreKind.RULE, profile.id, rule.id)
        val snapshot = source.snapshotNetwork()
        assertTrue(planRestore(current, snapshot, target).blockers.any { it.contains("Readers") })
        val grouped = planRestore(current, snapshot, restoreGroup).proposed
        val renamed = grouped.updateProfile(profile.id) { it.replace("appGroups", apps.change("name" to "Reading")) }
        val result = planRestore(renamed, snapshot, target).proposed
        assertEquals("Block app group “Reading”", result.profiles.first().rows("rules").single().name)
        assertSame(current.profiles.last(), result.profiles.last())
        val blocked = planRestore(result, base.snapshotNetwork(), restoreGroup)
        assertTrue(blocked.blockers.any { it.contains("Reading") })
    }

    @Test fun restoringAnOlderProfileKeepsExplicitAppsAndExclusionsForViewsWhoseGroupGoesAway() {
        val p = profile.replace("appGroups", apps)
        val query = HistoryQuery().withApps(setOf("example.mail"), exclude = true, appGroup = p.activityGroup(apps))
        val view = SavedActivityView(newId(), "Exclude readers", HistorySource.EVENTS, query, alert = ActivityAlert())
        val current = base.withProfile(p).withActivityView(view)
        val plan = planRestore(current, base.snapshotNetwork(), restoreProfile)
        val kept = plan.proposed.activityViews().single()
        assertTrue(plan.warnings.any { it.contains(view.name) })
        assertEquals(view.alert, kept.alert)
        assertTrue(kept.query.excludingApps)
        assertEquals(query.selectedApps, kept.query.selectedApps)
        assertNull(kept.query.appGroup)
    }

    @Test fun restoringMembershipRefreshesViewsAndLeavesFirewallDecisionsBoundToTheirGroup() {
        val grant = doc("id" to newId(), "action" to "allow", "appGroup" to apps.id)
        val p = profile.replace("appGroups", apps).withInteractive(doc("grants" to JSONArray(listOf(grant))))
        val view = SavedActivityView(newId(), "Check readers", HistorySource.EVENTS,
            HistoryQuery(appGroup = p.activityGroup(apps)), alert = ActivityAlert())
        val current = base.withProfile(p).withActivityView(view)
        assertTrue(planRestore(current, base.snapshotNetwork(), restoreGroup).blockers.isNotEmpty())
        val revised = apps.change("apps" to "example.paper")
        val saved = base.withProfile(profile.replace("appGroups", revised))
        val plan = planRestore(current, saved.snapshotNetwork(), restoreGroup)
        val after = plan.proposed.profiles.single()
        val decision = after.interactive.rows("grants").single()
        assertTrue(decision.appliesToApp(after, "example.paper"))
        assertFalse(decision.appliesToApp(after, "example.books"))
        assertEquals(setOf("example.paper"), plan.proposed.activityViews().single().query.selectedApps)
        assertTrue(plan.warnings.any { it.contains(view.name) })
    }

    @Test fun restoredListUpdatesOnlyResumeForPreviouslyAuthorizedSourcesAndRoutes() {
        val list = doc("id" to newId(), "url" to "https://filter.example/list", "enabled" to true,
            "via" to vpn.id, "auto" to true)
        val p = profile.toggleLink(vpn.id, true).replace("lists", list)
        val cfg = base.replace("connections", vpn).withProfile(p)
        for (prior in listOf(list, list.change("url" to "https://other.example"), list.change("via" to "direct"),
            list.change("auto" to false))) {
            val current = cfg.withProfile(p.replace("lists", prior))
            val restored = planRestore(current, cfg.snapshotNetwork(), restoreProfile)
            assertTrue(restored.blockers.isEmpty())
            assertEquals(prior === list, restored.proposed.profiles.single().rows("lists").single().optBoolean("auto"))
        }
        val replacement = cfg.replace("connections", vpn.change("config" to "different"))
        val full = planRestore(replacement, cfg.snapshotNetwork(), network)
        assertFalse(full.proposed.profiles.single().rows("lists").single().optBoolean("auto"))
    }
}
