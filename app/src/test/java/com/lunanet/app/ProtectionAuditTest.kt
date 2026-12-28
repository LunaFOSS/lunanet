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
internal class ProtectionAuditTest {
    private val cfg = initial().replace("connections", exampleServer())
    private val vpn = cfg.profiles.single().toggleLink("vpn", true).change("route" to "vpn")
    private val direct = newRule().change("route" to "direct", "apps" to "example.app")

    @Test fun defaultBackupTracksDirectAccessAsTheProfileChanges() = runBlocking {
        val rule = newRule().change("apps" to "example.reader", "route" to "vpn", "fallback" to "default")
        val p = vpn.change("route" to "direct", "rules" to JSONArray(listOf(rule)))
        val result = auditProtection(cfg, p, 100)
        assertEquals(listOf("Backup without VPN"), result.groups.getValue(AuditGroup.DIRECT).single().direct)
        assertTrue(cfg.disconnectWarning(p, exampleServer(), true)!!.contains("outside the VPN"))
        val blocked = auditProtection(cfg, p.change("route" to "block"), 100)
        assertTrue(blocked.groups.getValue(AuditGroup.DIRECT).isEmpty())
        assertEquals(rule.id, blocked.groups.getValue(AuditGroup.BACKUP).single().rule.id)
    }

    @Test fun separatesRulePathsFromInheritedBackupsAndKeepsOriginalPriority() = runBlocking {
        val rules = listOf(
            direct.change("enabled" to false),
            newRule().change("route" to "lan", "fallback" to TAIL_BACKUP, "ips" to "local"),
            newRule().change("route" to "vpn", "fallback" to "direct", "network" to "wifi"),
            newRule().change("route" to "", "dns" to "direct", "domains" to "test.example"),
            newRule().change("route" to "default", "fallback" to "direct", "dns" to "vpn"),
            newRule().change("route" to "block", "fallback" to "direct", "dns" to "direct"),
        )
        val profile = vpn.change("rules" to JSONArray(rules))
        val audit = auditProtection(cfg, profile, 100)
        fun positions(group: AuditGroup) = audit.groups.getValue(group).map { it.index }
        assertEquals(listOf(1, 2, 3), positions(AuditGroup.DIRECT))
        assertEquals(listOf(1, 2), positions(AuditGroup.BACKUP))
        assertEquals(listOf(3, 4), positions(AuditGroup.DNS))
        assertEquals(listOf(1, 2, 3, 4, 5), positions(AuditGroup.ALL))
    }

    @Test fun explainsStopsUntilExpiryAndOmitsDisabledOrExpiredRules() = runBlocking {
        val profile = vpn.change("rules" to JSONArray(listOf(
            direct.change("enabled" to false, "expires" to 110),
            newRule().change("stop" to "match", "expires" to 200),
            direct.change("expires" to 170),
            direct.change("expires" to 100),
        )))
        val audit = auditProtection(cfg, profile, 100)
        assertEquals(170L, audit.nextExpiry)
        val blocked = audit.groups.getValue(AuditGroup.DIRECT).single()
        assertEquals(1, blocked.findings.single { it.check == RuleCheck.SKIPPED }.earlier)
        assertTrue(auditProtection(cfg, profile, 170).groups.getValue(AuditGroup.DIRECT).isEmpty())
        assertNull(auditProtection(cfg, profile, 200).nextExpiry)
    }

    @Test fun distinguishesDirectDnsBackupAndListDownloadsFromTrafficBackup() = runBlocking {
        val list = doc("url" to "https://lists.example/hosts", "auto" to true, "via" to "direct", "enabled" to true)
        val p = vpn.change("dnsFallback" to "direct", "lists" to JSONArray(listOf(
            list, list.change("auto" to false), list.change("enabled" to false), list.change("url" to ""),
        )))
        val audit = auditProtection(cfg, p, 100)
        assertEquals(listOf(list), audit.subscriptions)
        assertTrue(audit.directSummary.contains("DNS backup without VPN"))
        assertTrue(audit.directSummary.contains("Filter list updates"))
        assertFalse(audit.directSummary.contains("Backup without VPN"))
        assertTrue(cfg.auditDns(p).contains("Proton VPN"))
        val locked = p.change("noDirect" to true, "rules" to JSONArray(listOf(direct)))
        val restricted = auditProtection(cfg, locked, 100)
        assertTrue(restricted.directSummary.contains("Blocked"))
        assertEquals(direct, restricted.groups.getValue(AuditGroup.DIRECT).single().rule)
        assertTrue(cfg.auditDnsBackup(locked).contains("blocked"))
    }

    @Test fun localDeviceBackupsAppearInTheAuditEvenWithNoDirectRules() = runBlocking {
        val nas = doc("id" to newId(), "name" to "Storage", "route" to "vpn", "ip" to "10.20.0.1",
            "virtual" to "198.18.0.1", "paths" to JSONArray(listOf(
                doc("route" to "lan", "ip" to "192.168.1.42", "wifi" to "Home"))))
        val settings = cfg.saveDevice(nas)
        val audit = auditProtection(settings, vpn, 100)
        assertTrue(audit.directSummary.contains("1 local device path"))
        assertTrue(audit.localDevicePaths.single().contains("Home"))
        assertTrue(audit.groups.getValue(AuditGroup.DIRECT).isEmpty())
        assertTrue(auditProtection(settings, vpn.change("noDirect" to true), 100).directSummary.contains("Blocked"))
    }

    @Test fun fixedDnsStaysIndependentOfADirectDefaultAndCustomResolversKeepTheirRoute() {
        val pinned = vpn.change("route" to "direct", "dns" to "vpn").withIdleMinutes("vpn", 10)
        assertTrue(cfg.auditDns(pinned).contains("Zürich"))
        assertTrue(cfg.auditDns(pinned).contains("On demand"))
        assertFalse(cfg.auditDns(pinned).contains("outside"))
        val custom = pinned.change("resolver" to "192.0.2.1#dns.example")
        val label = cfg.auditDns(custom)
        assertTrue(label.contains("Zürich"))
        assertTrue(label.contains("192.0.2.1"))
        assertTrue(label.contains("TLS"))
        assertTrue(cfg.auditDns(custom.change("dns" to "route")).contains("outside"))
        val disabled = cfg.auditDns(custom.toggleLink("vpn", false))
        assertTrue(disabled.contains("off"))
        assertFalse(disabled.contains("On demand"))
    }
}
