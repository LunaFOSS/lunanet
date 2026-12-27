package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConnectionUseTest {
    private val first = doc("id" to "ch", "name" to "Zürich", "kind" to "wg", "provider" to "Example", "group" to "Travel")
    private val second = first.change("id" to "nl", "name" to "Amsterdam")
    private val home = doc("id" to "home", "name" to "Home", "kind" to "tail")
    private val cfg = initial().createVpnFolder("Travel").change("connections" to JSONArray(listOf(first, second, home)))
    private val p = cfg.profiles.single().change("route" to first.id, "enabled" to JSONArray(listOf(first.id, second.id, home.id)))

    @Test fun assignmentsCountEachEnabledUnexpiredRuleOnce() {
        val rules = listOf(
            newRule().change("route" to "provider:Example", "dns" to first.id),
            newRule().change("route" to home.id, "fallback" to "group:Travel"),
            newRule().change("route" to first.id, "enabled" to false),
            newRule().change("route" to second.id, "expires" to 1L),
        )
        val selected = p.change("rules" to JSONArray(rules), "dns" to first.id, "fallback" to second.id,
            "tailRoutes" to true, "dnsFallback" to "group:Travel")
        assertEquals("Default · DNS · DNS backup · 2 rules", cfg.connectionUse(selected, first))
        assertEquals("Backup · DNS backup · 2 rules", cfg.connectionUse(selected, second))
        assertEquals("Private devices · 1 rule", cfg.connectionUse(selected, home))
        assertTrue(cfg.disconnectWarning(selected, home, true)!!.contains("Private devices on Home"))
        assertFalse(home.change("group" to "Travel").matchesConnection("group:Travel"))
    }

    @Test fun aServerUsedOnlyAsAnAlternateDevicePathStaysSelectedOnSwitch() {
        val device = doc("id" to newId(), "name" to "Storage", "route" to "lan", "wifi" to "Home",
            "ip" to "192.168.1.42", "virtual" to "198.18.0.1", "paths" to JSONArray(listOf(
                doc("route" to first.id, "ip" to "10.20.0.1"))))
        val settings = cfg.withProfile(p).saveDevice(device)
        val switched = settings.chooseServer(p.id, second.id, keepPrevious = false)
        val profile = switched.profiles.single()
        assertTrue(first.id in profile.activeIds)
        assertEquals("Saved devices", switched.connectionUse(profile, first))
        assertTrue(switched.disconnectWarning(profile, first, true).orEmpty().contains("Saved devices"))
        assertTrue(switched.removalDetails(profile, first, true, false).contains("Saved devices"))
    }

    @Test fun anUnassignedConnectionNeedsNoWarning() {
        val inactive = p.replace("rules", newRule().change("route" to second.id, "enabled" to false))
            .replace("rules", newRule().change("route" to second.id, "expires" to 1L))
        assertEquals("", cfg.connectionUse(inactive, second))
        assertNull(cfg.disconnectWarning(inactive, second, true))
        val list = doc("enabled" to true, "url" to "https://example.org/list", "via" to second.id)
        val downloading = inactive.replace("lists", list)
        assertEquals("List updates", cfg.connectionUse(downloading, second))
        assertTrue(cfg.disconnectWarning(downloading, second, true)!!.contains("won’t update"))
    }

    @Test fun groupDefaultNeedsAnEnabledAlternative() {
        for (route in listOf("provider:Example", "group:Travel")) {
            val group = p.change("route" to route)
            assertEquals("Default group", cfg.connectionUse(group, first))
            assertTrue(cfg.disconnectWarning(group, first, true)!!.contains("another selected server"))
            val last = cfg.disconnectWarning(group.toggleLink(second.id, false), first, false)!!
            assertTrue(last.contains("blocked"))
            assertTrue(last.contains("next time Luna Net starts"))
        }
    }

    @Test fun dnsAndInternetHaveIndependentBackups() {
        val backup = p.change("fallback" to second.id, "dnsFallback" to "direct")
        val effect = cfg.disconnectWarning(backup, first, true)!!
        assertTrue(effect.contains("try Amsterdam"))
        assertTrue(effect.contains("DNS lookups may go outside the VPN"))
        val pinned = p.change("dns" to second.id, "dnsFallback" to first.id)
        assertEquals("DNS lookups will try Zürich.", cfg.disconnectWarning(pinned, second, true))
        val off = cfg.disconnectWarning(backup.toggleLink(second.id, false), first, true)!!
        assertTrue(off.contains("blocked"))
        assertFalse(off.contains("try Amsterdam"))
    }

    @Test fun directAccessRestrictionsApplyToBackupsToo() {
        val direct = p.change("fallback" to "direct", "dnsFallback" to "direct")
        assertTrue(cfg.disconnectWarning(direct, first, true)!!.contains("without a VPN"))
        val blocked = cfg.disconnectWarning(direct.change("noDirect" to true), first, true)!!
        assertTrue(blocked.contains("blocked"))
        assertFalse(blocked.contains("without a VPN"))
        assertFalse(blocked.contains("outside the VPN"))
        val rule = p.replace("rules", newRule().change("route" to second.id, "fallback" to "direct"))
        assertTrue(cfg.disconnectWarning(rule, second, true)!!.contains("outside the VPN"))
    }

    @Test fun directDnsBackupCanAffectJustOneAppsLookups() {
        val profile = p.change("dnsFallback" to "direct")
        val rule = newRule().change("route" to "", "dns" to second.id, "apps" to "example.reader")
        val pinned = profile.replace("rules", rule)
        assertTrue(cfg.disconnectWarning(pinned, second, true)!!.contains("DNS lookups may go outside the VPN"))
        val strict = profile.replace("rules", rule.change("dnsNoFallback" to true))
        assertFalse(cfg.disconnectWarning(strict, second, true)!!.contains("outside the VPN"))
        val magic = profile.replace("rules", rule.change("dns" to home.id))
        assertFalse(cfg.disconnectWarning(magic, home, true)!!.contains("outside the VPN"))
        val privateDns = profile.change("dns" to home.id)
        assertTrue(cfg.disconnectWarning(privateDns, home, true)!!.contains("MagicDNS"))
        val forwarded = privateDns.change("resolver" to "100.65.1.3")
        assertTrue(cfg.disconnectWarning(forwarded, home, true)!!.contains("outside the VPN"))
        val group = profile.replace("rules", rule.change("dns" to "group:Travel"))
        assertFalse(cfg.disconnectWarning(group, second, true)!!.contains("outside the VPN"))
    }
}
