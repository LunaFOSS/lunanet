package com.lunanet.app

import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class RecurringTrafficTest {
    private val sample = HistoryEntry("event", 1_700_000_000_000, app = "example.reader",
        ip = "192.0.2.1", domain = "sync.example", visibility = "tls",
        status = "closed", destPort = 443, protocol = "tcp", up = 20, down = 80, recordingSegment = "first")

    private fun visit(seconds: Int, row: HistoryEntry = sample) =
        row.copy(id = "$seconds-${row.id}", time = sample.time + seconds * 1000L)

    private fun HistoryQuery.matches(rows: List<HistoryEntry>) =
        requireNotNull(run(rows, sample.time + 1_000_000, ZoneOffset.UTC)).matching

    @Test fun jitterAndParallelRequestsPreserveActualEventsAndKnownStates() = runBlocking {
        val run = listOf(visit(0), visit(1, sample.copy(visibility = "inferred")),
            visit(59, sample.copy(background = false, screenOn = false)),
            visit(120, sample.copy(status = "active", ip = "192.0.2.2", background = true)),
            visit(182, sample.copy(screenOn = true)), visit(240), visit(300),
            visit(302, sample.copy(screenOn = false)))
        val all = run + visit(30, sample.copy(status = "failed")) + visit(500)
        val pattern = recurringTraffic(all.shuffled()).single()
        assertEquals(run.reversed(), pattern.events)
        assertEquals(6, pattern.visits)
        assertEquals(60_000L, pattern.interval)
        assertEquals(58_000L, pattern.shortest)
        assertEquals(62_000L, pattern.longest)
        assertEquals(1, pattern.total.inferred)
        assertEquals(8, pattern.total.count)
        assertEquals(640L, pattern.total.down)
        assertEquals(160L, pattern.total.up)
        assertEquals(1, pattern.background)
        assertEquals(2, pattern.knownActivity)
        assertEquals(2, pattern.screenOff)
        assertEquals(3, pattern.knownScreen)
        // A watch applies to the service, including attempts outside the detected run.
        assertEquals(all.sortedByDescending { it.time }, pattern.query().matches(all))
    }

    @Test fun visitsFromDifferentAppsNamesTransportsPortsAndRecordingsCannotCompleteOneRun() = runBlocking {
        val partial = (0..3).map { visit(it * 60) }
        val others = listOf(sample.copy(app = "example.other"), sample.copy(domain = "store.example"),
            sample.copy(protocol = "udp"), sample.copy(destPort = 8443), sample.copy(recordingSegment = "second"),
            sample.copy(dns = true, dnsResult = "NOERROR"))
        assertTrue(recurringTraffic(partial + others.map { visit(240, it) }).isEmpty())
        val complete = partial + visit(240)
        val extra = others.map { visit(300, it) }
        val pattern = recurringTraffic(complete + extra).single()
        assertEquals(complete.reversed(), pattern.events)
        assertEquals((complete + extra.single { it.recordingSegment == "second" }).reversed(), pattern.query().matches(complete + extra))
    }

    @Test fun dnsAndIpOnlyConnectionsHaveSeparateReusableFilters() = runBlocking {
        val dns = sample.copy(id = "dns", dns = true, dnsResult = "NOERROR", dnsType = "A")
        val ip = sample.copy(id = "ip", domain = "")
        val questions = (0..5).flatMap { listOf(visit(it * 30, dns),
            visit(it * 30 + 1, dns.copy(id = "other", dnsType = "AAAA", dnsResult = "NODATA"))) }
        val connections = (0..4).map { visit(it * 60, ip) }
        val rows = questions + connections + visit(60) + visit(60, ip.copy(ip = "192.0.2.2"))
        val patterns = recurringTraffic(rows)
        assertEquals(listOf(6, 5), patterns.map { it.visits })
        assertEquals(questions.reversed(), patterns.first().query().matches(rows))
        assertEquals(connections.reversed(), patterns.last().query().matches(rows))
    }

    @Test fun avoidsBurstRetryUnknownAppAndIrregularFalsePositives() = runBlocking {
        for (row in listOf(sample.copy(status = "failed"), sample.copy(status = "blocked"),
            sample.copy(status = "active", up = 0, down = 0), sample.copy(dns = true, dnsCode = "SERVFAIL"),
            sample.copy(dns = true, dnsCode = "NXDOMAIN"), sample.copy(app = ""))) {
            assertTrue(recurringTraffic((0..10).map { visit(it * 60, row) }).isEmpty())
        }
        assertTrue(recurringTraffic((0..200).map { visit(it) }).isEmpty())
        assertTrue(recurringTraffic((0..10).map { visit(it * 9) }).isEmpty())
        assertTrue(recurringTraffic(listOf(0, 60, 120, 197, 240, 310, 390, 460, 480).map { visit(it) }).isEmpty())
    }

    @Test fun findsEachScheduleWithoutBridgingLongGapsOrCountingUnrelatedTraffic() = runBlocking {
        val short = (0..4).map { visit(it * 60) }
        val long = (0..4_999).map { visit(4_000 + it * 30) }
        val rows = listOf(visit(-23), visit(1_000)) + short + long
        val patterns = recurringTraffic(rows.reversed())
        assertEquals(listOf(30_000L, 60_000L), patterns.map { it.interval })
        assertEquals(long.reversed(), patterns.first().events)
        assertEquals(short.reversed(), patterns.last().events)
    }
}
