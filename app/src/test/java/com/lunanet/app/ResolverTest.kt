package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ResolverTest {
    private val https = "2001:db8::53#https://dns.example:8443/tenant/a-1._~"
    private val quic = "192.0.2.53#quic://dns.example:8853"

    @Test fun changingProtocolKeepsTheCertificateNameAndDropsTransportSpecificSettings() {
        val tls = ResolverDraft.parse("192.0.2.53#dns.example:8853")
        assertNull(tls.encode().resolverProblem())
        val doh = tls.switchTo("https")
        assertEquals("192.0.2.53#https://dns.example/dns-query", doh.encode())
        assertEquals("192.0.2.53#quic://dns.example", doh.switchTo("quic").encode())
        assertEquals("192.0.2.53", doh.switchTo("").encode())
        assertEquals("192.0.2.53#dns.example", ResolverDraft.parse(quic).switchTo("tls").encode())
    }

    @Test fun customDnsRequiresAnUnambiguousAddressCertificateAndEndpoint() {
        for (value in listOf("", "192.0.2.53", "192.0.2.53#dns.example", "2001:db8::53#DNS.Example:853", https, quic)) {
            assertNull(value, value.resolverProblem())
            assertEquals(value, ResolverDraft.parse(value).encode())
        }
        for (value in listOf("0.0.0.0", "::ffff:192.0.2.53", "224.0.0.1", "fe80::1%eth0", "dns.example",
                "#dns.example", "192.0.2.53#192.0.2.1", "192.0.2.53#_dns.example", "192.0.2.53#dns.example:",
                "192.0.2.53#bad..example", "192.0.2.53#*.example", "$quic/path", "192.0.2.53#dns.example:01",
                "192.0.2.53#dns.example:65536", "192.0.2.53#https://user@dns.example/dns-query",
                "192.0.2.53#https://dns.example", "$https?a=1", "$https#fragment", "$https/../a", "$https//b",
                "$https/..", "$https/%2e", "$https/é", https + "x".repeat(255))) {
            assertNotNull(value, value.resolverProblem())
        }
    }

    @Test fun changingTheProfileBackupWarnsForEncryptedRulesThatUseIt() {
        val rule = newRule().change("route" to "", "dns" to "route", "resolver" to https)
        val profile = initial().profiles.single().change("dnsFallback" to "direct").replace("rules", rule)
        assertNotNull(profile.plainBackupWarning())
        assertNull(profile.replace("rules", rule.change("dnsNoFallback" to true)).plainBackupWarning())
        assertNull(profile.change("backupResolver" to quic).plainBackupWarning())
    }

    @Test fun aSeparateServerCanUseTheSameRouteAndTheBackupIsPartOfHistoryAndImports() {
        val cfg = initial()
        val p = cfg.profiles.single().change("dns" to "direct", "resolver" to https,
            "dnsFallback" to "direct", "backupResolver" to quic)
        val current = cfg.withProfile(p)
        current.checkStructure()
        assertNull(p.plainBackupWarning(https))
        val automatic = p.change("backupResolver" to null)
        assertNotNull(automatic.plainBackupWarning(https))
        assertNull(automatic.dnsBackupProblem())
        val revisions = RuleRevisions()
        revisions.applied(current, p, 7)
        assertEquals(8L, revisions.next(automatic))
        val changes = snapshotDifferences(cfg.withProfile(automatic), current)
        val backup = changes.flatMap { it.fields }.single { it.label == "Backup DNS server" }
        assertTrue(backup.after.contains("QUIC") && backup.after.contains("dns.example:8853"))
        val invalid = newRule().change("dns" to "direct", "resolver" to "$https?name=example")
        assertNotNull(invalid.ruleProblem(allTraffic = true))
        for (bad in listOf(p.change("backupResolver" to "192.0.2.1#"),
                p.change("BackupResolver" to "192.0.2.4"), p.change("dnsFallback" to ""),
                p.change("rules" to JSONArray(listOf(invalid))))) {
            assertThrows(IllegalArgumentException::class.java) { cfg.withProfile(bad).checkStructure() }
        }
    }
}
