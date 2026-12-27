package com.lunanet.app

import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class RouteReportTest {
    private val direct = HistoryEntry("default", 100L, app = "example.reader", route = "direct", status = "closed",
        ip = "8.8.8.8", reason = "Rule", rule = "Keep default", down = 100, details = """{"routePinned":false}""")
    private val lookup = direct.copy(id = "lookup", domain = "news.example", dns = true, ip = "10.111.0.2",
        details = """{"dnsResolver":"2001:4860:4860::8888","dnsTransport":"tls","dnsSource":"rule","dnsRule":"Work DNS"}""")

    private fun HistoryQuery.result(rows: List<HistoryEntry>) = requireNotNull(run(rows, 200, ZoneOffset.UTC))

    @Test fun localAnswerShortcutKeepsOnlyTheExactNameAndCompleteUsableAddressSet() {
        val event = lookup.copy(domain = "News.example.", dnsType = "A", dnsCode = "NOERROR",
            dnsAnswers = listOf("192.168.0.1", "192.168.0.1", "192.168.0.2"))
        val answer = requireNotNull(event.localAnswerDraft(event.app)).preparedRule("News")
        assertEquals(event.app, answer.text("apps"))
        assertEquals("=news.example", answer.text("domains"))
        assertEquals("192.168.0.1, 192.168.0.2", answer.text("answer"))
        assertEquals("answer", answer.text("dns"))
        assertTrue(answer.text("route").isEmpty())
        assertNull(event.copy(domain = "news.example,other.example").localAnswerDraft(""))
        assertNull(event.copy(dnsAnswers = listOf("192.168.0.1", "10.111.0.2")).localAnswerDraft(""))
        assertNull(event.copy(dnsAnswers = List(9) { "10.0.0.$it" }).localAnswerDraft(""))
        assertNull(event.copy(dnsResult = "TRUNCATED").localAnswerDraft(""))
        assertNull(event.copy(route = "answer").localAnswerDraft(""))
    }

    @Test fun separatesDirectDataFromAttemptsAndHonorsTheRecordedRuleChoice() {
        val rows = listOf(direct, direct.copy(id = "rule", details = """{"routePinned":true}"""),
            direct.copy(id = "lan", ip = "fd00::2", route = "lan"),
            direct.copy(id = "reserved", ip = "192.0.2.5"),
            direct.copy(id = "backup", details = """{"backupUsed":true}"""),
            direct.copy(id = "failed", status = "failed", details = """{"attempts":1,"directBackupAttempt":true}"""),
            direct.copy(id = "offline", status = "failed", details = """{"attempts":0}"""),
            direct.copy(id = "never", status = "blocked"),
            direct.copy(id = "skipped", route = "vpn", details = """{"directSkipped":true,"backupUsed":true}"""),
            direct.copy(id = "recovered", route = "vpn", down = 9_000, details = """{"directFailure":"Timeout","backupUsed":true}"""))
        val query = ProtectionPage.DIRECT.query(HistoryQuery(group = HistoryField.DIRECT_REASON), attempts = false)
        val report = query.result(rows)
        assertEquals(500L, report.total.down)
        assertEquals(setOf("DEFAULT", "RULE", "LOCAL", "OTHER", "BACKUP"), report.groups.map { it.name }.toSet())
        assertEquals(direct, query.drillDown("DEFAULT").result(rows).matching.single())
        val attempts = ProtectionPage.DIRECT.query(query, attempts = true)
        assertEquals(setOf("failed", "recovered"), attempts.result(rows).matching.map { it.id }.toSet())
        assertEquals("failed", attempts.drillDown("BACKUP").result(rows).matching.single().id)
    }

    @Test fun directDnsUsesTheRealServerAndKeepsLocalRepliesOutOfTheCounts() {
        val rows = listOf(lookup, lookup.copy(id = "waiting", status = "active"),
            lookup.copy(id = "timeout", status = "failed"),
            lookup.copy(id = "local", status = "blocked", details = """{"dnsTransport":"local","dnsLocalReply":true}"""),
            lookup.copy(id = "magic", route = "tail", details = """{"dnsTransport":"magic","dnsLocalReply":true}"""),
            lookup.copy(id = "server", details = """{"dnsResolver":"192.168.1.1","dnsSource":"profile"}"""),
            lookup.copy(id = "vpn", route = "a", details = """{"dnsResolver":"10.1.0.1","dnsBackupRoute":true,"directResolverMiss":true,
                "dnsPrevious":[{"server":"8.8.8.8","route":"direct"}],"dnsSource":"profile"}"""))
        val directQuery = ProtectionPage.DIRECT.query(HistoryQuery(group = HistoryField.DIRECT_REASON), false)
        assertEquals(listOf(lookup), directQuery.drillDown("DNS_RULE").result(rows).matching)
        assertEquals("server", directQuery.drillDown("LOCAL").result(rows).matching.single().id)
        val attempts = ProtectionPage.DIRECT.query(directQuery, true)
        assertEquals(setOf("waiting", "timeout", "vpn"), attempts.result(rows).matching.map { it.id }.toSet())
        assertEquals("vpn", attempts.drillDown("DNS_PROFILE").result(rows).matching.single().id)
        val byIp = attempts.copy(group = HistoryField.DIRECT_IP)
        assertEquals("vpn", byIp.drillDown("8.8.8.8").result(rows).matching.single().id)
        assertTrue(byIp.drillDown("10.1.0.1").result(rows).matching.isEmpty())
        val routes = ProtectionPage.DNS.query(HistoryQuery(group = HistoryField.DNS_PATH), false).result(rows)
        val paths = routes.groups.map { dnsPathLabel(it.name) }
        assertTrue(paths.any { "2001:4860:4860::8888" in it && "TLS" in it && "Direct" in it })
        assertTrue(paths.none { lookup.ip in it })
        assertTrue(paths.any { "MagicDNS" in it })
        assertTrue(paths.any { "No upstream request" in it })
    }

    @Test fun watchingBackupDnsPreservesTheAppAndIgnoresRetriesOnTheSameVpn() {
        val retry = lookup.copy(id = "retry", route = "vpn", details = """{"dnsResolver":"10.1.0.2","dnsBackupRoute":false}""")
        val backup = lookup.copy(id = "backup", details = """{"dnsResolver":"8.8.8.8","dnsBackupRoute":true}""")
        val other = backup.copy(id = "other", app = "example.other")
        val rows = listOf(retry, other, backup, direct)
        val query = ProtectionPage.DNS.query(HistoryQuery(group = HistoryField.DNS_ATTEMPT), false)
        assertEquals(listOf(retry), query.drillDown("RETRY").result(rows).matching)
        val subject = ReportSubject(HistoryField.APP, lookup.app)
        val scope = subject.scope(query.drillDown("BACKUP"))
        val watch = SavedActivityView(newId(), "Backup DNS", HistorySource.EVENTS, scope, alert = ActivityAlert())
        val saved = initial().withActivityView(watch).activityViews().single()
        assertEquals(listOf(backup), saved.query.result(rows).matching)
        val evaluator = AlertEvaluator()
        evaluator.update(listOf(saved), HistoryState(), now = 50L)
        val hits = evaluator.update(listOf(saved), HistoryState(events = rows), changed = rows, now = 200L)
        assertEquals(backup, hits.single().event)
    }

    @Test fun localAnswersStayDistinctFromResolverTrafficAndLocalRefusals() {
        val answer = lookup.copy(id = "answer", route = "answer", rule = "Office", domain = "printer.example",
            dnsAnswers = listOf("192.168.1.5"), details = """{"dnsTransport":"answer","dnsSource":"answer",
                "dnsRule":"Office","dnsLocalReply":true,"appRoute":"direct"}""")
        val denied = answer.copy(id = "miss", route = "block", status = "blocked", reason = "Local DNS name",
            details = """{"dnsTransport":"local","dnsLocalReply":true}""", dnsAnswers = emptyList())
        val rows = listOf(answer, denied, lookup)
        val dns = ProtectionPage.DNS.query(HistoryQuery(group = HistoryField.DNS_PATH), false)
        assertEquals(listOf(answer), dns.drillDown("answer").result(rows).matching)
        assertEquals(listOf(denied), dns.drillDown("local").result(rows).matching)
        assertTrue(denied.outcomeExplanation().contains("local name"))
        assertTrue(answer.routeNote().contains("Office"))
        assertFalse(answer.routeNote().contains("Direct"))
        assertEquals(listOf(lookup), ProtectionPage.DIRECT.query(HistoryQuery(), false).result(rows).matching)
        assertFalse(HistoryFilter.LAN.matches(answer))
    }
}
