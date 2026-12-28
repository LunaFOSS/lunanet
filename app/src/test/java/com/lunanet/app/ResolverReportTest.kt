package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ResolverReportTest {
    private val endpoint = "192.0.2.53#https://dns.example/dns-query"
    private val base = doc("dnsEndpoint" to endpoint, "dnsTransport" to "https", "dnsElapsedMs" to 12)
    private val event = HistoryEntry("dns", 1, duration = 5050, route = "vpn", tunnel = "Home", protocol = "udp",
        dns = true, dnsResult = "NOERROR", status = "closed", details = base.toString())

    @Test fun previousAttemptsAndLocalRefusalsStaySeparateFromServerAnswers() = runBlocking {
        val previous = JSONArray(listOf(
            doc("route" to "direct", "server" to endpoint, "result" to "TIMEOUT", "ms" to 4000),
            doc("route" to "vpn", "name" to "Home", "server" to endpoint, "result" to "OTHER_ERROR", "ms" to 520,
                "backup" to true)
        ))
        val retried = base.change("attempts" to 3, "dnsPrevious" to previous, "dnsBackupRoute" to true)
        val report = resolverReport(listOf(
            event.copy(details = retried.toString()),
            event.copy(dnsResult = "REFUSED", details = base.change("dnsElapsedMs" to 0).toString()),
            event.copy(dnsResult = "REFUSED", status = "blocked", reason = DNS_PROTECTION, details = base.toString()),
            event.copy(status = "failed", dnsResult = "TIMEOUT", dnsCode = "SERVFAIL"),
            event.copy(status = "failed", dnsResult = "TIMEOUT", details = base.change("dnsInterrupted" to true).toString()),
            event.copy(status = "active"),
            event.copy(status = "blocked", details = base.change("dnsElapsedMs" to null).toString()),
            event.copy(details = doc("dnsTransport" to "magic").toString()),
        ))
        val direct = report.servers.single { it.key.route == "direct" }
        assertEquals(1, direct.attempts)
        assertEquals(1, direct.timeouts)
        assertNull(direct.averageMs)
        val vpn = report.servers.single { it.key.route == "vpn" }
        assertEquals(6, vpn.attempts)
        assertEquals(2, vpn.backups)
        assertEquals(1, vpn.failed)
        assertEquals(1, vpn.timeouts)
        assertEquals(1, vpn.stopped)
        assertEquals(1, vpn.blockedAnswers)
        assertEquals(mapOf(DnsResponse.REFUSED to 1, DnsResponse.NOERROR to 1), vpn.outcomes)
        assertEquals(8L, vpn.averageMs)
    }

    @Test fun transportsPathsAndEarlierAttemptsSurviveAnUntimedLastSelection() = runBlocking {
        val previous = JSONArray(listOf(doc("route" to "vpn", "server" to "192.0.2.53", "result" to "TIMEOUT")))
        val unfinished = base.change("attempts" to 2, "dnsPrevious" to previous, "dnsElapsedMs" to null)
        val report = resolverReport(listOf(
            event.copy(details = unfinished.toString(), status = "failed", dnsResult = "TIMEOUT"),
            event.copy(details = doc("dnsTransport" to "tcp", "dnsEndpoint" to "192.0.2.53", "dnsElapsedMs" to 2).toString()),
            event, event.copy(details = base.change("dnsEndpoint" to "$endpoint/filtered").toString()),
        ))
        assertEquals(4, report.servers.size)
        assertEquals(1, report.servers.single { it.key.transport == "udp" }.timeouts)
        assertEquals(2, report.servers.count { it.key.transport == "https" })
        assertTrue(report.servers.all { it.attempts == 1 })
    }
}
