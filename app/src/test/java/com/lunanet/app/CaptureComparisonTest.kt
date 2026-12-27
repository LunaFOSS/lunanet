package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class CaptureComparisonTest {
    private val base = OfflineFlow(
        HistoryEntry("0", 1, protocol = "tcp", ip = "192.0.2.7", destPort = 443, domain = "news.example",
            visibility = "tls", up = 500, down = 500),
        "192.0.2.1", 0, 8, 0, 1_000, 2_000, CaptureOutcome.OBSERVED,
    )

    @Test fun changingAddressAndTransportPreservesTheNameAndItsEvidence() = runBlocking {
        val moved = base.copy(entry = base.entry.copy(ip = "192.0.2.8", domain = "NEWS.example.",
            visibility = "dns", protocol = "udp", down = 1_200))
        val dns = base.copy(entry = base.entry.copy(id = "1", dns = true, ip = "192.0.2.53", destPort = 53))
        val left = listOf(base)
        val right = listOf(moved, dns)
        val byAddress = CaptureDiff.compare(left, right, CaptureGroup.IP)
        assertEquals(2, byAddress.added)
        assertEquals(listOf(base.entry.ip), byAddress.select(CaptureFilter.REMOVED, CaptureSort.NAME, "").map { it.name })
        val byName = CaptureDiff.compare(left, right, CaptureGroup.NAME)
        val group = byName.select(CaptureFilter.BOTH, CaptureSort.BYTES, "NewS").single()
        assertEquals(700L, group.byteDelta)
        assertEquals(1_200L, group.after.received)
        assertEquals(1, group.after.inferred)
        assertEquals(2, byName.totals.after.flows)
        assertEquals(listOf(moved), CaptureGroup.NAME.matching(right, group.name))
        assertEquals(listOf(dns), CaptureGroup.DNS.matching(right, group.name))
        val ports = CaptureDiff.compare(left, right, CaptureGroup.SERVICE)
        assertEquals("UDP 443", ports.select(CaptureFilter.ADDED, CaptureSort.NAME, "443").single().name)
    }

    @Test fun missingRepliesNeverCountAsResetsOrDnsErrors() = runBlocking {
        val dns = base.copy(entry = base.entry.copy(id = "1", dns = true, destPort = 53, ip = "192.0.2.53"),
            outcome = CaptureOutcome.DNS_ERROR)
        val reset = base.copy(outcome = CaptureOutcome.RESET)
        val unanswered = base.copy(entry = base.entry.copy(id = "2", ip = "192.0.2.16"), outcome = CaptureOutcome.NO_REPLY)
        val after = listOf(unanswered, reset, dns)
        val report = CaptureDiff.compare(listOf(base), after, CaptureGroup.IP)
        for ((filter, expected) in listOf(CaptureFilter.ERRORS to dns, CaptureFilter.RESETS to reset,
            CaptureFilter.UNANSWERED to unanswered)) {
            val key = report.select(filter, CaptureSort.BYTES, "").single().name
            assertEquals(listOf(expected), CaptureGroup.IP.matching(after, key))
        }
    }

    @Test fun timingUsesTheObservedSpanAndComparesOnlyTimedFlowsOnBothSides() = runBlocking {
        val timed = base.copy(firstMicros = 5_000, lastMicros = 9_000)
        val single = base.copy(packets = 1, firstMicros = 1_000, lastMicros = 1_000)
        val missing = base.copy(entry = base.entry.copy(ip = "192.0.2.21"), firstMicros = null, lastMicros = null)
        val partial = base.copy(entry = base.entry.copy(details = """{"untimed":1}"""))
        val report = CaptureDiff.compare(listOf(base, missing), listOf(timed, missing, single, partial), CaptureGroup.IP)
        val groups = report.select(CaptureFilter.ALL, CaptureSort.DURATION, "")
        assertEquals(8_000L, report.totals.after.spanMicros)
        assertEquals(1, report.totals.after.timedFlows)
        assertEquals(3_000L, groups.first().durationDelta)
        assertNull(groups.last().durationDelta)
        assertEquals(4_000L, report.totals.after.bytes)
    }
}
