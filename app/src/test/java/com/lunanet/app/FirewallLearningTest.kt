package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class FirewallLearningTest {
    private val pkg = "example.reader"
    private val window = LearningWindow(pkg, 100, 200)
    private val row = HistoryEntry("sample", window.from, app = pkg, ip = "192.0.2.4", status = "closed", up = 10)
    private val catalog = DomainCatalog.parse("books.example\tmisc\t1\tBook Co\tBooks\t-")
    private val data = object : ActivityValues {
        override fun value(field: HistoryField, entry: HistoryEntry) = when (field) {
            HistoryField.OPERATOR -> "Network"
            HistoryField.ASN -> "AS64500"
            else -> null
        }
        override fun radar(domain: String) = null
        override fun listed(source: DatabaseSource, domain: String) = false
    }

    @Test fun rankOnlyUsedDestinationsWithinWindowAndKeepDnsLookupsDistinct() = runBlocking {
        val tls = row.copy(visibility = "tls", domain = "books.example")
        val dns = row.copy(dns = true, domain = "Books.Example.", dnsResult = "NOERROR", ip = "192.0.2.53")
        val events = listOf(
            row.copy(domain = "skip.example", visibility = "inferred", details =
                """{"lookupMultiple":true,"dnsHint":"skip.example"}"""),
            tls, tls.copy(status = "active", details = """{"policyDomain":"books.example"}"""),
            dns, dns.copy(domain = "dns-only.example"), dns.copy(dnsResult = "NXDOMAIN"),
            row.copy(app = "example.other"), row.copy(time = 99), row.copy(time = 200),
            row.copy(status = "blocked"), row.copy(status = "failed"), row.copy(status = "active", up = 0),
            row.copy(status = "total"), row.copy(domain = "skip.example", visibility = "inferred",
                details = """{"dnsHint":"actual.example"}"""),
        )
        val choices = window.suggestions(events, catalog, data)
        assertEquals(4, choices.size)
        assertEquals(LookupTarget("books.example", false), choices.first().target)
        assertEquals("Book Co", choices.first().company)
        assertEquals(setOf(joinFields("Network", "AS64500")), choices.first().operators)
        assertEquals(2, choices.first().connections)
        assertEquals(1, choices.first().lookups)
        assertEquals(30L, choices.first().bytes)
        assertEquals(1, choices.single { it.target.reverse }.frequency)
        assertEquals(row.ip, choices.single { it.target.reverse }.target.value)
        assertEquals("dns-only.example", choices.last().target.value)
        assertTrue(choices.last().operators.isEmpty())
        assertTrue(choices.any { it.matches("ACTUAL") })
        assertTrue(window.suggestions(emptyList(), catalog, data).isEmpty())
    }

    @Test fun onlyApprovedEntriesAreAddedAndExistingDecisionsAndOtherWindowsSurvive() {
        val other = window.copy(app = "example.music")
        val initial = initial()
        val policy = doc("mode" to "off", "timeout" to 20).withWatch(other.app, "block")
            .withGrant(doc("app" to pkg, "ip" to row.ip), "allow", "keep")
            .withGrant(doc("app" to pkg, "domain" to "blocked.example"), "block", "deny")
            .withGrant(doc("app" to pkg, "domain" to "books.example", "port" to 443), "allow", "narrow")
        val profile = initial.profiles.single().withInteractive(policy).withLearningWindows(listOf(window, other))
        val cfg = initial.withProfile(profile)
        val selected = setOf(LookupTarget("books.example", false), LookupTarget(row.ip, true))
        val next = cfg.changeLearning(profile) { it.approveLearning(window, selected, "ask") }
        val saved = next.profiles.single()
        assertEquals(listOf(other), saved.learningWindows())
        assertEquals(listOf(window, other), profile.learningWindows())
        assertEquals(listOf("block", "ask"), saved.interactive.rows("watches").map { it.text("mode") })
        assertEquals("off", saved.interactive.text("mode"))
        assertEquals(20, saved.interactive.optInt("timeout"))
        assertEquals(4, saved.interactive.rows("grants").size)
        assertEquals(3, policy.rows("grants").size)
        assertEquals("allow", saved.interactive.exactDecisions(pkg)[LookupTarget("books.example", false)])
        assertEquals("block", saved.interactive.exactDecisions(pkg)[LookupTarget("blocked.example", false)])
        assertThrows(InvalidSettings::class.java) { next.changeLearning(profile) { it } }
        assertThrows(InvalidSettings::class.java) {
            profile.approveLearning(window, setOf(LookupTarget("blocked.example", false)), "block")
        }
    }

    @Test fun pairedCoverNameIsSuggestedWithoutDoubleCountingTraffic() = runBlocking {
        val encrypted = row.copy(domain = "cover.example", visibility = "outer",
            details = """{"policyDomain":"cover.example","websiteDNS":"books.example"}""")
        val choices = window.suggestions(listOf(encrypted), catalog, data)
        assertEquals(listOf("cover.example", "books.example"), choices.map { it.target.value })
        assertEquals(setOf("books.example"), choices.first().paired)
        assertEquals(setOf("cover.example"), choices.last().paired)
        assertEquals(encrypted.bytes, choices.sumOf { it.bytes })
    }

    @Test fun learningKeepsTheDefaultForMembersOfAGroupAndRespectsAppOverrides() {
        val readers = doc("id" to newId(), "name" to "Readers", "apps" to pkg)
        val policy = doc("mode" to "block", "appGroup" to readers.id)
        val profile = initial().profiles.single().saveSharedGroup(SharedGroup.APPS, null, readers)
            .withInteractive(policy)
        assertEquals("block", profile.learningMode(pkg))
        assertEquals("ask", profile.learningMode("example.other"))
        val mixed = policy.change("apps" to org.json.JSONArray(listOf("example.other")))
        assertEquals("block", profile.withInteractive(mixed).learningMode(pkg))
        assertEquals("block", profile.withInteractive(mixed).learningMode("example.other"))
        assertEquals("ask", profile.withInteractive(mixed.withWatch(pkg, "ask")).learningMode(pkg))
    }

    @Test fun previewWarnsWhenEarlierApprovalsAllowMoreThanTheReviewShows() {
        val selected = setOf(LookupTarget("books.example", false))
        val policy = doc().withGrant(doc("app" to pkg, "domain" to "books.example"), "allow", "same")
            .withGrant(doc("app" to "example.music"), "allow", "unrelated")
            .withGrant(doc("app" to pkg, "domain" to "blocked.example"), "block", "deny")
        val apps = doc("id" to newId(), "name" to "Music", "apps" to "example.audio")
        val profile = initial().profiles.single().saveSharedGroup(SharedGroup.APPS, null, apps)
        val grouped = policy.withGrant(doc("appGroup" to apps.id), "allow", "shared")
        assertNull(profile.withInteractive(grouped).otherApprovals(pkg, selected))
        assertNotNull(profile.withInteractive(grouped).otherApprovals("example.audio", selected))
        val broader = policy.withGrant(doc("network" to "wifi"), "allow", "wide")
        assertTrue(profile.withInteractive(broader).otherApprovals(pkg, selected)!!.contains("outside"))
        val unrestricted = broader.withGrant(doc("app" to pkg), "allow", "all")
        assertTrue(profile.withInteractive(unrestricted).otherApprovals(pkg, selected)!!.contains("every destination"))
    }
}
