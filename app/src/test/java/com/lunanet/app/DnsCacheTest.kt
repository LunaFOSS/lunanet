package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class DnsCacheTest {
    @Test fun expiredHintsLeaveSearchableConflictMarkersWithoutSuggestingAName() {
        val shared = doc("Entry" to 41L, "Name" to "music.example", "IP" to "2001:db8::42",
            "Multiple" to true, "NameExpires" to 10_000L, "Expires" to 60_000L,
            "ReplyMs" to 0L, "TTL" to 4_294_967_295L)
        val owned = shared.change("App" to "example.player", "Entry" to 42L, "Multiple" to false, "NameExpires" to 60_000L)
        val cache = DnsCacheSnapshot(doc("Epoch" to 7L, "Through" to 42L, "Entries" to JSONArray(listOf(shared, owned))))
        val labels = mapOf("example.player" to "My Songs")
        val (player, conflict) = cache.entries
        assertTrue(player.matches("songs", labels, 15_000))
        assertTrue(player.matches("PLAYER", labels, 15_000))
        assertEquals(4_294_967_295L, player.ttl)
        assertTrue(conflict.matches("music", labels, 9_999))
        assertFalse(conflict.matches("music", labels, 10_000))
        assertTrue(conflict.matches("DB8::42", labels, 10_000))
        assertTrue(conflict.matches("Android", labels, 10_000))
        val action = cache.clearRequest(doc("scope" to "entry", "entry" to conflict.key))
        assertEquals(7L, action.getLong("epoch"))
        assertEquals(42L, action.getJSONObject("cache").getLong("through"))
        assertEquals(41L, action.getJSONObject("cache").getLong("entry"))
    }

    @Test fun isolationChangesInvalidateRulePreviewsAndSurviveBackupAndRestore() {
        val cfg = initial()
        val profile = cfg.profiles.single()
        val enabled = profile.change(ISOLATE_DNS to true)
        val revisions = RuleRevisions()
        revisions.applied(cfg, profile, revisions.next(profile))
        assertEquals(2L, revisions.next(enabled))
        val current = cfg.withProfile(enabled)
        val password = "test DNS isolation"
        val file = TransferCatalog.open(TransferCatalog(current).exportSettings(password), password)
        assertTrue(cfg.restoreSettings(file, file.all, replace = false).profiles.last().optBoolean(ISOLATE_DNS))
        val snapshot = cfg.snapshotNetwork()
        val target = snapshotDifferences(current, snapshot).single { it.kind == "Profile" }.target
        val restore = planRestore(current, snapshot, requireNotNull(target))
        assertTrue(restore.warnings.any { it.contains("shared Android resolver") })
        assertFalse(restore.proposed.profiles.single().optBoolean(ISOLATE_DNS))
        for (invalid in listOf(profile.change(ISOLATE_DNS to "true"), enabled.change("IsolateDNS" to false))) {
            assertThrows(IllegalArgumentException::class.java) { cfg.withProfile(invalid).checkStructure() }
        }
    }
}
