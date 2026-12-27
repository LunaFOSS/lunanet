package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ActivityLinksTest {
    private val links = ActivityLinks()
    private val dns = HistoryEntry("query", 1000, duration = 40, dns = true, dnsType = "A", domain = "desk.example",
        app = "example.reader", dnsAnswers = listOf("192.0.2.17", "192.0.2.18"), status = "closed")
    private val flow = HistoryEntry("flow", 1100, app = dns.app, ip = dns.dnsAnswers.first(), domain = dns.domain,
        visibility = "tls", destPort = 443, protocol = "tcp", duration = 500, status = "closed")

    @Test fun sharedResolverAndDifferentObservedNamePreserveTheRecordedEvidenceInBothDirections() = runBlocking {
        val shared = dns.copy(app = "android")
        val connection = flow.copy(time = 250_000, domain = "reader.example",
            details = doc("lookupId" to dns.id, "lookupTime" to 1039L, "lookupScope" to "shared",
                "firstReceivedMs" to 202, "openMs" to 17).toString())
        val rows = listOf(shared, connection, flow.copy(id = "another", app = "other.app"))
        val linked = links.related(shared, rows).single()
        assertEquals(connection, linked.row)
        assertTrue("Name differs" in linked.reason && "Shared resolver" in linked.reason)
        assertEquals(shared, links.related(connection, rows).single().row)
        val steps = flowSteps(connection, connection.detailFields(), shared)
        assertEquals(listOf(1000L, 1039L, 250000L, 250017L, 250202L, 250500L), steps.map { it.at })
        assertFalse(steps.any { it.label == "First data sent" })
        val removed = rows.drop(1)
        assertTrue(links.related(connection, removed).isEmpty())
        assertNull(links.lookup(removed, shared.id))
    }

    @Test fun onlyNearbyAttemptsInTheSameContextAreInferredAndAddressReuseIsNotEnough() = runBlocking {
        val retry = flow.copy(id = "retry", time = 1400)
        val failed = flow.copy(id = "failed", status = "failed", duration = 80)
        val alternate = flow.copy(id = "ipv6", time = 1600, ip = "2001:db8::17")
        val rows = listOf(failed, alternate, retry, dns, flow.copy(id = "different", domain = "other.example"),
            flow.copy(id = "older", recordingSegment = "prior"), flow.copy(id = "otherApp", app = "example.player"),
            flow.copy(id = "otherPort", destPort = 143), flow.copy(id = "roaming", network = "mobile"),
            flow.copy(id = "later", time = 64_000), flow.copy(id = "switched", ssid = "work"))
        val links = links.related(retry, rows)
        assertEquals(listOf(dns, failed, alternate), links.map { it.row })
        assertEquals(listOf("Same name and answer", "Possible retry", "Alternate address"), links.map { it.reason })
    }

    @Test fun dnsFailuresLinkRetriesAfterCompletionAndOnlyEarlierMatchingAnswersSuggestUnnamedFlows() = runBlocking {
        val timeout = dns.copy(id = "timeout", dnsResult = "TIMEOUT", duration = 65_000, dnsAnswers = emptyList())
        val answer = dns.copy(time = 66_010)
        val unnamed = flow.copy(domain = "", visibility = "", time = 66_050)
        val tooEarly = unnamed.copy(id = "early", time = 66_030)
        val rows = listOf(timeout, answer, unnamed, tooEarly)
        assertEquals(listOf("Possible DNS retry", "Answer IP only"), links.related(answer, rows).map { it.reason })
        assertEquals(answer, links.related(unnamed, listOf(timeout, answer)).single().row)
    }

    @Test fun indexRejectsHashCollisionsDeduplicatesRepeatedAnswersAndTracksTheLiveRows() = runBlocking {
        val original = dns.copy(id = "Aa", dnsAnswers = listOf(flow.ip, flow.ip))
        val other = dns.copy(id = "BB", domain = "other.example", dnsAnswers = emptyList())
        val closed = listOf(other, original)
        val rows = LiveHistoryRows(listOf(flow.copy(status = "active")), closed)
        assertEquals(original, links.lookup(rows, original.id))
        assertEquals(1, links.related(original, rows).size)
        assertEquals(1, links.summary(flow, rows).lookups)
        assertEquals(1, links.summary(flow, rows).usage.count)
        assertTrue(links.related(original, LiveHistoryRows(emptyList(), closed)).isEmpty())
        assertNull(links.lookup(listOf(other), original.id))
    }

    @Test fun requestAndResponseHitsUseOriginalBytesAcrossChunksInterimRepliesAndMultibyteText() = runBlocking {
        val head = "POST /coffee HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n4\r\ntext\r\n0\r\nX-ID: 5\r\n\r\n"
        val second = "GET /café HTTP/1.1"
        val sent = (head + second + "\r\n\r\n").encodeToByteArray()
        val interim = "HTTP/1.1 100 Continue\r\n\r\n"
        val firstReply = "HTTP/1.1 200 OK"
        val received = (interim + firstReply + "\r\nContent-Length: 0\r\n\r\nHTTP/1.1 204 Done\r\n\r\n").encodeToByteArray()
        val exchanges = readHttp(sent, received).exchanges
        val outgoing = exchanges[1].request.lineHit("sent")
        val incoming = requireNotNull(exchanges.first().response).lineHit("received")
        val parts = CaptureParts.inline(CapturedBytes.preview(sent, received, false))
        fun MatchBytes.text() = bytes.copyOfRange(range.first, range.last + 1).decodeToString()
        assertEquals(second, parts.matchBytes(outgoing)?.text())
        assertEquals(firstReply, parts.matchBytes(incoming)?.text())
        assertEquals(head.length.toLong(), outgoing.offset)
        assertEquals(interim.length.toLong(), incoming.offset)
    }
}
