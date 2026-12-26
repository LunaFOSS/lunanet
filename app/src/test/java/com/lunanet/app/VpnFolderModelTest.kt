package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VpnFolderModelTest {
    private fun library() = initial().createVpnFolder("Work")
        .replace("connections", doc("id" to "vpn", "kind" to "wg", "group" to "Work"))
        .replace("connections", doc("id" to "home", "kind" to "tail"))

    @Test fun emptyFoldersSurviveBackupWithoutBecomingRoutes() {
        val original = initial().createVpnFolder("  Home  ").createVpnFolder("Abroad")
        val renamed = original.renameVpnGroup("Abroad", "Travel")
        val password = "a test backup password"
        val file = TransferCatalog.open(TransferCatalog(renamed).exportSettings(password), password)
        val restored = initial().restoreSettings(file, file.all, replace = true)
        assertEquals(listOf("Abroad", "Home"), original.vpnGroupNames())
        assertEquals(listOf("Home", "Travel"), restored.vpnGroupNames())
        assertTrue(restored.connections.isEmpty())
        assertFalse(restored.routes().containsKey("group:Travel"))
        assertFalse(restored.payload(restored.profiles.single(), doc()).has("vpnFolders"))
        assertTrue(restored.canDeleteVpnFolder("Travel"))
        val remaining = restored.deleteVpnFolder("Travel")
        assertEquals(listOf("Home"), remaining.vpnGroupNames())
        assertFalse(remaining.canDeleteVpnFolder("Travel"))
    }

    @Test fun movingMembersPreservesEmptyFoldersAndNeverAddsTailnetsToRoute() {
        val start = library()
        val moved = start.moveToVpnGroup(setOf("vpn", "home"), "Travel")
        assertEquals(listOf("Work"), start.vpnGroupNames())
        assertEquals(listOf("Travel", "Work"), moved.vpnGroupNames())
        assertTrue(moved.canDeleteVpnFolder("Work"))
        assertFalse(moved.canDeleteVpnFolder("Travel"))
        assertThrows(InvalidSettings::class.java) { moved.deleteVpnFolder("Travel") }
        val ungrouped = moved.moveToVpnGroup(setOf("vpn"), "")
        assertEquals("", ungrouped.connection("vpn")!!.vpnGroup)
        assertEquals("Travel", ungrouped.connection("home")!!.vpnGroup)
        assertFalse(ungrouped.routes().containsKey("group:Travel"))
        assertFalse(ungrouped.canDeleteVpnFolder("Travel"))
        val lastRemoved = ungrouped.removeConnection(ungrouped.connection("home")!!)
        assertTrue(lastRemoved.canDeleteVpnFolder("Travel"))
        assertEquals(listOf("Travel", "Work"), Doc(lastRemoved.toString()).vpnGroupNames())
    }

    @Test fun namesCannotDuplicateExistingFoldersOrReviveOrphanedRoutes() {
        val base = library().createVpnFolder("Home")
        val cfg = base.withProfile(initial().profiles.single()
            .change("customPlan" to doc("dnsFallback" to "group:Reserved"))
            .replace("rules", newRule().change("fallback" to "group:Backup")))
        for (name in listOf("", "  ", "Ungrouped", "ungrouped", " Work ", "work", "HOME", "Reserved", "backup")) {
            assertNotNull(cfg.vpnFolderNameError("", name))
            assertThrows(InvalidSettings::class.java) { cfg.createVpnFolder(name) }
        }
        assertThrows(InvalidSettings::class.java) { cfg.renameVpnGroup("Home", "Work") }
        assertThrows(InvalidSettings::class.java) { cfg.renameVpnGroup("Work", "Backup") }
        assertThrows(InvalidSettings::class.java) { cfg.moveToVpnGroup(setOf("home"), "home") }
        assertThrows(InvalidSettings::class.java) { cfg.moveToVpnGroup(setOf("vpn"), "Reserved") }
    }

    @Test fun removingLastVpnPreservesFolderAndItsRouteProtection() {
        val base = library()
        val cfg = base.withProfile(base.profiles.single().change("route" to "group:Work"))
        assertThrows(InvalidSettings::class.java) { cfg.moveToVpnGroup(setOf("vpn"), "") }
        val removed = cfg.removeConnection(cfg.connection("vpn")!!)
        assertEquals(listOf("Work"), removed.vpnGroupNames())
        assertFalse(removed.canDeleteVpnFolder("Work"))
        assertThrows(InvalidSettings::class.java) { removed.deleteVpnFolder("Work") }
        val renamed = removed.renameVpnGroup("Work", "WORK")
        assertEquals("group:WORK", renamed.profiles.single().internet)
        assertFalse(renamed.routes().containsKey("group:WORK"))
        val next = renamed.replace("connections", doc("id" to "other", "kind" to "wg"))
        assertEquals(listOf("WORK"), next.affectedVpnGroups(setOf("other"), "WORK"))
    }
}
