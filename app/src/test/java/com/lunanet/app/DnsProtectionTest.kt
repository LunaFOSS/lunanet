package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class DnsProtectionTest {
    private val cfg = initial()
    private val profile = cfg.profiles.single()
    private val alias = doc("kind" to "alias", "domain" to " News.Example. ", "alias" to "Images.Example.",
        "app" to "example.MyReader").dnsExceptionDraft().change("expires" to 1_700_000_000_000L)
    private val saved = profile.withDnsException(alias).change("cnamePolicy" to "block", "rebindPolicy" to "warn")

    @Test fun exactTargetsAreNormalizedAndExceptionsStayScopedToTheQuestionAppAndCheck() {
        assertEquals("news.example", alias.text("domain"))
        assertEquals("images.example", alias.text("alias"))
        assertEquals("example.MyReader", alias.text("app"))
        val matching = alias.change("id" to null, "domain" to "NEWS.example").dnsExceptionDraft()
        assertSame(alias, saved.matchingException(matching))
        assertThrows(InvalidSettings::class.java) { saved.withDnsException(matching.change("expires" to 0L)) }
        val query = alias.change("kind" to "query", "id" to null).dnsExceptionDraft().change("expires" to 0L)
        assertFalse(query.has("alias"))
        val privateAddress = query.change("kind" to "private", "id" to newId())
        val combined = saved.withDnsException(query).withDnsException(privateAddress)
            .withDnsException(alias.change("app" to "", "id" to newId()))
            .withDnsException(alias.change("domain" to "other.example", "id" to newId()))
        combined.checkDnsProtection()
        assertEquals(5, combined.rows(DNS_EXCEPTIONS).size)
    }

    @Test fun invalidBackupCannotTurnTemporaryOrScopedExceptionsIntoBroaderOnes() {
        fun reject(p: Doc) {
            assertThrows(IllegalArgumentException::class.java) { cfg.withProfile(p).checkStructure() }
        }
        reject(saved.change("cnamePolicy" to false))
        reject(saved.change("RebindPolicy" to "off"))
        reject(saved.change("rebindPolicy" to "allow"))
        reject(saved.change("DNSExceptions" to JSONArray()))
        reject(saved.change(DNS_EXCEPTIONS to ""))
        for ((key, value) in listOf(
            "id" to "bad", "kind" to "anything", "app" to null, "app" to "?", "app" to "example.one,example.two",
            "app" to "android", "app" to "com.android.resolv",
            "app" to 1, "expires" to null, "expires" to -1L, "expires" to "0", "expires" to 0.5,
            "domain" to "*.example", "domain" to ".example", "domain" to "192.0.2.45", "domain" to "::1",
            "domain" to "=news.example", "alias" to null, "alias" to "*.example", "alias" to "news.example",
            "kind" to "private", "App" to "", "Expires" to 0, "enabled" to false,
        )) reject(profile.replace(DNS_EXCEPTIONS, alias.change(key to value)))
        reject(saved.change(DNS_EXCEPTIONS to JSONArray(listOf(alias, alias.change("domain" to "other.example")))))
        reject(saved.change(DNS_EXCEPTIONS to JSONArray(listOf(alias, alias.change("id" to newId())))))
    }

    @Test fun queuedPolicyChangesKeepNewExceptionsRoutesAndOtherChecksAndRejectStaleEdits() {
        val updated = saved.change("dns" to "direct")
        val edited = profile.change("cnamePolicy" to "warn")
        val concurrent = profile.change("cnamePolicy" to "block")
        assertThrows(InvalidSettings::class.java) { updated.withDnsChecks(profile, edited) }
        val result = updated.withDnsChecks(concurrent, edited)
        assertEquals("direct", result.text("dns"))
        assertEquals("warn", result.dnsCheck("rebindPolicy"))
        assertEquals("warn", result.dnsCheck("cnamePolicy"))
        assertSame(alias, result.rows(DNS_EXCEPTIONS).single())
        val renewed = alias.change("expires" to 0L)
        val latest = result.withDnsException(renewed)
        assertThrows(InvalidSettings::class.java) { latest.removeDnsException(alias) }
        val removed = latest.removeDnsException(renewed)
        assertFalse(removed.has(DNS_EXCEPTIONS))
        assertThrows(InvalidSettings::class.java) { removed.checkPolicyEdit(DNS_EXCEPTIONS, renewed, true) }
    }

    @Test fun importedAndRestoredExceptionsKeepAbsoluteExpiryAndNeverReplaceAnotherScope() {
        val current = cfg.withProfile(saved)
        val snapshot = current.snapshotNetwork()
        val password = "test DNS settings"
        val file = TransferCatalog.open(TransferCatalog(current).exportSettings(password), password)
        val imported = cfg.restoreSettings(file, file.all, replace = false)
        assertFalse(imported.profiles.first().has(DNS_EXCEPTIONS))
        val copy = imported.profiles.last()
        assertEquals("block", copy.dnsCheck("cnamePolicy"))
        assertEquals("warn", copy.dnsCheck("rebindPolicy"))
        assertEquals(alias.getLong("expires"), copy.rows(DNS_EXCEPTIONS).single().getLong("expires"))
        val diff = snapshotDifferences(cfg, snapshot)
        assertTrue(diff.single { it.kind == "Profile" }.fields.any { it.after == "Block" })
        val exception = diff.single { it.kind == "DNS exception" }
        val target = requireNotNull(exception.target)
        assertTrue(exception.fields.any { it.after == alias.text("app") })
        val restore = planRestore(cfg, snapshot, target)
        assertTrue(restore.blockers.isEmpty())
        assertTrue(restore.warnings.any { it.contains("expired") })
        val restored = restore.proposed.profiles.single()
        assertEquals("off", restored.dnsCheck("cnamePolicy"))
        assertEquals(alias.getLong("expires"), restored.rows(DNS_EXCEPTIONS).single().getLong("expires"))
        val duplicate = cfg.withProfile(profile.withDnsException(alias.change("id" to newId(), "expires" to 0L)))
        assertTrue(planRestore(duplicate, snapshot, target).blockers.isNotEmpty())
        val removed = planRestore(current, cfg.snapshotNetwork(), target).proposed.profiles.single()
        assertFalse(removed.has(DNS_EXCEPTIONS))
        assertEquals("warn", removed.dnsCheck("rebindPolicy"))
    }

    @Test fun ruleRevisionsIncludeDnsPolicyChangesAndExceptionRenewals() {
        val revisions = RuleRevisions()
        assertFalse(profile.sameNetworkPolicy(profile.change("cnamePolicy" to "block")))
        assertFalse(profile.sameNetworkPolicy(profile.withDnsException(alias)))
        revisions.applied(cfg, profile, revisions.next(profile))
        assertEquals(1L, revisions.next(profile.change("rebindPolicy" to "off")))
        assertEquals(2L, revisions.next(profile.change("cnamePolicy" to "warn")))
        assertEquals(2L, revisions.next(profile.change("rebindPolicy" to "block")))
        assertEquals(2L, revisions.next(profile.withDnsException(alias)))
        revisions.applied(cfg.withProfile(saved), saved, revisions.next(saved))
        assertEquals(3L, revisions.next(saved.withDnsException(alias.change("expires" to 0L))))
    }

    @Test fun withheldAnswersCountAsSentQueriesAndExposeIndependentFindings() {
        val findings = listOf(
            doc("kind" to "query", "action" to "except", "app" to "example.reader"),
            doc("kind" to "private", "action" to "warn", "address" to "fd00::3"),
            doc("kind" to "alias", "action" to "block", "alias" to "ads.example", "list" to "Advertising"),
        )
        val details = doc("dnsResolver" to "1.1.1.1", "dnsChecks" to JSONArray(findings))
        val entry = HistoryEntry("test", 1L, dns = true, route = "direct", status = "blocked",
            reason = "DNS answer protection · DNS 1.1.1.1", details = details.toString())
        assertTrue(HistoryFilter.DNS_REFUSAL.matches(entry))
        assertTrue(HistoryFilter.DNS_WARNING.matches(entry))
        assertTrue(HistoryFilter.DNS_EXCEPTION.matches(entry))
        assertTrue(HistoryFilter.DIRECT_PUBLIC.matches(entry))
        assertTrue(entry.dnsCheckSummary().contains("Advertising"))
        assertEquals(DirectState.USED.name, RouteEvidence().value(entry, HistoryField.DIRECT_STATE))
        val local = entry.copy(reason = "Filter", details = "", route = "block")
        assertFalse(HistoryFilter.DNS_REFUSAL.matches(local))
        assertEquals("", RouteEvidence().value(local, HistoryField.DIRECT_STATE))
        val query = HistoryQuery().withKind(HistoryFilter.CONNECTIONS).toggle(HistoryFilter.DNS_WARNING)
        assertEquals(setOf(HistoryFilter.DNS_WARNING), query.filters)
        assertEquals(setOf(HistoryFilter.CONNECTIONS), query.withKind(HistoryFilter.CONNECTIONS).filters)
    }
}
