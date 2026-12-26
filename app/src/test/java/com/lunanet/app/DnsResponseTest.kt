package com.lunanet.app

import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class DnsResponseTest {
    private val lookup = HistoryEntry("lookup", 500, dns = true, status = "closed", network = "wifi", dnsType = "HTTPS")
    private val connection = HistoryEntry("tcp", 600, protocol = "tcp", network = "wifi", status = "closed")

    private fun HistoryQuery.select(vararg events: HistoryEntry) =
        requireNotNull(run(events.toList(), 1000, ZoneOffset.UTC)).matching.map { it.id }.toSet()

    @Test fun pendingPollsBecomeOneCompletedLookupWithoutCountingTheQuestionTwice() {
        val book = HistoryBook()
        val pending = lookup.copy(status = "active", dnsResult = "PENDING", up = 37)
        val done = pending.copy(status = "closed", dnsCode = "NOERROR", dnsResult = "NODATA", down = 54)
        val onlyPending = HistoryQuery(dnsResponses = setOf(DnsResponse.PENDING))
        fun poll(event: HistoryEntry, ms: Long) {
            val row = requireNotNull(event.metadata().historyEntry())
            book.accept(sequenceOf(row), ms, ms, ZoneOffset.UTC)
        }
        poll(pending, 1000)
        poll(pending.copy(duration = 1000), 2000)
        assertEquals(1, book.totals.active)
        assertEquals(0, book.snapshot().completedCount)
        assertEquals(setOf(pending.id), onlyPending.select(book.snapshot().events.single()))
        poll(done, 3000)
        val finished = book.snapshot()
        assertEquals(0, book.totals.active)
        assertEquals(1, finished.completedCount)
        assertEquals(DnsResponse.NODATA, finished.events.single().dnsResponse)
        assertTrue(onlyPending.select(finished.events.single()).isEmpty())
        assertEquals(1, finished.daily.single().count)
        assertEquals(37L, book.totals.up)
        assertEquals(54L, book.totals.down)
        assertEquals(91L, finished.daily.single().bytes)
    }

    @Test fun captureRetainsClassifiedOutcomesSeparatelyFromTheWireCode() {
        val timeout = doc("id" to "slow", "time" to 4, "status" to "failed", "dns" to true,
            "dnsResult" to "TIMEOUT", "dnsCode" to "SERVFAIL", "details" to doc("dnsLocalReply" to true))
        val recorded = requireNotNull(timeout.historyEntry())
        val event = requireNotNull(recorded.metadata().historyEntry())
        assertEquals(DnsResponse.TIMEOUT, event.dnsResponse)
        assertEquals("SERVFAIL", event.dnsCode)
        val failed = lookup.copy(id = "failed-server", dnsCode = "SERVFAIL")
        val query = HistoryQuery(dnsResponses = setOf(DnsResponse.SERVFAIL))
        assertEquals(setOf("failed-server"), query.select(event, failed))
        assertEquals(setOf("slow"), HistoryQuery(search = "timeout").select(event, failed))
    }

    @Test fun nonAddressAnswersAndMissingCodesNeverImplyAnEmptyDnsAnswer() {
        val https = lookup.copy(dnsCode = "NOERROR")
        assertEquals(DnsResponse.NOERROR, https.dnsResponse)
        assertEquals(DnsResponse.NODATA, https.copy(dnsResult = "NODATA").dnsResponse)
        assertEquals(DnsResponse.REFERRAL, https.copy(dnsResult = "REFERRAL").dnsResponse)
        assertEquals(DnsResponse.TRUNCATED, https.copy(dnsResult = "TRUNCATED").dnsResponse)
        assertEquals(DnsResponse.OTHER_ERROR, lookup.copy(dnsCode = "YXDOMAIN").dnsResponse)
        assertEquals(DnsResponse.PENDING, lookup.copy(status = "active").dnsResponse)
        assertEquals(DnsResponse.UNKNOWN, lookup.dnsResponse)
        assertEquals(setOf("lookup"), HistoryQuery(dnsResponses = setOf(DnsResponse.UNKNOWN)).select(lookup, connection))
        assertFalse(HistoryTab.DNS_RESPONSE in ActivityFilterOptions(HistorySource.DAILY, true, HistoryQuery(), emptySet()).tabs)
    }

    @Test fun responseChoicesComposeWithActionAndNetworkAndDrillDownUsesTheSameOutcome() {
        val refusal = lookup.copy(id = "remote", dnsResult = "REFUSED")
        val local = refusal.copy(id = "local", status = "blocked", blocked = 1)
        val missing = lookup.copy(id = "missing", dnsCode = "NXDOMAIN")
        val rows = arrayOf(local, refusal, missing, missing.copy(id = "cell", network = "mobile"), connection)
        val combined = HistoryQuery(filters = setOf(HistoryFilter.WIFI))
            .withResponses(setOf(DnsResponse.REFUSED, DnsResponse.NXDOMAIN))
        assertEquals(setOf("remote", "missing", "local"), combined.select(*rows))
        assertEquals(setOf("local"), combined.toggle(HistoryFilter.BLOCKED).select(*rows))
        assertEquals(setOf("tcp"), combined.toggle(HistoryFilter.CONNECTIONS).select(*rows))
        val query = HistoryQuery().groupByField(HistoryField.DNS_RESPONSE)
        val counts = requireNotNull(query.run(rows.toList(), 1000, ZoneOffset.UTC)).groups.associate { it.name to it.summary.count }
        assertEquals(mapOf("REFUSED" to 2, "NXDOMAIN" to 2, "" to 1), counts)
        assertEquals(setOf("remote", "local"), query.drillDown("REFUSED").select(*rows))
        assertEquals(setOf("tcp"), query.drillDown("").select(*rows))
    }

    @Test fun backNeverResurrectsAnIndividuallyRemovedResponse() {
        val state = HistoryView(HistoryQuery())
        state.change(state.query.withResponses(setOf(DnsResponse.NOERROR)))
        state.change(state.query.withResponses(setOf(DnsResponse.NOERROR, DnsResponse.NODATA)))
        state.change(state.query.toggle(HistoryFilter.WIFI))
        state.change(state.query.withResponses(setOf(DnsResponse.NODATA)))
        state.back()
        assertEquals(setOf(DnsResponse.NODATA), state.query.dnsResponses)
        state.back()
        assertEquals(HistoryQuery(), state.query)
        assertFalse(state.canUndo)
    }
}
