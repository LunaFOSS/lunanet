package com.lunanet.app

import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ActivityReportTest {
    private val pkg = "example.reader"
    private val zone = ZoneOffset.UTC
    private val catalog = DomainCatalog.parse("ads.example\tadvertising\t1\tSample Ads\tExample\t-")
    private val event = HistoryEntry("reader", 12_000, app = pkg, status = "closed", up = 8, background = true,
        domain = "ads.example", ip = "192.0.2.1", rule = "First", recordingSegment = "A", recordingIndex = 1,
        details = """{"matches":["First","Second","First"],"interactive":"temporary"}""")
    private val second = event.copy(id = "news", app = "example.news", recordingIndex = 2, details = "",
        visibility = "tls", background = null, rule = "", up = 100, time = 15_000)
    private val blocked = event.copy(id = "dns", time = 16_000, details = "", rule = "Second", dns = true, up = 0,
        status = "blocked", blocked = 1, background = false, recordingIndex = 3)
    private val sample = listOf(blocked, second, event, second.copy(id = "unrelated", domain = "news.example", recordingIndex = 4))

    @Test fun companyReportCountsEachEventOnceAndKeepsEveryMatchedRule() = runBlocking {
        val query = HistoryQuery(exact = mapOf(HistoryField.COMPANY to "Sample Ads"), group = HistoryField.APP)
        val data = query.run(sample, 20_000, zone, catalog = catalog)!!.reportData(query, zone, 0)
        assertEquals(3, data.result.total.count)
        assertEquals(108L, data.result.total.up)
        assertEquals(1, data.result.total.inferred)
        assertEquals(2, data.statistics.apps.size)
        val findings = data.result.reportFindings(catalog)
        assertEquals(3, findings.highlights.getValue("Ads and tracking").events.size)
        assertEquals(listOf(event), findings.highlights.getValue("Background").events)
        assertEquals(listOf(blocked), findings.highlights.getValue("DNS lookups").events)
        assertEquals(listOf(blocked), findings.highlights.getValue("Blocked").events)
        assertEquals(listOf(event), findings.rules.single { it.title == "First" }.events)
        assertEquals(listOf(blocked, event), findings.rules.single { it.title == "Second" }.events)
        assertEquals(listOf(event), findings.decisions.single().events)
        for (bucket in data.statistics.timeline) {
            val rows = data.result.matching.filter { it.time in bucket.start until bucket.end }
            assertEquals(bucket.summary.count, rows.size)
            assertEquals(bucket.summary.up, rows.sumOf { it.up })
        }
    }

    @Test fun liveWatchRetainsTheFindingAndItsSubjectAcrossSettingsRoundTrip() = runBlocking {
        val subject = ReportSubject(HistoryField.APP, pkg)
        val change = HistoryQuery(HistoryPeriod.CUSTOM, "2026-04-01", "2026-04-04",
            filters = setOf(HistoryFilter.UPLOAD, HistoryFilter.BACKGROUND),
            exact = mapOf(HistoryField.DESTINATION to event.domain, HistoryField.PORT to "443"))
        val watch = subject.scope(change).withPeriod(HistoryPeriod.HOUR)
        val saved = SavedActivityView(newId(), "Reader uploads", HistorySource.EVENTS, watch, alert = ActivityAlert())
        val actual = initial().withActivityView(saved).activityViews().single().query
        assertEquals("", actual.from)
        val row = event.copy(destPort = 443)
        val records = listOf(row, row.copy(app = "example.other"), row.copy(up = 0), event, row.copy(background = false))
        assertEquals(listOf(row), actual.run(records, 30_000, zone)!!.matching)
        val rule = requireNotNull(actual.reportRule(records, emptyMap()))
        assertEquals(pkg, rule.text("apps"))
        assertEquals("=ads.example", rule.text("domains"))
        assertEquals("443", rule.text("ports"))
        assertEquals("background", rule.text("phase"))
        assertFalse(rule.optBoolean("matchAnyTarget"))
        val org = ReportSubject(HistoryField.ASN, "AS64500")
        val both = org.scope(groupSelector(HistoryField.APP, pkg))
        val combined = requireNotNull(both.reportRule(listOf(row), emptyMap()))
        assertEquals("64500", combined.text("asns"))
        assertEquals(pkg, combined.text("apps"))
    }

    @Test fun gapsAreMeasuredAcrossAllAppsBeforeNarrowingToTheSelectedSubject() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as NetApplication
        val state = HistoryState(events = sample)
        val trackers = ActivityTrackers { app.noBackupFilesDir }
        val complete = reportSnapshot(state, app.ipDatabases.value, trackers)
        assertTrue(complete.incomplete.isEmpty())
        assertEquals(2, complete.select(ReportSubject(HistoryField.APP, pkg).query).matching.size)
        val pruned = reportSnapshot(state.copy(events = sample - second), app.ipDatabases.value, trackers)
        assertEquals(setOf("A"), pruned.incomplete)
    }

    @Test fun partialReportKeepsCaptureFlagsWithoutBytesOrPrematureGapFindings() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as NetApplication
        val capture = CapturedBytes.preview(byteArrayOf(1, 2, 3), byteArrayOf(), false)
        val state = HistoryState(restoring = true, events = listOf(second.copy(payload = capture), blocked))
        val preview = reportSnapshot(state, app.ipDatabases.value, ActivityTrackers { app.noBackupFilesDir })
        assertTrue(preview.partial)
        assertTrue(preview.incomplete.isEmpty())
        val captured = preview.select(HistoryQuery(filters = setOf(HistoryFilter.CAPTURED))).matching.single()
        assertEquals(second.id, captured.id)
        assertNull(captured.payload)
    }

    @Test fun ownerDraftUsesCompanyOrTheExactObservedNamesWhenIdUnavailable() = runBlocking {
        val builtIn = ReportSubject(HistoryField.COMPANY, "Sample Ads").query
        val single = requireNotNull(builtIn.reportRule(listOf(event), catalog.companies("")))
        assertEquals("1", single.text("company"))
        assertTrue(single.text("domains").isEmpty())
        val tracker = ReportSubject(HistoryField.RADAR_OWNER, "News").query
        val draft = requireNotNull(tracker.reportRule(sample, emptyMap()))
        assertEquals(setOf("=ads.example", "=news.example"), ruleItems(draft.text("domains")).toSet())
        val dns = groupSelector(HistoryField.DNS_RESPONSE, requireNotNull(blocked.dnsResponse).name)
        assertEquals(setOf(blocked.dnsResponse), dns.dnsResponses)
        assertTrue(dns.exact.isEmpty())
    }

    @Test fun anOutcomeOnlyFilterNeverProposesAnAppWideBlock() = runBlocking {
        val subject = ReportSubject(HistoryField.APP, pkg)
        for (filter in listOf(HistoryFilter.BLOCKED, HistoryFilter.DIRECT_PUBLIC, HistoryFilter.DNS)) {
            val query = subject.scope(HistoryQuery(filters = setOf(filter)))
            assertNull(query.reportRule(sample, emptyMap()))
            val selected = parseLookupTarget(event.domain)
            val rule = requireNotNull(query.reportRule(sample, emptyMap(), selected))
            assertEquals(pkg, rule.text("apps"))
            assertEquals("=ads.example", rule.text("domains"))
            assertTrue(rule.isNull("route"))
            assertEquals("Choose a connection.", rule.ruleProblem(false))
        }
        assertNull(subject.scope(groupSelector(HistoryField.DOMAIN, "")).reportRule(sample, emptyMap()))
        assertNull(subject.scope(groupSelector(HistoryField.DESTINATION, "*.example")).reportRule(sample, emptyMap()))
    }
}
