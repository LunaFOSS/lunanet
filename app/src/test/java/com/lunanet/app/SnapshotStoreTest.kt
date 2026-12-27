package com.lunanet.app

import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class SnapshotStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val vault by lazy { Vault(app).apply { useTestKey() } }
    private val store by lazy { SnapshotStore(vault) }
    private val files get() = File(app.noBackupFilesDir, "vault")

    @Test fun copiesAreEncryptedScopedAndBoundToTheirOwnFiles() {
        val base = initial()
        val vpn = doc("kind" to "wg", "id" to newId(), "config" to "sensitive-vpn-config", "recent" to 987L)
        val cfg = base.withProfile(base.profiles.single().change("learning" to JSONArray()))
            .replace("connections", vpn).change("lock" to true, "readWifi" to true, "activityViews" to JSONArray())
        store.saveNamed(cfg, null, "My baseline", "sensitive note")
        store.saveNamed(initial(), null, "Other", "")
        val reopened = SnapshotStore(vault)
        val (other, saved) = reopened.load().entries
        val restored = reopened.read(saved)
        assertEquals("sensitive-vpn-config", restored.connections.single().text("config"))
        assertFalse(restored.connections.single().has("recent"))
        assertFalse(restored.profiles.single().has("learning"))
        assertFalse(listOf("lock", "readWifi", "activityViews").any { restored.has(it) })
        assertEquals("sensitive note", saved.note)
        for (file in files.listFiles().orEmpty().filter { it.name.startsWith("snapshot") }) {
            val bytes = file.readBytes().decodeToString()
            assertFalse(bytes.contains("sensitive-vpn-config") || bytes.contains("sensitive note") || bytes.contains("My baseline"))
        }
        File(files, other.file).copyTo(File(files, saved.file), overwrite = true)
        assertThrows(Exception::class.java) { reopened.read(saved) }
        reopened.delete(setOf(saved))
        assertFalse(File(files, saved.file).exists())
        assertEquals(other, SnapshotStore(vault).load().entries.single())
    }

    @Test fun retentionCountsOnlySignificantEditsAndPromotedSnapshotsSurvive() {
        val first = initial()
        val p = first.profiles.single()
        fun profile(n: Int) = first.withProfile(p.change("name" to "Version $n"))
        fun change(a: Doc, b: Doc) = store.commit(a, b, false, { fail(it) }) {}
        change(first, profile(1))
        assertTrue(store.load().entries.isEmpty())
        store.configure(true, 2)
        change(first, first.change("lock" to true))
        change(first, first.withProfile(p.change("learning" to JSONArray())))
        val server = doc("kind" to "wg", "id" to newId(), "name" to "Saved")
        val cfg = first.replace("connections", server)
        change(cfg, cfg.replace("connections", server.change("favorite" to true, "recent" to 1)))
        assertTrue(store.load().entries.isEmpty())
        change(first, profile(1))
        val named = store.load().entries.single()
        store.saveNamed(profile(1), named, "Keep original", "")
        for (i in 1..3) change(profile(i), profile(i + 1))
        val retained = SnapshotStore(vault).load().entries
        assertEquals(listOf("Version 3", "Version 2", "Personal"), retained.map { store.read(it).profiles.single().name })
        store.configure(false, 1)
        change(profile(4), profile(5))
        assertEquals(retained, store.load().entries)
        store.commit(profile(5), first, true, { fail(it) }) {}
        assertEquals(retained, store.load().entries.drop(1))
        store.configure(true, 1)
        assertEquals(3, store.load().entries.size)
        assertEquals("Keep original", store.load().entries.last().name)
        assertEquals(3, files.listFiles().orEmpty().count { it.name.startsWith("snapshot-") })
    }

    @Test fun failedCommitPreservesPreviousUndoAndRestoringWhileAutomaticSavingIsOffStillCheckpoints() {
        val original = initial()
        val second = initial()
        val third = initial()
        store.commit(original, second, true, { fail(it) }) {}
        val undo = store.load().entries.single()
        assertEquals(SnapshotKind.UNDO, undo.kind)
        assertThrows(IOException::class.java) {
            store.commit(second, third, true, { fail(it) }) {
                assertEquals(second.text("selected"), store.read(store.load().entries.first()).text("selected"))
                throw IOException()
            }
        }
        assertEquals(undo, SnapshotStore(vault).load().entries.single())
        store.commit(second, third, true, { fail(it) }) {}
        assertEquals(second.text("selected"), store.read(store.load().entries.single()).text("selected"))
        assertFalse(File(files, undo.file).exists())
    }

    @Test fun unreadableCatalogBlocksRestoreButDoesNotPreventApplyingAFirewallEdit() {
        val before = initial()
        val after = before.withProfile(before.profiles.single().change("noDirect" to true))
        store.saveNamed(before, null, "Protected", "")
        val catalog = File(files, "snapshotIndex")
        catalog.writeBytes(catalog.readBytes().apply { this[lastIndex] = (last() + 1).toByte() })
        val reopened = SnapshotStore(vault)
        assertThrows(InvalidSettings::class.java) {
            reopened.commit(before, after, true, { fail(it) }) { fail("Must not restore without an undo copy") }
        }
        var warned = false
        var edited = false
        reopened.commit(before, after, false, { warned = true }) { edited = true }
        assertTrue(warned && edited)
        assertTrue(File(files, store.load().entries.single().file).exists())
    }
}
