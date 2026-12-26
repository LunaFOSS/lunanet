package com.lunanet.app

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class BehaviorComparisonTest {
    private val catalog = DomainCatalog.parse("ads.example\tadvertising\t1\tSample Ads\tExample\t-")
    private val old = HistoryEntry("1", 150, app = "example.reader", domain = "books.example", status = "closed",
        ip = "8.8.8.8", route = "vpn", up = 8, background = false, appVersion = "1", appBuild = 1, recordingSegment = "A")
    private val next = old.copy(id = "2", time = 200, appVersion = "1", appBuild = 2, appUpdated = 200, recordingSegment = "B")
    private val periods = BehaviorPeriods.update(old.app, 200, 100, 250)

    @Test fun updateBoundaryAndSeparateRecordingsDoNotImplyFirstEverUse() = runBlocking {
        val first = old.copy(time = 99, domain = "ads.example", route = "direct")
        val upload = next.copy(domain = first.domain, route = "direct", up = 10_000, background = true)
        val otherApp = next.copy(app = "example.other", domain = "ignore.example")
        val result = periods.compare(listOf(upload, otherApp, next.copy(time = 251), first, old),
            catalog, null, setOf("A"))
        assertEquals(listOf(old), result.before.events)
        assertEquals(listOf(upload), result.after.events)
        assertTrue(result.incomplete)
        assertTrue(result.boundaryChanged)
        assertTrue(result.findings.getValue(BehaviorKind.DESTINATION).single().seenEarlier)
        assertTrue(result.findings.getValue(BehaviorKind.DIRECT).single().seenEarlier)
        assertEquals(first.domain, result.findings.getValue(BehaviorKind.TRACKING).single().value)
        assertEquals(10_000L, result.findings.getValue(BehaviorKind.UPLOAD).single().after)
        assertEquals(0L, result.findings.getValue(BehaviorKind.REDUCED).single().after)
        assertEquals(HistoryFilter.BACKGROUND, result.findings.getValue(BehaviorKind.BACKGROUND).single().query.filters.single())
        val noEvidence = periods.compare(listOf(first, upload), catalog, null)
        assertFalse(noEvidence.comparable)
        assertTrue(noEvidence.findings.isEmpty())
    }

    @Test fun compareRecordedBuildsOfOneAppAndExcludeUnattributedTraffic() = runBlocking {
        val unknown = next.copy(appVersion = "", appBuild = null)
        val other = old.copy(app = "example.audio", appVersion = "2")
        val rows = listOf(old, next, unknown, other)
        val apps = recordedVersions(rows)
        val versions = apps.getValue(old.app)
        assertEquals(listOf(2L, 1L), versions.versions.map { it.build })
        assertEquals(200L, versions.updates.keys.single())
        assertTrue(apps.getValue(other.app).updates.isEmpty())
        val result = BehaviorPeriods.versions(old.app, versions.versions.last(), versions.versions.first())
            .compare(rows, catalog, null)
        assertEquals(listOf(old), result.before.events)
        assertEquals(listOf(next), result.after.events)
        assertEquals(1, result.missingVersions)
        assertTrue(result.findings.isEmpty())
    }

    @Test fun compareArbitraryWholeLocalDatesAndDisjointRollingWindows() {
        val zone = ZoneId.of("America/New_York")
        fun date(value: String) = LocalDate.parse(value).atStartOfDay(zone).toInstant().toEpochMilli()
        val now = date("2026-04-05")
        val a = HistoryQuery(period = HistoryPeriod.CUSTOM, from = "2026-03-08", through = "2026-03-08")
        val b = a.copy(from = "2026-03-30", through = "2026-04-01")
        val pair = BehaviorPeriods.dates(b, a, now, zone, 0)!!
        assertEquals(date("2026-03-08") until date("2026-03-09"), pair.before.times)
        assertEquals(date("2026-03-30") until date("2026-04-02"), pair.after.times)
        assertNull(BehaviorPeriods.dates(a, b, now, zone, 0))
        assertNull(BehaviorPeriods.dates(b, b, now, zone, 0))
        assertNull(BehaviorPeriods.dates(a.copy(through = "invalid"), null, now, zone, 0))
        val rolling = BehaviorPeriods.dates(HistoryQuery(period = HistoryPeriod.HOUR), null, now, zone, 0)!!
        assertEquals((now - 7_200_000) until (now - 3_600_000), rolling.before.times)
        assertEquals((now - 3_600_000)..now, rolling.after.times)
    }

    @Test fun directAndAllowedQueriesUseActualConnectionsAndResolverAddresses() = runBlocking {
        val blocked = old.copy(status = "blocked")
        val direct = next.copy(route = "direct")
        val local = direct.copy(ip = "192.168.1.1")
        val failed = direct.copy(status = "failed")
        val dns = direct.copy(dns = true, ip = "10.0.0.1", details = """{"dnsResolver":"1.1.1.1"}""")
        val rows = listOf(blocked, direct, local, failed, dns, dns.copy(details = ""))
        val result = periods.compare(rows, catalog, null)
        assertFalse(BehaviorKind.DESTINATION in result.findings)
        val public = result.findings.getValue(BehaviorKind.DIRECT).single()
        assertEquals(2L, public.after)
        assertEquals(listOf(direct, dns), public.query.run(result.after.events, 300, ZoneId.of("UTC"))!!.matching)
        val contact = result.findings.getValue(BehaviorKind.CONTACT).single()
        assertEquals(listOf(direct, local), contact.query.run(result.after.events, 300, ZoneId.of("UTC"))!!.matching)
    }

    @Test fun organizationComparisonUsesInstalledOwnersAndSeparatesApps() = runBlocking {
        val data = object : ActivityValues {
            override fun value(field: HistoryField, entry: HistoryEntry) = if (entry.app == old.app) null else when (field) {
                HistoryField.OPERATOR -> "Sample Hosting"
                HistoryField.GHOSTERY_OWNER -> "Sample Ghostery"
                else -> null
            }
            override fun radar(domain: String) = if (domain == "ads.example") mapOf(
                "US" to TrackerInfo(owner = "Sample Radar"), "CA" to TrackerInfo(owner = "Sample Radar"),
            ) else emptyMap()
            override fun listed(source: DatabaseSource, domain: String) = false
        }
        val pair = BehaviorPeriods(BehaviorRange(100L..199L), BehaviorRange(200L..299L))
        val ad = next.copy(domain = "ads.example", visibility = "inferred", app = "example.audio")
        val result = pair.compare(listOf(old, ad), catalog, data)
        assertEquals(ad.app, result.findings.getValue(BehaviorKind.APP).single().value)
        assertEquals("Sample Hosting", result.findings.getValue(BehaviorKind.OPERATOR).single().value)
        val companies = result.findings.getValue(BehaviorKind.COMPANY)
        assertEquals(setOf("Sample Ads", "Sample Ghostery", "Sample Radar"), companies.map { it.value }.toSet())
        assertTrue(companies.all { it.stats.inferred == 1 && it.stats.count == 1 })
    }

    @Test fun radarOwnerReportCannotOfferAnotherSamplesOwnerAsAWatch() = runBlocking {
        val data = object : ActivityValues {
            override fun value(field: HistoryField, entry: HistoryEntry): String? = null
            override fun radar(domain: String) = buildMap {
                put("US", TrackerInfo(owner = "Subject"))
                if (domain == "ads.example") put("CA", TrackerInfo(owner = "Other owner"))
            }
            override fun listed(source: DatabaseSource, domain: String) = false
        }
        val rows = listOf(old, next.copy(domain = "ads.example"))
        val scoped = periods.compare(rows, catalog, data, subjectField = HistoryField.RADAR_OWNER)
        val company = scoped.findings.getValue(BehaviorKind.COMPANY).single()
        assertEquals("Sample Ads", company.value)
        val watch = ReportSubject(HistoryField.RADAR_OWNER, "Subject").scope(company.query)
        assertEquals("Subject", watch.exact[HistoryField.RADAR_OWNER])
        assertEquals(company.value, watch.exact[HistoryField.COMPANY])
        val app = periods.compare(rows, catalog, data, subjectField = HistoryField.APP)
        assertEquals(setOf("Sample Ads", "Other owner"), app.findings.getValue(BehaviorKind.COMPANY).map { it.value }.toSet())
    }

    @Test fun backgroundChangesRequireKnownActivityAndMeaningfulIncrease() = runBlocking {
        val muted = old.copy(background = null)
        val active = next.copy(background = true, count = 4)
        val unrelated = old.copy(domain = "another.example")
        fun enabled(result: BehaviorComparisonResult) = BehaviorKind.BACKGROUND in result.findings
        assertFalse(enabled(periods.compare(listOf(muted, unrelated, active), catalog, null)))
        assertFalse(enabled(periods.compare(listOf(old.copy(background = true, count = 2), active), catalog, null)))
        assertTrue(enabled(periods.compare(listOf(old.copy(background = true), active), catalog, null)))
        assertFalse(enabled(periods.compare(listOf(old.copy(background = true, count = 4), active.copy(count = 7)), catalog, null)))
    }
}
