package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlanTest {
    private val cfg = initial()
    private val p = cfg.profiles.single()
    private val server = doc("id" to "a", "kind" to "wg", "provider" to "A",
        "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0", "::/0")), "dns" to JSONArray(listOf("10.0.0.1")))
    private val other = server.change("id" to "b", "provider" to "B")
    private val tail = doc("id" to "t", "kind" to "tail")

    @Test fun sleepingBackupIsHealthyButDoesNotCountAsAConnectedDefault() {
        val profile = p.toggleLink(server.id, true).withDefault(server.id)
            .toggleLink(other.id, true).withIdleMinutes(other.id, 15)
        val primary = doc("ID" to server.id, "State" to "Handshake")
        val standby = doc("ID" to other.id, "State" to "Sleeping")
        val links = listOf(primary, standby)
        assertEquals(LinkHealth.NORMAL, profile.linkHealth(links))
        assertFalse(standby.isReady())
        assertEquals(LinkHealth.CONNECTING, profile.linkHealth(listOf(standby)))
        // A profile switch can arrive before the next native status update.
        assertEquals(LinkHealth.CONNECTING, profile.withDefault(other.id).linkHealth(links))
        val failed = standby.change("State" to "StartFailed")
        assertEquals(LinkHealth.ATTENTION, profile.linkHealth(listOf(primary, failed)))
        assertEquals(LinkHealth.ATTENTION, profile.linkHealth(listOf(primary.change("State" to "Unconfirmed"), standby)))
        assertEquals(LinkHealth.NORMAL, profile.toggleLink(other.id, false).linkHealth(listOf(primary, failed)))
    }

    @Test fun firstStandardFilePreparesProviderRoutingAndDns() {
        val next = cfg.afterImport(p, listOf(server), true)
        val profile = next.profiles.single()
        assertEquals(server.id, profile.internet)
        assertEquals(listOf(server.id), profile.activeIds)
        assertEquals("route", profile.text("dns"))
        assertEquals("Provided by A", next.dnsDescription(profile))
        assertTrue(profile.text("fallback").isBlank())
        assertTrue(profile.text("dnsFallback").isBlank())
        assertNull(next.planWarning(profile))
        assertNotNull(next.planWarning(profile.change("dns" to "missing")))
        assertNotNull(next.planWarning(profile.change("dns" to "direct", "noDirect" to true)))

        val payload = next.payload(profile, Doc())
        val active = payload.getJSONObject("profile")
        assertEquals(server.id, active.internet)
        assertEquals("route", active.text("dns"))
        assertTrue(active.text("resolver").isBlank())
        assertTrue(active.text("dnsFallback").isBlank())
        assertEquals(listOf("10.0.0.1"), payload.connections.single().values("dns"))
    }

    @Test fun importsDoNotReplaceDeliberateChoicesOrGuessFromSeveralServers() {
        for (profile in listOf(p.change("explicitRoute" to true), p.change("route" to "direct"),
            p.change("rules" to JSONArray(listOf(newRule()))), p.change("noDirect" to true),
            p.change("dns" to "direct"), p.change("resolver" to "192.0.2.1"), p.toggleLink(tail.id, true))) {
            val after = cfg.withProfile(profile).afterImport(profile, listOf(server), true).profiles.single()
            assertEquals(profile.toString(), after.toString())
        }
        assertTrue(cfg.afterImport(p, listOf(server, other), true).profiles.single().untouched())
        assertTrue(cfg.afterImport(p, listOf(server), false).profiles.single().untouched())
        assertTrue(cfg.replace("connections", other).afterImport(p, listOf(server), true).profiles.single().untouched())
    }

    @Test fun privateNetworksAndMissingDnsNeedAChoiceAndWarnBeforeStarting() {
        for (limited in listOf(server.change("allowed" to JSONArray(listOf("10.0.0.0/8"))),
            server.change("dns" to JSONArray()), server.change("dns" to JSONArray(listOf("fd00::1"))),
            server.change("allowed" to JSONArray(listOf("::/0"))), tail)) {
            val added = cfg.afterImport(p, listOf(limited), true)
            assertTrue(added.profiles.single().untouched())
            val selected = added.chooseServer(p.id, limited.id, false)
            assertNotNull(selected.planWarning(selected.profiles.single()))
        }
    }

    @Test fun switchingPreservesOtherConnectionsAndReferencedServers() {
        val base = cfg.afterImport(p, listOf(server), true).replace("connections", other).replace("connections", tail)
        val before = base.profiles.single().toggleLink(tail.id, true)
        fun swap(profile: Doc, keep: Boolean = false) = base.withProfile(profile)
            .chooseServer(p.id, other.id, keep).profiles.single()
        assertEquals(other.id, swap(before).internet)
        assertEquals(setOf("t", "b"), swap(before).activeIds.toSet())
        assertTrue("a" in swap(before, true).activeIds)
        for (referenced in listOf(before.change("dns" to "a"), before.change("fallback" to "a"),
            before.change("rules" to JSONArray(listOf(newRule().change("route" to "provider:A")))),
            before.change("lists" to JSONArray(listOf(doc("via" to "a")))))) {
            assertTrue("a" in swap(referenced).activeIds)
        }
    }

    @Test fun makingTheBackupDefaultRemovesOnlyTheRedundantFallback() {
        val base = cfg.afterImport(p, listOf(server), true).replace("connections", other)
        val before = base.profiles.single().toggleLink(other.id, true)
            .change("fallback" to other.id, "dns" to server.id, "dnsFallback" to other.id)
        val after = base.withProfile(before).chooseServer(p.id, other.id, true).profiles.single()
        assertEquals(other.id, after.internet)
        assertEquals("", after.text("fallback"))
        assertEquals(server.id, after.text("dns"))
        assertEquals(other.id, after.text("dnsFallback"))
        assertEquals(before.activeIds, after.activeIds)
        assertEquals("Block affected traffic", base.defaultFailure(after))
        assertTrue(base.defaultFailure(after.change("fallback" to "direct")).contains("without a VPN"))
    }
}
