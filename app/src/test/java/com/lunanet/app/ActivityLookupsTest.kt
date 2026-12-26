package com.lunanet.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ActivityLookupsTest {
    @get:Rule val directory = TemporaryFolder()
    private val ghostery = DatabaseSource.GHOSTERY
    private val radar = DatabaseSource.RADAR
    private val entry = HistoryEntry("event", 1, ip = "8.8.8.8", domain = "sub.sample.example")

    private fun lookups() = ActivityLookups(IpDatabases(ApplicationProvider.getApplicationContext<Context>()),
        ActivityTrackers { directory.root })

    @Test fun onlyPublicConnectionsHaveOperatorData() {
        val values = lookups().snapshot()
        assertEquals("AS15169", values.value(HistoryField.ASN, entry))
        assertTrue(values.value(HistoryField.OPERATOR, entry).orEmpty().contains("Google", true))
        assertEquals("", values.value(HistoryField.ASN, entry.copy(dns = true)))
        for (ip in listOf("", "bad address", "192.168.1.1", "fd00::1", "2001:db8::1")) {
            assertEquals("", values.value(HistoryField.OPERATOR, entry.copy(ip = ip)))
        }
        assertNull(values.value(HistoryField.CITY, entry))
        assertNull(values.value(HistoryField.REGION, entry))
    }

    @Test fun lookupReadersOpenIndependentlyAndKeepTheSameEditionAcrossRefreshes() {
        val lookup = lookups()
        val first = lookup.snapshot()
        assertFalse(first.listed(radar, entry.domain))
        assertNull(first.value(HistoryField.RADAR_COOKIES, entry))
        val info = TrackerInfo(service = "Example service", owner = "Owner A", category = "Category A")
        val index = ghostery.trackerIndex(directory.root)
        index.install(mapOf("sample.example" to info)) {}
        assertTrue(first.listed(ghostery, entry.domain))
        assertEquals(info.service, first.value(HistoryField.GHOSTERY_SERVICE, entry.copy(dns = true)))
        assertEquals(info.owner, first.value(HistoryField.GHOSTERY_OWNER, entry))
        assertEquals(info.category, first.value(HistoryField.GHOSTERY_CATEGORY, entry))
        assertEquals("", first.value(HistoryField.GHOSTERY_SERVICE, entry.copy(domain = "other.example")))
        index.install(mapOf("different.example" to info)) {}
        val next = lookup.snapshot()
        assertEquals(info.owner, next.value(HistoryField.GHOSTERY_OWNER, entry))
        assertFalse(next.listed(ghostery, "different.example"))
        val fresh = lookups().snapshot()
        assertTrue(fresh.listed(ghostery, "different.example"))
        assertFalse(fresh.listed(ghostery, entry.domain))
    }

    @Test fun trackerMetricsCombineWithCategoryFiltersAndDistinguishMissingScores() {
        val info = TrackerInfo(owner = "Example", category = "Analytics, Advertising", cookies = 0.3, fingerprinting = 2)
        radar.trackerIndex(directory.root).install(mapOf(
            "sample.example" to info,
            "none.example" to info.copy(cookies = 0.0, fingerprinting = 0),
            "unknown.example" to TrackerInfo(),
        )) {}
        val none = entry.copy(id = "none", domain = "none.example")
        val unknown = entry.copy(id = "unknown", domain = "unknown.example")
        val lookup = lookups()
        val values = lookup.snapshot()
        assertEquals("Analytics, Advertising", values.value(HistoryField.RADAR_CATEGORY, entry))
        assertEquals("Example", values.value(HistoryField.RADAR_OWNER, entry))
        assertEquals("Cookies observed", values.value(HistoryField.RADAR_COOKIES, entry))
        assertEquals("Possible", values.value(HistoryField.RADAR_FINGERPRINT, entry))
        for (field in listOf(HistoryField.RADAR_COOKIES, HistoryField.RADAR_FINGERPRINT)) {
            assertEquals("None observed", values.value(field, none))
            assertEquals("", values.value(field, unknown))
        }
        val query = HistoryQuery(filters = setOf(HistoryFilter.RADAR), exact = mapOf(
            HistoryField.RADAR_COOKIES to "Cookies observed", HistoryField.RADAR_CATEGORY to "Advertising"))
        val result = query.run(listOf(entry, none, unknown), 10L, ZoneOffset.UTC, lookups = lookup)
        assertEquals(listOf(entry), result?.matching)
        val grouped = HistoryQuery(group = HistoryField.RADAR_CATEGORY)
        val summary = grouped.run(listOf(entry, none), 10L, ZoneOffset.UTC, lookups = lookup)!!
        assertEquals(2, summary.total.count)
        assertEquals(setOf("Analytics", "Advertising"), summary.groups.map { it.name }.toSet())
        for (group in summary.groups) {
            val details = grouped.drillDown(group.name).run(listOf(entry, none), 10L, ZoneOffset.UTC, lookups = lookup)!!
            assertEquals(group.summary, details.total)
        }
    }

    @Test fun radarGroupsAndFiltersUseTheSameRegionalMatches() = runBlocking {
        val us = TrackerInfo(owner = "Owner, Inc.", category = "Analytics, Advertising", cookies = 0.0)
        val gb = us.copy(category = "Analytics, Social", cookies = 0.1)
        radar.trackerIndex(directory.root).installRadar(mapOf(
            "US" to mapOf("sample.example" to us),
            "GB" to mapOf("sub.sample.example" to gb, "gb.example" to gb),
        )) {}
        val lookup = lookups()
        val gbOnly = entry.copy(id = "gb", domain = "gb.example")
        val missing = entry.copy(id = "missing", domain = "elsewhere.example")
        val rows = listOf(entry, gbOnly, missing)
        val sample = HistoryField.RADAR_SAMPLE
        val category = HistoryField.RADAR_CATEGORY
        val cookies = HistoryField.RADAR_COOKIES
        val grouped = HistoryQuery(filters = setOf(HistoryFilter.RADAR), group = sample)
        fun results(query: HistoryQuery) = query.run(rows, 10L, ZoneOffset.UTC, lookups = lookup)!!
        fun counts(query: HistoryQuery) = results(query).groups.associate { it.name to it.summary.count }
        assertEquals(2, results(grouped).total.count)
        assertEquals(mapOf("US" to 1, "GB" to 2), counts(grouped))
        val samples = sample.recordedValues(rows, emptyMap(), null, data = lookup.snapshot())
        assertEquals(countryLabel("GB"), samples.single { it.raw == "GB" }.title)
        assertEquals(mapOf("Owner, Inc." to 2), counts(grouped.copy(group = HistoryField.RADAR_OWNER)))
        assertEquals(mapOf("Analytics" to 2, "Advertising" to 1, "Social" to 2), counts(grouped.copy(group = category)))
        for (group in results(grouped).groups) {
            assertEquals(group.summary, results(grouped.drillDown(group.name)).total)
        }
        assertEquals(listOf(missing), results(HistoryQuery(exact = mapOf(sample to ""))).matching)
        val observed = mapOf(cookies to "Cookies observed")
        assertEquals(mapOf("GB" to 2), counts(grouped.copy(exact = observed)))
        assertTrue(results(grouped.copy(exact = observed + (category to "Advertising"))).matching.isEmpty())
        assertTrue(results(grouped.copy(exact = observed).drillDown("US")).matching.isEmpty())
        val choices = category.recordedValues(rows, emptyMap(), null, data = lookup.snapshot(), exact = observed)
        assertEquals(mapOf("Analytics" to 2, "Social" to 2), choices.associate { it.raw to it.count })
    }

    @Test fun reportGroupsDrilldownsAndWatchesRequireTheSameOwnerAndCategoryInOneSample() = runBlocking {
        radar.trackerIndex(directory.root).installRadar(mapOf(
            "US" to mapOf(entry.domain to TrackerInfo(owner = "News", category = "Social")),
            "GB" to mapOf(entry.domain to TrackerInfo(owner = "Other", category = "Analytics")),
        )) {}
        val lookup = lookups()
        val subject = ReportSubject(HistoryField.RADAR_OWNER, "News")
        val field = HistoryField.RADAR_CATEGORY
        fun match(query: HistoryQuery) = query.run(listOf(entry), 10L, ZoneOffset.UTC, lookups = lookup)!!
        assertEquals("Social", match(HistoryQuery(group = field).forReportRows(subject)).groups.single().name)
        for (value in listOf("Social", "Analytics")) {
            val selector = groupSelector(field, value)
            val evidence = match(selector.forReportRows(subject)).matching
            assertEquals(value == "Social", evidence.isNotEmpty())
            assertEquals(evidence, match(subject.scope(selector)).matching)
        }
    }

    @Test fun corruptedDirectoryDoesNotMatchAnUnknownValue() {
        radar.file(directory.root).writeBytes(byteArrayOf(0, 0))
        val lookup = lookups()
        val query = HistoryQuery(exact = mapOf(HistoryField.RADAR_OWNER to ""))
        assertNull(lookup.snapshot().value(HistoryField.RADAR_OWNER, entry))
        assertEquals(emptyList<HistoryEntry>(), query.run(listOf(entry), 10L, ZoneOffset.UTC, lookups = lookup)?.matching)
    }
}
