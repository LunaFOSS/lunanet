package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SystemRuleTest {
    private val home = doc("id" to "home", "name" to "Home", "kind" to "tail")
    private val work = home.change("id" to "work", "name" to "Work")
    private val vpn = home.change("id" to "vpn", "name" to "London", "kind" to "wg")
    private val cfg = initial().change("connections" to JSONArray(listOf(home, work, vpn)))
    private val p = cfg.profiles.single().toggleLink("home", true).toggleLink("work", true).change("tailRoutes" to true)
    private fun status(id: String, suffix: String): Doc {
        val peer = doc("Name" to "nas.$id.ts.net", "IPs" to JSONArray(listOf("100.66.1.2", "fd7a:115c:a1e0::5")),
            "Routes" to JSONArray(listOf("192.168.1.0/24", "0.0.0.0/0", "::/0")))
        return doc("ID" to id, "State" to "Running", "Tail" to doc("State" to "Running",
            "Suffix" to suffix, "Peers" to JSONArray(listOf(peer))))
    }

    @Test fun sameAddressesStaySeparateAcrossTailnetsAndExitRoutesAreExcluded() {
        val links = listOf(status("home", "home.ts.net"), status("work", ""))
        val networks = cfg.tailRuleNetworks(p, Phase.ON, links)
        assertEquals(2, networks.size)
        for ((index, id) in listOf("home", "work").withIndex()) {
            val network = networks[index]
            assertEquals(2, network.targets.size)
            val subnet = network.targets.single { it.subnet }.exception()
            assertEquals("192.168.1.0/24", subnet.text("ips"))
            assertEquals("", subnet.text("domains"))
            assertEquals("", subnet.text("dns"))
            val device = network.targets.single { !it.subnet }
            assertEquals(if (index == 0) "nas.home.ts.net" else "", device.dnsName)
            val draft = device.exception()
            assertEquals(id, draft.text("route"))
            assertEquals("", draft.text("fallback"))
            assertEquals(if (index == 0) id else "", draft.text("dns"))
            assertEquals(if (index == 0) "=nas, =nas.home.ts.net" else "", draft.text("domains"))
            assertEquals(index == 0, draft.optBoolean("matchAnyTarget"))
            assertEquals(listOf("100.66.1.2", "fd7a:115c:a1e0::5"), ruleItems(draft.text("ips")))
            assertEquals(1, network.search("fd7a:")!!.targets.size)
            assertNull(network.search("unknown"))
        }
        assertEquals("Home", cfg.tailRuleNetworks(p.toggleLink("work", false), Phase.ON, links).single().name)
        assertTrue(cfg.tailRuleNetworks(p, Phase.OFF, links).all { it.targets.isEmpty() && it.suffix.isEmpty() })
        val reconnecting = links.first().change("State" to "Starting")
        assertTrue(cfg.tailRuleNetworks(p, Phase.ON, listOf(reconnecting)).all { it.targets.isEmpty() })
    }

    @Test fun providerExitsStayOutOfPrivateDevicesWhilePersonalExitsAndSharedSubnetsRemain() {
        val link = status("home", "home.ts.net")
        val peers = link.getJSONObject("Tail").getJSONArray("Peers")
        peers.getJSONObject(0).put("Exit", true).put("Name", "mullvad.home.ts.net")
        for (index in 1..500) {
            val server = doc("Exit" to true, "Mullvad" to true, "Name" to "server-$index.example",
                "IPs" to JSONArray(listOf("100.65.${index / 256}.${index % 256}")))
            if (index == 1) server.put("Routes", JSONArray(listOf("10.0.0.0/24", "0.0.0.0/0")))
            peers.put(server)
        }
        val network = cfg.tailRuleNetworks(p, Phase.ON, listOf(link)).first()
        assertEquals("mullvad.home.ts.net", network.targets.single { !it.subnet }.dnsName)
        assertEquals(setOf("192.168.1.0/24", "10.0.0.0/24"), network.targets.filter { it.subnet }.map { it.label }.toSet())
        assertNull(network.search("100.65."))
        assertEquals(501, peers.length())
    }

    @Test fun deviceNamesMustBelongToThisNetworksMagicDnsSuffix() {
        fun exception(name: String): Doc {
            val link = status("home", "home.ts.net")
            link.getJSONObject("Tail").rows("Peers").single().put("Name", name)
            return cfg.tailRuleNetworks(p, Phase.ON, listOf(link)).first().targets.single { !it.subnet }.exception()
        }
        assertEquals("=my-nas, =my-nas.home.ts.net", exception("My-NAS.Home.ts.net.").text("domains"))
        for (other in listOf("", "nas", "nas.work.ts.net", "nas,other.home.ts.net", "*.home.ts.net", "x.y.home.ts.net")) {
            val draft = exception(other)
            assertEquals("", draft.text("domains"))
            assertEquals("", draft.text("dns"))
            assertFalse(draft.optBoolean("matchAnyTarget"))
            assertEquals("home", draft.text("route"))
            assertEquals(2, ruleItems(draft.text("ips")).size)
        }
    }

    @Test fun oldDestinationCountsOnlyBelongToSelectedConnectedAccounts() {
        val links = listOf(status("home", "home.ts.net").change("Remembered" to 2),
            status("work", "work.ts.net").change("Remembered" to 4, "State" to "Starting"))
        val networks = cfg.tailRuleNetworks(p, Phase.ON, links)
        assertEquals(mapOf("home" to 2, "work" to 0), networks.associate { it.id to it.remembered })
        assertEquals(0, cfg.tailRuleNetworks(p.toggleLink("home", false), Phase.ON, links).single().remembered)
        assertTrue(cfg.tailRuleNetworks(p, Phase.OFF, links).all { it.remembered == 0 })
    }

    @Test fun matchingTailnetIsAnExplicitDirectRuleBackupOnly() {
        for (route in listOf("direct", "lan")) {
            assertEquals(listOf("", TAIL_BACKUP), cfg.ruleFailureChoices(route, "").keys.take(2))
            assertFalse(cfg.ruleFailureChoices(route, "").containsKey(route))
        }
        for (route in listOf("vpn", "home", "default", "", "block")) {
            assertFalse(cfg.ruleFailureChoices(route, TAIL_BACKUP).containsKey(TAIL_BACKUP))
        }
        assertFalse(cfg.failureChoices().containsKey(TAIL_BACKUP))
        assertFalse(cfg.lookupChoices().containsKey(TAIL_BACKUP))
        assertFalse(cfg.ruleChoices().containsKey(TAIL_BACKUP))
        assertFalse(initial().ruleFailureChoices("direct", "").containsKey(TAIL_BACKUP))
        assertTrue(initial().ruleFailureChoices("direct", TAIL_BACKUP).containsKey(TAIL_BACKUP))
        val rule = newRule().change("ips" to "local", "route" to "direct", "fallback" to TAIL_BACKUP)
        assertTrue(cfg.rulePreview(rule, "", p).contains("directly when possible, otherwise via the matching Tailscale network"))
        assertTrue(cfg.rulePreview(rule, "", p.change("noDirect" to true)).contains("blocks"))
        val profile = p.replace("rules", rule)
        assertTrue(cfg.connectionUse(profile, home).contains("1 rule"))
        assertFalse(cfg.connectionUse(profile, vpn).contains("1 rule"))
    }

    @Test fun explicitTailscaleBackupIsNamedOnlyForDirectAndLocalConnections() {
        for (route in listOf("direct", "lan")) {
            val rule = newRule().change("ips" to "192.168.1.10", "route" to route, "fallback" to "home")
            val summary = cfg.rulePreview(rule, "", p)
            assertTrue(summary.contains("192.168.1.10"))
            assertTrue(summary.contains("Home"))
            assertFalse(summary.contains("matching Tailscale network"))
            assertEquals(route == "lan", summary.contains("only local"))
            val default = p.change("route" to route, "fallback" to "home")
            assertTrue(cfg.accessDescription(default).contains("Backup via the “Home” Tailscale network"))
            assertEquals("Traffic outside the VPN blocked", cfg.accessDescription(default.change("noDirect" to true)))
            assertTrue(cfg.rulePreview(rule, "", p.change("noDirect" to true)).contains("blocks"))
            assertNull(cfg.tailBackupName(route, "vpn"))
        }
        assertNull(cfg.tailBackupName("vpn", "home"))
    }

    @Test fun systemTraceNamesTheNetworkOrExplainsWhyItCannotChooseOne() {
        val subnet = doc("tailRoute" to "home", "tailMatch" to "192.168.1.0/24")
        assertEquals("192.168.1.0/24 → Home", cfg.tailTraceDetail(subnet))
        assertEquals("Work", cfg.tailTraceDetail(doc("tailBackup" to "work")))
        val named = subnet.change("tailBackup" to "work", "backupMatch" to "192.168.0.0/16")
        assertEquals("192.168.0.0/16 → Work", cfg.tailTraceDetail(named))
        assertTrue(tailIssue("noRoute").contains("no device or subnet"))
        assertTrue(tailIssue("disconnected").contains("isn’t connected"))
        for ((reason, text) in mapOf("unknown" to "No connected", "overlap" to "More than one", "unavailable" to "unavailable")) {
            assertTrue(cfg.tailTraceDetail(doc("tailRoute" to "block", "tailBlock" to reason)).contains(text))
            assertTrue(cfg.tailTraceDetail(doc("tailBackup" to "block", "tailBackupReason" to reason)).contains(text))
        }
    }
}
