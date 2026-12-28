package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ServerSelectionModelTest {
    private val first = exampleServer().change("id" to newId(), "group" to "Travel")
    private val spare = first.change("id" to newId(), "name" to "Spare")
    private val other = first.change("id" to newId(), "name" to "Home", "group" to null)
    private val cfg = initial().createVpnFolder("Travel")
        .replace("connections", first).replace("connections", spare).replace("connections", other)
    private val profile = cfg.profiles.single().toggleLink(first.id, true).withDefault(first.id)
    private val folder = "group:Travel"
    private val provider = "provider:" + first.text("provider")
    private val weighted = ServerSelection("weighted", "app", 15, "session", mapOf(spare.id to 4), includeWaiting = true)

    @Test fun profileCopiesRemapDormantWeightsAndFolderOverridesWithoutMergingPools() {
        val p = weighted.applyTo(profile)
            .withPoolSelection(provider, ServerSelection())
            .withPoolSelection(folder, weighted.copy(rotation = "interval"))
        val catalog = TransferCatalog(cfg.withProfile(p))
        assertEquals(setOf(first.id, spare.id), catalog.required(setOf(p.id)))
        val merged = cfg.restoreSettings(catalog, setOf(p.id), replace = false)
        val copied = merged.profiles.last()
        val (main, backup) = merged.connections.takeLast(2)
        assertEquals("Travel (2)", main.vpnGroup)
        assertEquals(listOf(main.id), copied.activeIds)
        val remapped = weighted.copy(weights = mapOf(backup.id to 4))
        assertEquals(remapped, copied.serverSelection)
        assertEquals(remapped.copy(rotation = "interval"), copied.selectionFor("group:Travel (2)"))
        assertFalse(folder in copied.poolSelections)
        assertEquals(ServerSelection(), copied.selectionFor(provider))
        assertEquals(remapped, copied.withPoolSelection(provider, null).selectionFor(provider))
    }

    @Test fun customRuleWeightsSurvivePartialTransferAndDropUnrelatedServers() {
        val rule = newRule().change("name" to "Reading", "route" to folder, "apps" to "example.reader",
            "serverSelection" to weighted.encode())
        val p = profile.replace("rules", rule)
        val catalog = TransferCatalog(cfg.withProfile(p))
        assertEquals(setOf(first.id, spare.id), catalog.required(setOf(p.id)))
        val merged = cfg.restoreSettings(catalog, setOf(p.id), replace = false)
        val copied = merged.profiles.last().rows("rules").single()
        val backup = merged.connections.last()
        assertEquals(weighted.copy(weights = mapOf(backup.id to 4)), copied.selectionOverride)
        assertEquals("group:Travel (2)", copied.text("route"))
        val removed = merged.removeConnection(backup)
        removed.checkStructure()
        assertEquals(weighted.copy(weights = emptyMap()), removed.profiles.last().rows("rules").single().selectionOverride)
        val current = cfg.withProfile(p)
        val moved = current.moveToVpnGroup(setOf(spare.id), "")
        moved.checkStructure()
        assertEquals(setOf(first.id), TransferCatalog(moved).required(setOf(p.id)))
        val target = RestoreTarget(RestoreKind.RULE, p.id, rule.id)
        assertTrue(planRestore(moved, current.snapshotNetwork(), target).blockers.isNotEmpty())
        val overlap = p.replace("rules", rule.change("dns" to provider))
        val otherPool = cfg.withProfile(overlap).moveToVpnGroup(setOf(spare.id), "")
        assertEquals(weighted, otherPool.profiles.single().rows("rules").single().selectionOverride)
        assertEquals(weighted, rule.selectionOverride)
    }

    @Test fun ruleOverridesCanExplicitlyResetTheFolderStrategyAndAppearInPreviewsAndSnapshots() {
        val rule = newRule().change("name" to "News", "route" to first.id, "fallback" to "default", "dns" to provider)
        val p = profile.withDefault(folder).withPoolSelection(folder, weighted).replace("rules", rule)
        assertEquals(setOf(folder, provider), rule.rulePools(p))
        val changed = rule.change("serverSelection" to ServerSelection().encode()).preparedRule("News")
        val next = p.replace("rules", changed)
        val detail = doc("route" to first.id, "fallback" to folder, "selectionRule" to rule.id)
        assertTrue(detail.previewDecisionFields(cfg, false, next).getValue("Backup strategy").contains("Balanced"))
        assertFalse(detail.previewDecisionFields(cfg, true, next).getValue("Backup strategy").contains("Rule override"))
        val old = cfg.withProfile(p).snapshotNetwork()
        val current = cfg.withProfile(next)
        val target = RestoreTarget(RestoreKind.RULE, p.id, rule.id)
        val change = snapshotDifferences(old, current.snapshotNetwork()).single { it.target == target }
        assertTrue(change.fields.any { it.label == "Server selection" && it.after.contains("Balanced") })
        val restored = planRestore(current, old, target).proposed.profiles.single()
        assertNull(restored.rows("rules").single().selectionOverride)
        assertNull(changed.withRuleRoute("block").preparedRule("News").selectionOverride)
    }

    @Test fun duplicatedRulesCanCustomizeChainsInTheDefaultFolderWithoutEditingTheOriginal() {
        val chain = doc("id" to newId(), "kind" to "wg", "group" to "Travel", "name" to "Scenic")
        val library = cfg.withWireChain(chain, listOf(spare.id, other.id))
        val p = profile.toggleLink(chain.id, true).withDefault(folder).change("fallback" to provider)
        val preferences = weighted.copy(weights = mapOf(chain.id to 3))
        val rule = newRule().change("route" to "direct", "fallback" to "default", "serverSelection" to preferences.encode())
        val copy = rule.duplicateRule().preparedRule("Copy")
        assertNotEquals(rule.id, copy.id)
        assertEquals(setOf(folder), copy.rulePools(p))
        assertEquals(setOf(folder, provider), copy.withRuleRoute("default").rulePools(p))
        assertTrue(copy.rulePools(p, device = true).isEmpty())
        assertNull(copy.preparedRule("Copy", deviceTarget = true).selectionOverride)
        assertEquals(preferences, copy.selectionOverride)
        assertTrue(library.selectedServerGroups(p).getValue(folder).contains("2 selected"))
        val edited = copy.change("serverSelection" to null).preparedRule("Edited copy")
        assertNull(edited.selectionOverride)
        assertEquals(preferences, rule.selectionOverride)
    }

    @Test fun renamesMovesAndRemovalsOnlyChangeTheAffectedWeights() {
        val p = weighted.applyTo(profile).withPoolSelection(provider, weighted).withPoolSelection(folder, weighted)
        val settings = cfg.withProfile(p).withProfile(p.copyProfile("Work"))
        val renamed = settings.renameVpnGroup("Travel", "Trips")
        val moved = renamed.moveToVpnGroup(setOf(spare.id), "")
        val removed = moved.removeConnection(requireNotNull(moved.connection(spare.id)))
        removed.checkStructure()
        for (copy in moved.profiles) {
            assertFalse(folder in copy.poolSelections)
            assertEquals(weighted.copy(weights = emptyMap()), copy.selectionFor("group:Trips"))
            assertEquals(weighted, copy.selectionFor(provider))
            assertEquals(weighted, copy.serverSelection)
        }
        for (copy in removed.profiles) {
            assertTrue(copy.serverSelection.weights.isEmpty())
            assertTrue(copy.selectionFor(provider).weights.isEmpty())
        }
        assertEquals(weighted, p.selectionFor(folder))
        val deleted = moved.moveToVpnGroup(setOf(first.id), "").deleteVpnFolder("Trips")
        deleted.checkStructure()
        assertTrue(deleted.profiles.none { "group:Trips" in it.poolSelections })
    }

    @Test fun snapshotsExplainWeightOnlyChangesAndPreventRestoringThemToAnUnrelatedFolder() {
        val p = profile.withPoolSelection(folder, weighted)
        val before = cfg.withProfile(p).snapshotNetwork()
        val next = cfg.withProfile(p.withPoolSelection(folder, weighted.copy(weights = mapOf(spare.id to 9))))
        val change = snapshotDifferences(before, next.snapshotNetwork()).single()
        val field = change.fields.single()
        assertTrue(field.label.contains("Travel") && field.label.contains(spare.name))
        assertEquals("4", field.before)
        assertEquals("9", field.after)
        val target = requireNotNull(change.target)
        assertEquals(weighted, planRestore(next, before, target).proposed.profiles.single().selectionFor(folder))
        val moved = next.moveToVpnGroup(setOf(spare.id), "")
        assertTrue(planRestore(moved, before, target).blockers.isNotEmpty())
        val renamed = next.renameVpnGroup("Travel", "Trips")
        assertTrue(planRestore(renamed, before, target).blockers.isNotEmpty())
    }

    @Test fun importsRejectUnknownScopesAndOutOfPoolWeights() {
        val tail = doc("id" to newId(), "kind" to "tail", "name" to "Lab", "group" to "Travel")
        val settings = cfg.replace("connections", tail)
        fun pool(selection: Doc, name: String = folder) = profile.change(POOL_SELECTIONS to doc(name to selection))
        val malformed = listOf(
            profile.replace("rules", newRule().change("serverSelection" to doc("strategy" to "unknown"))),
            profile.replace("rules", newRule().change("route" to folder, "serverSelection" to weighted.copy(weights = mapOf(other.id to 5)).encode())),
            profile.replace("rules", newRule().change("serverSelection" to weighted.copy(weights = mapOf(tail.id to 5)).encode())),
            profile.change("PoolSelections" to doc(folder to weighted.encode())),
            pool(weighted.encode(), "group:Missing"),
            pool(weighted.encode(), first.id),
            pool(doc("rotation" to "interval", "stick" to "destination")),
            pool(doc("stick" to "app", "rotation" to "unknown")),
            pool(doc("strategy" to "balanced", "includeWaiting" to true)),
            pool(doc("strategy" to "roundRobin", "weights" to doc(first.id to 2))),
            pool(weighted.copy(weights = mapOf(other.id to 5)).encode()),
            pool(weighted.copy(weights = mapOf(tail.id to 1)).encode()),
            pool(weighted.copy(weights = mapOf(newId() to 100)).encode()),
        ) + listOf(0, 101, "2", 2.5, 4_294_967_297L).map {
            pool(doc("strategy" to "weighted", "weights" to doc(first.id to it)))
        }
        for (invalid in malformed) assertThrows(IllegalArgumentException::class.java) {
            settings.withProfile(invalid).checkStructure()
        }
    }
}
