package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModesTest {
    private val vpn = doc("kind" to "wg", "id" to newId(), "name" to "Zürich", "provider" to "Proton VPN",
        "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")),
        "dns" to JSONArray(listOf("10.0.0.1")))
    private val standby = vpn.change("id" to newId(), "name" to "London")
    private val home = doc("kind" to "tail", "id" to newId(), "name" to "Home")
    private val work = home.change("id" to newId(), "name" to "Work")
    private val cfg = initial().change("connections" to JSONArray(listOf(vpn, standby, home, work)))
    private val p = cfg.profiles.single()
    private val vpnChoice = ModeChoice(NetMode.VPN, vpn.id)
    private val privateChoice = ModeChoice(NetMode.TAILSCALE, tails = listOf(home.id), blockOther = true)
    private val both = ModeChoice(NetMode.BOTH, vpn.id, listOf(home.id, work.id))
    private val regular = ModeChoice(NetMode.FIREWALL)

    @Test fun localNetworkShortcutFollowsDirectRoutesAndRespectsRestrictions() {
        assertFalse(cfg.usesLocalNetwork(p))
        val firewall = cfg.planFor(p, regular)
        assertTrue(cfg.usesLocalNetwork(firewall))
        assertEquals("direct", firewall.internet)
        assertEquals("route", firewall.text("dns"))
        assertTrue(firewall.rows("rules").isEmpty())
        val combined = cfg.planFor(p, both)
        assertFalse(cfg.usesLocalNetwork(combined))
        assertFalse(cfg.usesLocalNetwork(cfg.planFor(p, privateChoice)))
        val lan = newRule().change("route" to "lan", "enabled" to true)
        val exception = combined.change("rules" to JSONArray(listOf(lan)))
        assertTrue(cfg.usesLocalNetwork(exception))
        assertFalse(cfg.usesLocalNetwork(exception.change("noDirect" to true)))
        assertFalse(cfg.usesLocalNetwork(combined.change("rules" to JSONArray(listOf(lan.change("enabled" to false))))))
        assertTrue(cfg.usesLocalNetwork(combined.change("dns" to "direct")))

        val server = doc("id" to newId(), "name" to "Storage", "route" to home.id, "ip" to "100.99.0.1",
            "virtual" to "198.18.0.1")
        assertFalse(cfg.saveDevice(server).usesLocalNetwork(combined))
        val local = doc("route" to "lan", "wifi" to "Home", "ip" to "192.168.1.42")
        val settings = cfg.saveDevice(server.change("paths" to JSONArray(listOf(local))))
        assertTrue(settings.usesLocalNetwork(combined))
        assertFalse(settings.usesLocalNetwork(combined.change("noDirect" to true)))
    }

    @Test fun switchingModesPreservesRulesAndSelectsExactlyTheConnectionsShown() {
        val rules = JSONArray(listOf(newRule().change("apps" to "com.example.reader")))
        val before = p.change("rules" to rules, "requireOwner" to true)
        val saved = cfg.withProfile(before)
        val combined = saved.commitMode(before, both)
        val active = combined.profiles.single()
        assertEquals(NetMode.BOTH, combined.modeOf(active))
        assertEquals(listOf(vpn.id, home.id, work.id), active.activeIds)
        assertEquals(vpn.id, active.internet)
        assertEquals("Proton VPN DNS", combined.ruleDnsDescription(active))
        val request = ModeRequest(combined, active, regular, true)
        assertTrue(request.needsReview)
        assertTrue(request.direct)
        assertEquals(3, active.activeIds.size)
        val plain = combined.commitMode(active, regular)
        val fire = plain.profiles.single()
        assertEquals(NetMode.FIREWALL, plain.modeOf(fire))
        assertEquals("direct", fire.internet)
        assertTrue(fire.activeIds.isEmpty())
        assertTrue(fire.optBoolean("tailRoutes"))
        assertTrue(fire.optBoolean("requireOwner"))
        assertEquals(rules.toString(), fire.rows("rules").let(::JSONArray).toString())
        assertEquals(both, plain.homeChoice(fire).copy(mode = NetMode.BOTH))
        val back = plain.commitMode(fire, vpnChoice)
        assertEquals(listOf(vpn.id), back.profiles.single().activeIds)
        assertEquals(NetMode.VPN, back.modeOf(back.profiles.single()))
    }

    @Test fun customDnsAndBackupAreRestorableAndNeverSilentlyFollowAnotherMode() {
        val custom = p.change("enabled" to JSONArray(listOf(vpn.id, standby.id, home.id)),
            "route" to vpn.id, "fallback" to "direct", "dns" to standby.id,
            "resolver" to "192.0.2.1#dns.example", "dnsFallback" to "direct",
            "backupResolver" to "192.0.2.2#quic://alt.example")
        assertEquals(NetMode.CUSTOM, cfg.modeOf(custom))
        val prior = cfg.withProfile(custom)
        val request = ModeRequest(prior, custom, vpnChoice, true)
        assertTrue(request.needsReview)
        val basic = prior.commitMode(custom, vpnChoice)
        val next = basic.profiles.single()
        assertEquals("route", next.text("dns"))
        assertTrue(next.text("resolver").isEmpty())
        assertTrue(next.text("dnsFallback").isEmpty())
        assertTrue(next.text("backupResolver").isEmpty())
        assertTrue(next.text("fallback").isEmpty())
        val customChoice = ModeChoice(NetMode.CUSTOM)
        assertTrue(ModeRequest(basic, next, customChoice, true).needsReview)
        val restored = basic.commitMode(next, customChoice).profiles.single()
        assertEquals(custom.routingChoices().toString(), restored.routingChoices().toString())
        val catalog = TransferCatalog(basic)
        val imported = initial().restoreSettings(catalog, catalog.network, replace = true)
        val snapshot = imported.profiles.single().getJSONObject("customPlan")
        assertEquals(custom.text("backupResolver"), snapshot.text("backupResolver"))
        assertFalse(snapshot.activeIds.contains(home.id))
        assertTrue(imported.profiles.single().values("lastTails").isEmpty())
    }

    @Test fun privateDevicesOnlyNeverImpliesDirectAndRespectsNoDirect() {
        val locked = p.change("noDirect" to true)
        val prior = cfg.withProfile(locked)
        val isolated = prior.commitMode(locked, privateChoice)
        val tail = isolated.profiles.single()
        assertEquals("block", tail.internet)
        assertEquals(listOf(home.id), tail.activeIds)
        assertEquals(NetMode.TAILSCALE, isolated.modeOf(tail))
        assertTrue(tail.optBoolean("tailRoutes"))
        assertEquals("Tailscale device names only", isolated.ruleDnsDescription(tail))
        assertEquals("Tailscale device names only", isolated.dnsDescription(tail))
        assertEquals("Lookups blocked", isolated.ruleDnsDescription(tail.change("dns" to "block")))
        assertTrue(isolated.homeChoice(tail).blockOther)
        assertThrows(InvalidSettings::class.java) { prior.commitMode(locked, regular) }
        assertThrows(InvalidSettings::class.java) { prior.commitMode(locked, privateChoice.copy(blockOther = false)) }
        val vpnMode = isolated.commitMode(tail, vpnChoice)
        assertTrue(vpnMode.homeChoice(vpnMode.profiles.single()).blockOther)
    }

    @Test fun staleOrMissingTargetsNeverApplyOrEnableAnotherProvider() {
        val other = cfg.withProfile(p.change("dns" to standby.id))
        assertThrows(InvalidSettings::class.java) { other.commitMode(p, vpnChoice) }
        assertThrows(InvalidSettings::class.java) { cfg.commitMode(p, ModeChoice(NetMode.BOTH)) }
        assertThrows(InvalidSettings::class.java) { cfg.without("connections", home.id).commitMode(p, both) }
        assertThrows(InvalidSettings::class.java) { cfg.commitMode(p, ModeChoice(NetMode.CUSTOM)) }
        assertFalse(cfg.homeChoice(p).complete)
        assertTrue(p.activeIds.isEmpty())
        assertEquals("block", p.internet)
    }

    @Test fun rulesAloneDoNotPutANewUserInCustomMode() {
        val profile = p.change("rules" to JSONArray(listOf(newRule())))
        assertTrue(profile.awaitingMode())
        assertFalse(profile.change("explicitRoute" to true).awaitingMode())
        assertEquals(NetMode.VPN, cfg.homeChoice(profile).mode)
        assertTrue(ModeRequest(cfg, profile, regular, false).needsReview)
        assertFalse(ModeRequest(cfg, profile, vpnChoice, false).needsReview)
    }
}
