package com.lunanet.app

import java.time.Instant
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
internal class SharedGroupTest {
    private val base = initial()
    private val apps = doc("id" to newId(), "name" to "Players", "apps" to "example.video, example.music")
    private val ports = doc("id" to newId(), "name" to "Services", "services" to JSONArray()
        .put(doc("protocol" to "tcp", "ports" to "443, 8000-8080"))
        .put(doc("protocol" to "udp", "ports" to "53")))
    private val wifi = doc("id" to newId(), "name" to "Office", "ssids" to JSONArray(listOf("Lab", "Office, West")))
    private val late = doc("id" to newId(), "name" to "Sunday", "windows" to JSONArray()
        .put(doc("days" to JSONArray(listOf(7)), "hours" to "22:00-06:00")))
    private val profile = base.profiles.single().withDefault("direct")
        .saveSharedGroup(SharedGroup.APPS, null, apps)
        .saveSharedGroup(SharedGroup.SERVICES, null, ports)
        .saveSharedGroup(SharedGroup.NETWORKS, null, wifi)
        .saveSharedGroup(SharedGroup.SCHEDULE, null, late)
    private val scope = doc("appGroup" to apps.id, "serviceGroup" to ports.id, "networkGroup" to wifi.id,
        "exceptNetworkGroup" to true, "schedule" to late.id)
    private val rule = scope.change("id" to newId(), "name" to "Limit streaming", "enabled" to true, "route" to "block",
        "metered" to "yes", "batteryMax" to "19", "screenOn" to "no")
    private val office = doc("id" to newId(), "name" to "Main office",
        "ssids" to JSONArray(listOf("Office Wi-Fi")), "gateways" to JSONArray(listOf("192.168.70.1"))).normalizedNetwork()

    @Test fun rememberedScopesFollowTheNetworkEvidenceOnTheWaitingRequest() {
        val cfg = base.replace(TRUSTED, office)
        val group = wifi.change(TRUSTED to JSONArray(listOf(office.id)))
        val p = profile.saveSharedGroup(SharedGroup.NETWORKS, wifi, group)
        val request = doc("network" to "wifi", "ssid" to "Office Wi-Fi")
        assertTrue(request.requestTrustedNetworks(cfg).isEmpty())
        assertTrue(request.requestGroups(p, SharedGroup.NETWORKS).isEmpty())
        assertEquals("On “Office”", request.change("ssid" to "Lab").requestGroups(p, SharedGroup.NETWORKS)[wifi.id])
        val inside = request.change("trusted" to doc(office.id to "match"))
        val outside = request.change("trusted" to doc(office.id to "away"))
        assertEquals("On “Office”", inside.requestGroups(p, SharedGroup.NETWORKS)[wifi.id])
        assertEquals("Outside “Office”", outside.requestGroups(p, SharedGroup.NETWORKS)[wifi.id])
        assertEquals("On “Main office”", inside.requestTrustedNetworks(cfg)[office.id])
        assertNull(outside.change("ssid" to "").requestOnGroup(group))
        val on = doc().withTrustedCondition(office.id)
        val away = on.withTrustedCondition(office.id, outside = true)
        val policy = p.interactive.withGrant(on, "allow", newId()).withGrant(away, "block", newId())
        val grants = policy.rows("grants")
        assertTrue(grants.last().getBoolean("exceptTrustedNetwork"))
        assertTrue(grants.last().firewallConditions(p, cfg).contains("Outside network “Main office”"))
        assertFalse(away.withTrustedCondition("").hasFirewallTarget())
        assertNotNull(on.change("networkGroup" to wifi.id, "exceptNetworkGroup" to true).sharedReferenceProblem(p, cfg))
        Native.request("validate", doc("settings" to cfg.payload(p.withInteractive(policy), doc())))
    }

    @Test fun trustedOnlyGroupsAndInvertedRulesKeepDistinctScopesDuringReviewAndRename() = runBlocking {
        val cfg = base.replace(TRUSTED, office)
        val group = wifi.change("ssids" to null, TRUSTED to JSONArray(listOf(office.id)))
        val p = profile.saveSharedGroup(SharedGroup.NETWORKS, wifi, group)
        val on = newRule().withTrustedCondition(office.id)
        val outside = newRule().withTrustedCondition(office.id, outside = true)
        val named = outside.preparedRule(outside.ruleName(cfg, "", p))
        val custom = on.change("name" to named.name)
        val grouped = newRule().change("networkGroup" to wifi.id)
        val rules = listOf(custom, named, grouped)
        assertTrue(reviewRules(cfg, p, rules, 0L).isEmpty())
        assertTrue(SharedGroup.NETWORKS.matches(group, "main", cfg))
        val indexed = rules.withIndex().toList()
        assertEquals(indexed, RuleQuery(scope = RuleScope.TRUSTED).filter(indexed, p, 0))
        assertTrue(RuleQuery(scope = RuleScope.ALL).filter(indexed, p, 0).isEmpty())
        assertNotNull(grouped.withTrustedCondition(office.id, outside = true).sharedReferenceProblem(p, cfg))
        val updated = office.change("name" to "Workshop")
        val renamed = cfg.withProfile(p.change("rules" to JSONArray(rules))).replace(TRUSTED, updated)
            .refreshTrustedRuleNames(office, updated)
        val saved = renamed.profiles.single().rows("rules")
        assertSame(custom, saved.first())
        assertEquals(outside.ruleName(renamed, "", p), saved[1].name)
        assertTrue(saved[1].name.contains("Workshop"))
        assertSame(grouped, saved.last())
    }

    @Test fun previewUsesTheWholeRuleAfterEditingJustAnAppGroup() = runBlocking {
        val p = profile.saveRule(rule, true)
        val cfg = base.withProfile(p)
        val draft = p.saveSharedGroup(SharedGroup.APPS, apps, apps.change("apps" to "example.news"))
        val plan = RulePreviewPlan(cfg, p, cfg.withProfile(draft), Native.app.ipDatabases.value)
        val time = Instant.parse("2026-01-05T01:30:00Z").toEpochMilli()
        val row = HistoryEntry("matching", time, app = "example.news", ip = "192.0.2.10",
            protocol = "tcp", destPort = 443, network = "wifi", ssid = "Cafe", status = "closed", screenOn = false,
            details = doc("metered" to true, "policyOffset" to 0, "battery" to 19).toString())
        val history = listOf(row, row.copy(id = "trusted", ssid = "Office, West"),
            row.copy(id = "other protocol", protocol = "udp"), row.copy(id = "awake", screenOn = true),
            row.copy(id = "too late", time = time + 5 * 3600_000), row.copy(id = "no details", details = ""))
        val result = plan.previewRules(history, 0, Long.MAX_VALUE) { _, _ -> }
        assertEquals(listOf("matching"), result.filter { "blocked" in it.changes }.map { it.event.id })
        assertEquals(listOf("no details"), result.filter { it.unknown != null }.map { it.event.id })
        assertSame(apps, p.appGroup(apps.id))
        val indexed = p.rows("rules").withIndex().toList()
        val query = RuleQuery(app = "example.news")
        assertEquals(indexed, query.filter(indexed, draft, time))
        assertTrue(query.filter(indexed, p, time).isEmpty())
        assertTrue(rule.ruleConditions(p, cfg).contains("Outside “Office”"))
        assertTrue(cfg.rulePreview(rule, "", p).contains("Players"))
    }

    @Test fun groupUsesCoverDefaultsDecisionsAndRulesAndRespectOverrides() {
        val policy = doc("mode" to "ask", "appGroup" to apps.id).withGrant(scope, "allow", newId())
            .withWatch("example.music", "off")
        val p = profile.withInteractive(policy).saveRule(rule.change("apps" to "example.other"), true)
        assertEquals(3, p.sharedUses(SharedGroup.APPS, apps.id).size)
        assertEquals(2, p.sharedUses(SharedGroup.SCHEDULE, late.id).size)
        val video = p.appPolicies("example.video")
        assertEquals("ask", video.mode)
        assertEquals(rule.id, video.rules.single().value.id)
        assertTrue(video.decisions.single().getBoolean("exceptNetworkGroup"))
        assertEquals("off", p.appPolicies("example.music").mode)
        val other = p.appPolicies("example.other")
        assertEquals(1, other.rules.size)
        assertEquals("off", other.mode)
        assertTrue(other.decisions.isEmpty())
        assertTrue(p.appPolicies("example.mail").rules.isEmpty())
        for (kind in SharedGroup.entries - SharedGroup.DESTINATIONS) {
            val id = scope.text(kind.field)
            assertThrows(InvalidSettings::class.java) { p.removeSharedGroup(kind, id) }
            assertThrows(IllegalArgumentException::class.java) { p.without(kind.collection, id).checkSharedGroups() }
        }
        assertThrows(InvalidSettings::class.java) { scope.change("app" to "example.video").firewallScope() }
        assertThrows(InvalidSettings::class.java) { doc("serviceGroup" to ports.id, "schedule" to late.id).firewallScope() }
        Native.request("validate", doc("settings" to doc("profile" to p)))
    }

    @Test fun previewReviewTreatsAppGroupAndExplicitAppsAsOneTarget() = runBlocking {
        val combined = rule.change("apps" to "example.news", "stop" to "match")
        val subset = rule.change("id" to newId(), "appGroup" to null, "apps" to "example.news")
        val equivalent = subset.change("id" to newId(), "apps" to "example.music, example.news, example.video")
        val inverse = equivalent.change("id" to newId(), "exceptNetworkGroup" to null)
        val problems = reviewRules(base.withProfile(profile), profile, listOf(combined, subset, equivalent, inverse), 1L)
        assertEquals(listOf(2), problems.filter { it.check == RuleCheck.SKIPPED }.map { it.index })
    }

    @Test fun serviceScopesRespectPortPairsAndDoNotBroadenMalformedInput() {
        val services = SharedGroup.SERVICES
        val draft = ports.change("services" to JSONArray().put(doc("protocol" to "tcp", "ports" to ", ,")))
        assertNotNull(profile.sharedProblem(services, services.prepare(draft)))
        val restricted = rule.change("protocol" to "udp", "ports" to "443, 8010")
        assertNotNull(restricted.sharedReferenceProblem(profile))
        assertNull(restricted.change("ports" to "50-55").sharedReferenceProblem(profile))
        assertNull(restricted.change("protocol" to "tcp").sharedReferenceProblem(profile))
        val request = doc("network" to "wifi", "protocol" to "udp", "port" to 443)
        assertTrue(request.requestGroups(profile, services).isEmpty())
        assertEquals(ports.name, request.change("port" to 53).requestGroups(profile, services)[ports.id])
        val networks = SharedGroup.NETWORKS
        assertTrue(request.requestGroups(profile, networks).isEmpty())
        assertEquals("On “Office”", request.change("ssid" to "Lab").requestGroups(profile, networks)[wifi.id])
        assertEquals("Outside “Office”", request.change("network" to "mobile").requestGroups(profile, networks)[wifi.id])
    }

    @Test fun renamingAGroupOnlyChangesItsOwnPartOfGeneratedTitles() {
        val sites = doc("id" to newId(), "name" to apps.name, "domains" to "example.com")
        val auto = rule.change("name" to "Block app group “Players” to group “Players”",
            "generatedName" to true, "destinationGroup" to sites.id)
        val p = profile.saveSharedGroup(SharedGroup.DESTINATIONS, null, sites).saveRule(auto, true)
        val renamed = p.saveSharedGroup(SharedGroup.DESTINATIONS, sites, sites.change("name" to "Servers"))
        assertEquals("Block app group “Players” to group “Servers”", renamed.rows("rules").single().name)
        renamed.checkPolicyEdit("rules", auto, existing = true)
        val disabled = renamed.withPolicyEnabled("rules", auto.id, false)
        assertThrows(InvalidSettings::class.java) { disabled.checkPolicyEdit("rules", auto, existing = true) }
    }

    @Test fun selectiveTransferKeepsGroupMembershipAndRemapsTunnelConditions() {
        val client = doc("kind" to "tail", "name" to "Lab", "id" to newId())
        val watched = rule.change("tunnelId" to client.id, "tunnelState" to "up")
        val p = profile.saveRule(watched, true)
        val file = TransferCatalog(base.withProfile(p).replace("connections", client))
        assertEquals(setOf(client.id), file.required(setOf(p.id)))
        val restored = initial().restoreSettings(file, setOf(p.id), replace = false)
        val imported = restored.profiles.last()
        val stored = imported.rows("rules").single()
        assertNotEquals(client.id, stored.text("tunnelId"))
        assertEquals(restored.connections.single().id, stored.text("tunnelId"))
        assertEquals("Players", stored.groupLabel(SharedGroup.APPS, imported))
        assertEquals(listOf("Lab", "Office, West"), imported.rows("networkGroups").single().values("ssids"))
        Native.request("validate", doc("settings" to doc("profile" to imported)))
    }
}
