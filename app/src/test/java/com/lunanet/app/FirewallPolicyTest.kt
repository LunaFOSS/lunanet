package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class FirewallPolicyTest {
    private val pkg = "example.reader"
    private val base = initial()
    private val profile = base.profiles.single().withDefault("direct")
    private val cfg = base.withProfile(profile)
    private val row = doc("app" to pkg, "domain" to "Reader.Example.", "ip" to "192.0.2.3", "network" to "wifi",
        "ssid" to "Lab", "protocol" to "udp", "port" to 443, "route" to "vpn", "planned" to "direct",
        "tunnel" to "direct", "id" to "transient", "expires" to 1000)

    @Test fun rememberOnlyChosenFieldsAndRejectAnEmptyOrStaleScope() {
        val exact = row.requestScope()
        assertEquals(setOf("app", "domain"), exact.keys().asSequence().toSet())
        assertEquals("Direct (no VPN)", row.firewallRoute(cfg))
        val scope = exact.change("ssid" to "Lab", "extra" to "ignored")
        val edited = cfg.editFirewall(profile) { it.withGrant(scope, "allow", "one") }
        val policy = edited.profiles.single().interactive
        val grant = policy.rows("grants").single()
        assertEquals("reader.example", grant.text("domain"))
        assertEquals("Lab", grant.text("ssid"))
        assertEquals("one", grant.id)
        assertEquals(setOf("app", "domain", "ssid", "id", "action"), grant.keys().asSequence().toSet())
        assertThrows(InvalidSettings::class.java) { policy.withGrant(scope, "block", newId()) }
        assertThrows(InvalidSettings::class.java) { doc("protocol" to "udp", "port" to 123).firewallScope() }
        assertThrows(InvalidSettings::class.java) { doc("domain" to "*.example").firewallScope() }
        assertThrows(InvalidSettings::class.java) { edited.editFirewall(profile) { Doc() } }
        assertFalse(profile.sameNetworkPolicy(edited.profiles.single()))
        assertFalse(profile.has("interactive"))
    }

    @Test fun replayShowsWhenApprovalIsNeededAndLeavesOtherAppsAlone() = runBlocking {
        val draft = cfg.editFirewall(profile) { it.withWatch(pkg, "ask")
            .withGrant(row.requestScope().change("network" to "wifi"), "allow", newId())
            .withGrant(doc("ip" to "192.0.2.10"), "block", newId()) }
        val plan = RulePreviewPlan(cfg, profile, draft, Native.app.ipDatabases.value)
        val event = HistoryEntry("example", 1_800_000_000_000L, app = pkg, ip = "192.0.2.9", status = "closed",
            dns = true, protocol = "udp", destPort = 53, domain = "reader.example", visibility = "query", network = "wifi")
        suspend fun decision(e: HistoryEntry): Doc = plan.previewRuleDetails(e).getJSONObject("proposed")
        assertEquals("allow", decision(event).text("interactive"))
        assertEquals("off", decision(event.copy(app = "another.app")).text("interactive"))
        val asked = decision(event.copy(network = "mobile"))
        assertEquals("ask", asked.text("interactive"))
        assertEquals("Ask before forwarding", asked.previewDecisionFields(cfg, true)["Firewall"])
        val connection = event.copy(ip = "192.0.2.10", dns = false, destPort = 123, domain = "", visibility = "")
        assertTrue(plan.previewRuleDetails(connection).text("unknown").isNotEmpty())
        val blocked = decision(connection.copy(details = """{"websiteCheckMs":1}"""))
        assertEquals("block", blocked.text("route"))
        assertEquals("Saved block", blocked.previewDecisionFields(cfg, false)["Firewall"])
    }

    @Test fun profileCopyAndTransferCarryPolicyWithoutObservationWindows() {
        val learning = profile.withLearningWindows(listOf(LearningWindow(pkg, 10, 20)))
        val observed = learning.withInteractive(doc("mode" to "ask", "apps" to JSONArray(listOf(pkg))))
        assertTrue(learning.sameNetworkPolicy(profile))
        assertFalse(observed.sameNetworkPolicy(learning))
        val catalog = TransferCatalog(cfg.withProfile(observed))
        val imported = cfg.restoreSettings(catalog, catalog.network, replace = false).profiles.last()
        for (p in listOf(observed.copyProfile("Copy"), imported)) {
            assertTrue(p.learningWindows().isEmpty())
            assertEquals(listOf(pkg), p.interactive.values("apps"))
        }
    }
}
