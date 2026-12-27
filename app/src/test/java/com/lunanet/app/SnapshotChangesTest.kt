package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class SnapshotChangesTest {
    private val cfg = initial()
    private val profile = cfg.profiles.single()
    private val rule = newRule().change("name" to "Mail", "apps" to "example.mail")
    private val vpn = doc("id" to newId(), "name" to "Lab", "kind" to "wg", "config" to "secret-wireguard")

    @Test fun restoresByIdentityEvenWhenNamesCollideAndInsertionsShiftPositions() {
        val duplicate = rule.change("id" to newId(), "domains" to "example.org")
        val added = rule.change("id" to newId(), "name" to "New")
        val old = cfg.withProfile(profile.change("rules" to JSONArray(listOf(rule, duplicate))))
        val inserted = old.withProfile(old.profiles.single().saveRule(added, first = true))
        val edits = snapshotDifferences(old, Doc(inserted.toString()))
        assertEquals(listOf("New"), edits.filter { it.kind == "Rule" }.map { it.title })
        assertEquals(RestoreTarget(RestoreKind.PROFILE, profile.id), edits.first().target)
        val reordered = cfg.withProfile(profile.change("rules" to JSONArray(listOf(duplicate, rule))))
        val moves = snapshotDifferences(old, reordered).filter { it.kind == "Rule" }
        assertEquals(listOf(duplicate.id, rule.id), moves.map { it.target!!.itemId })
        assertEquals(listOf("2", "1"), moves.map { it.fields.single().before })
        assertEquals(listOf("1", "2"), moves.map { it.fields.single().after })
    }

    @Test fun showsChangedRoutingAndMembershipWithNamesFromEachSide() {
        val group = doc("id" to newId(), "name" to "Work", "apps" to "example.mail, example.reader")
        val p = profile.replace("appGroups", group).saveRule(rule, first = false)
            .change("dns" to vpn.id, "enabled" to JSONArray(listOf(vpn.id)))
        val old = cfg.replace("connections", vpn).withProfile(p)
        val next = cfg.withProfile(p.toggleLink(vpn.id, false).change("dns" to "route")
            .replace("appGroups", group.change("apps" to "example.mail, example.chat"))
            .saveRule(rule.change("appGroup" to group.id, "route" to "direct"), first = false))
        val edits = snapshotDifferences(old, next)
        val settings = edits.first { it.kind == "Profile" }.fields
        assertEquals("Lab", settings.single { it.label == "DNS route" }.before)
        assertEquals(listOf("Lab"), settings.single { it.label == "Enabled connections" }.removed)
        val apps = edits.single { it.kind == "App group" }
        assertEquals(RestoreTarget(RestoreKind.GROUP, profile.id, group.id), apps.target)
        assertEquals(listOf("example.chat"), apps.fields.single().added)
        assertEquals(listOf("example.reader"), apps.fields.single().removed)
        val editsToRule = edits.single { it.kind == "Rule" }.fields
        assertEquals("Work", editsToRule.single { it.label == "App group" }.after)
        assertEquals("Regular internet · no VPN", editsToRule.single { it.label == "Action" }.after)
    }

    @Test fun hiddenContentChangesAreVisibleWithoutExposingCredentialsOrFilterBodies() {
        val list = doc("id" to newId(), "name" to "Work", "text" to "secret.domain",
            "url" to "https://example.org/file?key=secret")
        val before = cfg.replace("connections", vpn).withProfile(profile.replace("lists", list))
        val after = cfg.replace("connections", vpn.change("config" to "secret-replacement"))
            .withProfile(profile.replace("lists", list.change("url" to "https://example.org/file?key=secret2",
                "text" to "secret.hidden")))
        val changes = snapshotDifferences(before, after)
        assertEquals(2, changes.single { it.kind == "Filter list" }.fields.size)
        assertEquals(1, changes.single { it.kind == "WireGuard" }.fields.size)
        for (change in changes) {
            assertFalse(change.title.contains("secret"))
            for (field in change.fields) {
                val text = listOf(field.label, field.before, field.after) + field.added + field.removed
                assertTrue(text.none { it.contains("secret") })
            }
        }
    }

    @Test fun changedAnswersAndBackupRestrictionsCanBeReviewedBeforeRestoring() {
        val local = rule.change("domains" to "=printer.home", "route" to "", "dns" to LOCAL_ANSWER, "answer" to "192.168.1.22")
        fun settings(r: Doc) = cfg.withProfile(profile.replace("rules", r))
        val previous = settings(local)
        val changed = settings(local.change("answer" to "192.168.1.23"))
        val answer = snapshotDifferences(previous, changed).single { it.kind == "Rule" }.fields.single()
        assertEquals("192.168.1.22", answer.before)
        assertEquals("192.168.1.23", answer.after)
        val remote = settings(local.withDnsChoice("direct").change("dnsNoFallback" to true))
        val fields = snapshotDifferences(previous, remote).single { it.kind == "Rule" }.fields
        assertTrue(fields.any { it.before == LOCAL_ANSWER_LABEL })
        assertTrue(fields.any { it.label == "Skip profile DNS backup" && it.after == "On" })
    }

    @Test fun comparisonIgnoresUsageAndAccessPreferencesButIncludesFirewallOverrides() {
        val current = cfg.withProfile(profile.change("learning" to JSONArray().put(doc("app" to "example.mail"))))
            .replace("connections", vpn.change("recent" to 1234)).change("lock" to true)
        val saved = cfg.replace("connections", vpn)
        assertTrue(snapshotDifferences(current, Doc(saved.toString())).isEmpty())
        val overrides = profile.withInteractive(profile.interactive.withWatch("example.mail", "block"))
        val edits = snapshotDifferences(current, saved.withProfile(overrides))
        val watch = edits.single { it.kind == "App override" }
        assertEquals("example.mail", watch.title)
        assertEquals("Block unless approved", watch.fields.single().after)
    }
}
