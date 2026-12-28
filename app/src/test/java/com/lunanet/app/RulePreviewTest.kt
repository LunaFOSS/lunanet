package com.lunanet.app

import kotlinx.coroutines.CancellationException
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
internal class RulePreviewTest {
    private val sample = HistoryEntry("one", 1_800_000_000_000L, app = "example.reader", ip = "192.0.2.8",
        destPort = 443, protocol = "tcp", network = "wifi", ssid = "Lab", background = false, status = "closed")

    // The edited profile can be active through automation, even when the
    // selected fallback profile is entirely different.
    private fun plan(rule: Doc): RulePreviewPlan {
        val profile = doc("id" to newId(), "name" to "Lab", "trigger" to "wifi", "route" to "direct", "dns" to "route")
        val cfg = initial().withProfile(profile).change("automatic" to true)
        val proposed = cfg.withProfile(profile.change("rules" to JSONArray().put(rule)))
        return RulePreviewPlan(cfg, profile, proposed, Native.app.ipDatabases.value)
    }

    @Test fun keepsBatchesAlignedWithStartTimesAndReportsProgressOnTheCaller() = runBlocking {
        val preview = plan(newRule().change("name" to "Reader", "apps" to sample.app, "ips" to sample.ip,
            "ports" to "443", "protocol" to "tcp", "phase" to "foreground", "network" to "wifi", "ssid" to sample.ssid))
        val history = List(660) { i ->
            sample.copy(id = i.toString(), time = sample.time + i, background = i % 2 == 0)
        } + sample.copy(id = "summary", status = "total", time = sample.time + 500)
        val caller = Thread.currentThread()
        val progress = mutableListOf<Int>()
        val rows = preview.previewRules(history, sample.time + 50, sample.time + 650) { done, total ->
            assertSame(caller, Thread.currentThread())
            assertEquals(600, total)
            progress.add(done)
        }
        assertEquals(0, progress.first())
        assertEquals(600, progress.last())
        assertTrue(progress.any { it in 1..599 })
        assertEquals((649 downTo 50).map { it.toString() }, rows.map { it.event.id })
        assertTrue(rows.all { it.unknown == null })
        assertTrue(rows.all { ("blocked" in it.changes) == (it.event.background == false) })
        val detail = preview.previewRuleDetails(rows.first().event)
        assertEquals(rows.first().changes, detail.values("changes").toSet())
        assertEquals(listOf("#1 · Reader"), detail.getJSONObject("proposed").values("matches"))
        assertTrue(detail.getJSONObject("current").values("matches").isEmpty())
    }

    @Test fun changingAnEntryKeepsTheExitButChangesDnsAndProviderRoutes() = runBlocking {
        val entry = testWireServer("Entry", 1)
        val exit = testWireServer("Exit", 2).change("provider" to "Example")
        val cfg = initial().replace("connections", entry).replace("connections", exit)
        val profile = cfg.profiles.single().toggleLink(exit.id, true).withDefault("provider:Example")
            .change("dns" to exit.id)
        val chain = doc("id" to newId(), "provider" to "Example")
        val next = profile.toggleLink(exit.id, false).toggleLink(chain.id, true).change("dns" to chain.id)
        val proposed = cfg.withWireChain(chain, listOf(entry.id, exit.id)).withProfile(next)
        val preview = RulePreviewPlan(cfg.withProfile(profile), profile, proposed, Native.app.ipDatabases.value)
        val query = sample.copy(id = "dns", destPort = 53, protocol = "udp", dns = true,
            domain = "reader.example", ip = "10.111.0.2", visibility = "query")
        val flow = preview.previewRuleDetails(sample)
        assertTrue("route" in flow.values("changes"))
        assertEquals("Entry → Exit", flow.getJSONObject("proposed").previewDecisionFields(proposed, false, next)["VPN selection"])
        val dns = preview.previewRuleDetails(query)
        assertTrue("dns" in dns.values("changes"))
        assertEquals("Entry → Exit", dns.getJSONObject("proposed").previewDecisionFields(proposed, true, next)["DNS route"])
    }

    @Test fun dnsOnlyResolverChangeUsesQuestionsAndLeavesConnectionsAlone() = runBlocking {
        val preview = plan(newRule().change("name" to "Local DNS", "route" to "", "dns" to "direct",
            "resolver" to "192.0.2.53", "domains" to "reader.example"))
        val query = sample.copy(id = "dns", destPort = 53, protocol = "udp", dns = true,
            domain = "reader.example", ip = "10.111.0.2", visibility = "query")
        val rows = preview.previewRules(listOf(query, sample.copy(domain = query.domain, visibility = "tls")))
        assertNull(rows.first().unknown)
        assertTrue("dns" in rows.first().changes)
        assertFalse("route" in rows.first().changes)
        assertFalse("dns" in rows.last().changes)
        val detail = preview.previewRuleDetails(query)
        assertEquals(rows.first().changes, detail.values("changes").toSet())
        val fields = detail.getJSONObject("proposed").previewDecisionFields(initial(), dns = true)
        assertEquals("#1 · Local DNS", fields["Decision"])
        assertTrue(fields.getValue("DNS server").contains("192.0.2.53"))
        assertTrue(fields.getValue("DNS server").contains("Plain DNS"))
    }

    @Test fun oneAliasExceptionLeavesOtherTargetsBlockedAndTheDnsRouteIntact() = runBlocking {
        val cfg = initial()
        val list = doc("enabled" to true, "name" to "Test list", "text" to "ads.example")
        val profile = cfg.profiles.single().withDefault("direct").change("cnamePolicy" to "block", "lists" to JSONArray().put(list))
        val query = sample.copy(dns = true, protocol = "udp", destPort = 53, domain = "reader.example", visibility = "query",
            details = doc("dnsEvidence" to doc("at" to sample.time),
                "dnsAliases" to JSONArray(listOf("one.ads.example", "two.ads.example"))).toString())
        val expires = query.time + 60_000
        val entry = doc("id" to newId(), "kind" to "alias", "domain" to query.domain, "alias" to "one.ads.example",
            "app" to sample.app, "expires" to expires)
        val after = cfg.withProfile(profile.withDnsException(entry))
        val preview = RulePreviewPlan(cfg.withProfile(profile), profile, after, Native.app.ipDatabases.value)
        val result = preview.previewRuleDetails(query)
        assertEquals(setOf("dns"), result.values("changes").toSet())
        val fields = result.getJSONObject("proposed").previewDecisionFields(after, dns = true)
        assertEquals("Direct (no VPN)", fields["DNS route"])
        val aliases = fields.getValue("CNAME alias").lines()
        assertTrue(aliases.first().contains("Exception applied · one.ads.example"))
        assertTrue(aliases.first().contains(sample.app) && aliases.first().contains(timestamp(expires)))
        assertTrue(aliases.last().contains("Answer refused · two.ads.example"))
    }

    @Test fun localAnswerPreviewShowsAddressesAtHomeAndProtectsTheNameAway() = runBlocking {
        val preview = plan(newRule().change("name" to "Printer", "route" to "", "dns" to "answer",
            "answer" to "192.168.8.11, fd00::11", "domains" to "=printer.example", "network" to "wifi", "ssid" to "Lab"))
        val query = sample.copy(destPort = 53, protocol = "udp", dns = true, domain = "printer.example",
            ip = "10.111.0.2", visibility = "query")
        val atHome = preview.previewRuleDetails(query)
        assertTrue("dns" in atHome.values("changes"))
        val fields = atHome.getJSONObject("proposed").previewDecisionFields(preview.proposed, true, preview.draft)
        assertEquals("#1 · Printer", fields["Decision"])
        assertEquals("192.168.8.11\nfd00::11", fields["Addresses"])
        assertFalse(fields.keys.any { it in setOf("DNS server", "If unavailable", "VPN selection") })

        val away = preview.previewRuleDetails(query.copy(network = "mobile", ssid = ""))
        assertTrue("blocked" in away.values("changes"))
        val denied = away.getJSONObject("proposed").previewDecisionFields(preview.proposed, true)
        assertEquals(LOCAL_NAME_BLOCKED, denied["Decision"])
        assertFalse("Addresses" in denied)
    }

    @Test fun listExceptionNeedsEvidenceFromTheOpeningDecision() = runBlocking {
        val base = initial()
        val list = doc("enabled" to true, "name" to "Local list", "text" to sample.ip)
        val profile = base.profiles.single().withDefault("direct").change("lists" to JSONArray().put(list))
        val cfg = base.withProfile(profile)
        val rule = newRule().change("name" to "Exception", "route" to "default",
            "domains" to "reader.example", "bypass" to true)
        val preview = RulePreviewPlan(cfg, profile, cfg.withProfile(profile.replace("rules", rule)),
            Native.app.ipDatabases.value)
        val late = sample.copy(domain = "reader.example", visibility = "tls")
        val early = late.copy(id = "two", time = late.time + 1, details = doc(
            "websiteSource" to "tls", "policyDomain" to late.domain, "websiteCheckMs" to 1,
        ).toString())
        val rows = preview.previewRules(listOf(late, early))
        assertTrue(rows.first().changes.containsAll(listOf("allowed", "direct")))
        assertTrue(rows.last().changes.isEmpty())
        assertNotNull(rows.last().unknown)
        val detail = preview.previewRuleDetails(early)
        assertEquals("Local list", detail.getJSONObject("current").text("list"))
        assertTrue(detail.getJSONObject("proposed").getBoolean("bypass"))
    }

    @Test fun snapshotSeparatesServerSelectionDnsAndChangedListsAcrossProfiles() = runBlocking {
        val vpn = doc("kind" to "wg", "id" to newId(), "name" to "First", "provider" to "Example")
        val next = vpn.change("id" to newId(), "name" to "Second")
        val base = initial().replace("connections", vpn).replace("connections", next)
        val left = base.profiles.single().toggleLink(vpn.id, true).withDefault("provider:Example")
            .replace("lists", doc("id" to newId(), "name" to "Lab", "enabled" to true, "text" to "192.0.2.1"))
        val right = Doc(left.toString()).change("id" to newId(), "lists" to null, "dns" to "direct")
            .toggleLink(vpn.id, false).toggleLink(next.id, true)
        val before = base.withProfile(left)
        val after = Doc(base.toString()).withProfile(right).switchProfile(right.id)
        val preview = RulePreviewPlan(before, left, after, Native.app.ipDatabases.value, right)
        val question = sample.copy(id = "dns", destPort = 53, protocol = "udp", dns = true,
            domain = "reader.example", ip = "10.111.0.2", visibility = "query")
        val listed = sample.copy(id = "listed", ip = "192.0.2.1")
        val rows = preview.previewRules(listOf(sample, question, listed)).associateBy { it.event.id }
        assertEquals(setOf("route"), rows.getValue(sample.id).changes)
        assertEquals(setOf("dns", "direct"), rows.getValue(question.id).changes)
        assertTrue("allowed" in rows.getValue(listed.id).changes)
        val detail = preview.previewRuleDetails(sample)
        assertEquals("First", detail.getJSONObject("current").previewDecisionFields(before, false, left)["VPN selection"])
        assertEquals("Second", detail.getJSONObject("proposed").previewDecisionFields(after, false, right)["VPN selection"])
        val same = RulePreviewPlan(before, left, Doc(before.toString()), Native.app.ipDatabases.value)
        assertTrue(same.previewRules(listOf(sample, question, listed)).all { it.changes.isEmpty() && it.unknown == null })
    }

    @Test fun changingAGroupUsesTheSameOfflineOwnerInTheSimulatorAndPreview() = runBlocking {
        val cfg = initial()
        val event = sample.copy(ip = "8.8.8.8")
        val databases = Native.app.ipDatabases.value
        val owner = databases.policyNetworkOwner(event.ip)
        assertEquals("15169", owner.number)
        assertNotEquals("?", owner.name)
        val group = doc("id" to newId(), "name" to "Office", "ips" to sample.ip)
        val rule = newRule().change("name" to "Office access", "destinationGroup" to group.id,
            "operators" to owner.name.lowercase(), "asns" to owner.number)
        val profile = cfg.profiles.single().withDefault("direct").saveSharedGroup(SharedGroup.DESTINATIONS, null, group).saveRule(rule, true)
        val draft = profile.saveSharedGroup(SharedGroup.DESTINATIONS, group, group.change("ips" to event.ip))
        val trace = Native.request("trace", doc("settings" to cfg.payload(draft, doc()),
            "packet" to doc("ip" to event.ip, "port" to 443, "protocol" to "tcp")))
        assertEquals(owner.name, trace.text("operator"))
        assertEquals(owner.number, trace.text("asn"))
        assertEquals("block", trace.getJSONObject("decision").text("Route"))
        val plan = RulePreviewPlan(cfg.withProfile(profile), profile, cfg.withProfile(draft), databases)
        val rows = plan.previewRules(listOf(event, sample.copy(id = "other")))
        assertEquals(listOf(event.id), rows.filter { "blocked" in it.changes }.map { it.event.id })
        assertTrue(rows.all { it.unknown == null })
    }

    @Test fun cancellationStopsTheBatchAndTheNextPreviewUsesOfflineCountries() = runBlocking {
        val preview = plan(newRule().change("name" to "Country", "countries" to "US"))
        try {
            preview.previewRules(List(600) { sample.copy(id = it.toString()) }) { done, total ->
                if (done in 1 until total) throw CancellationException()
            }
            fail("Preview ignored cancellation")
        } catch (_: CancellationException) { }
        val public = sample.copy(ip = "8.8.8.8")
        val rows = preview.previewRules(listOf(public, sample.copy(id = "lan", ip = "192.168.1.1")))
        assertEquals(listOf(public.id), rows.filter { "blocked" in it.changes }.map { it.event.id })
        assertEquals(rows.first().changes, preview.previewRuleDetails(public).values("changes").toSet())
    }
}
