package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class OnDemandModelTest {
    private val primary = exampleServer().change("id" to newId(), "name" to "Main")
    private val spare = primary.change("id" to newId(), "name" to "Spare")
    private val cfg = initial().replace("connections", primary).replace("connections", spare)
    private val profile = cfg.profiles.single().toggleLink(primary.id, true).withDefault(primary.id)

    @Test fun changingModesOrTheFixedDefaultSuspendsAndRestoresIdleTimers() {
        val custom = profile.toggleLink(spare.id, true).withIdleMinutes(spare.id, 12)
        val simple = cfg.planFor(custom, ModeChoice(NetMode.VPN, spare.id))
        assertEquals(0, simple.onDemandMinutes(spare.id))
        assertEquals(12, simple.savedIdleMinutes(spare.id))
        val restored = cfg.planFor(simple, ModeChoice(NetMode.CUSTOM))
        assertEquals(primary.id, restored.internet)
        assertEquals(12, restored.onDemandMinutes(spare.id))
        assertEquals(0, restored.toggleLink(spare.id, false).onDemandMinutes(spare.id))
        val pool = restored.withDefault("provider:" + spare.text("provider"))
        assertEquals(12, pool.onDemandMinutes(spare.id))
        val switched = cfg.withProfile(pool).chooseServer(pool.id, spare.id, keepPrevious = true)
        assertEquals(0, switched.profiles.single().onDemandMinutes(spare.id))
        val again = switched.chooseServer(pool.id, primary.id, keepPrevious = true)
        assertEquals(12, again.profiles.single().onDemandMinutes(spare.id))
    }

    @Test fun deletingAVpnClearsItsIdleTimeInAllProfilesIncludingWhenOff() {
        val saved = profile.withIdleMinutes(spare.id, 2)
        val copy = saved.copyProfile("Work").toggleLink(spare.id, true)
            .withIdleMinutes(primary.id, 3).withIdleMinutes(spare.id, 7)
        val next = cfg.withProfile(saved).withProfile(copy).removeConnection(spare)
        next.checkStructure()
        assertFalse(next.profiles.first().has(ON_DEMAND))
        assertEquals(3, next.profiles.last().savedIdleMinutes(primary.id))
        assertEquals(2, saved.savedIdleMinutes(spare.id))
        assertEquals(7, copy.savedIdleMinutes(spare.id))
    }

    @Test fun selectiveProfileCopiesRemapIdlePreferencesEvenForDisabledVpns() {
        val saved = profile.withIdleMinutes(spare.id, 1440).withIdleMinutes(primary.id, 1)
        val file = TransferCatalog(cfg.withProfile(saved))
        val imported = cfg.restoreSettings(file, setOf(saved.id), replace = false)
        val copied = imported.profiles.last()
        assertEquals(4, imported.connections.size)
        val (main, backup) = imported.connections.takeLast(2)
        assertNotEquals(primary.id, main.id)
        assertNotEquals(spare.id, backup.id)
        assertEquals(setOf(main.id, backup.id), copied.onDemandIds().toSet())
        assertEquals(1, copied.savedIdleMinutes(main.id))
        assertEquals(0, copied.onDemandMinutes(main.id))
        assertFalse(backup.id in copied.activeIds)
        assertEquals(1440, copied.toggleLink(backup.id, true).onDemandMinutes(backup.id))
    }

    @Test fun snapshotShowsTimerEditsAndChecksForMissingConnectionsBeforeRestoring() {
        val before = cfg.withProfile(profile.withIdleMinutes(spare.id, 7)).snapshotNetwork()
        val now = cfg.withProfile(profile.withIdleMinutes(spare.id, 17))
        val change = snapshotDifferences(before, now.snapshotNetwork()).single()
        val field = change.fields.single()
        assertTrue(field.label.contains(spare.name))
        assertTrue(field.before.contains("7") && field.after.contains("17"))
        val target = requireNotNull(change.target)
        val restored = planRestore(now, before, target)
        assertEquals(7, restored.proposed.profiles.single().savedIdleMinutes(spare.id))
        assertTrue(planRestore(now.removeConnection(spare), before, target).blockers.isNotEmpty())
    }

    @Test fun importsRejectInvalidTimeoutsAndNonWireGuardTargets() {
        val tail = doc("id" to newId(), "kind" to "tail", "name" to "Lab")
        val settings = cfg.replace("connections", tail)
        val malformed = listOf(false, doc(tail.id to 5), doc(newId() to 10), doc(spare.id to "10"),
            doc(spare.id to 0), doc(spare.id to 1441), doc(spare.id to 4_294_967_301L), doc(spare.id to 1.5))
        for (timers in malformed) {
            assertThrows(IllegalArgumentException::class.java) {
                settings.withProfile(profile.change(ON_DEMAND to timers)).checkStructure()
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            settings.withProfile(profile.change("OnDemand" to doc(spare.id to 1))).checkStructure()
        }
    }
}
