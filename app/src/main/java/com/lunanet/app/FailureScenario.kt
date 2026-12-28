package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONArray

private val dnsFailures = mapOf(
    "" to "No timeout", "first" to "First server times out",
    "primary" to "All primary servers time out", "all" to "All servers time out",
)
private val networkChoices = (ruleNetworks - "") + ("offline" to "Offline")
private val trustedChoices = mapOf("" to "Unavailable", "match" to "On this network", "away" to "Outside this network")
private val expectations = mapOf(
    "" to "Show any result", "protected" to "Never go outside a VPN",
    "vpn" to "Use a VPN", "direct" to "Direct (no VPN)", "block" to "Block by policy",
    "failed" to "No available path",
)

internal data class FailureScenario(
    val down: Set<String> = emptySet(),
    val privateRoutes: Set<String> = emptySet(),
    val dns: String = "",
    val servers: Set<String> = emptySet(),
    val network: String = "",
    val ssid: String = "",
    val expected: String = "",
    val trusted: Map<String, String> = emptyMap(),
) {
    val active get() = this != empty
    val checksOutcome get() = expected.isNotBlank()

    fun payload() = doc("down" to JSONArray(down), "private" to JSONArray(privateRoutes),
        "dns" to dns, "servers" to JSONArray(servers), "network" to network, "ssid" to ssid, "expected" to expected,
        "trusted" to if (trusted.isEmpty()) null else Doc(trusted))

    fun summary(cfg: Doc): String = buildList {
        if (network.isNotEmpty()) add(joinFields(networkChoices[network].orEmpty(), ssid))
        if (trusted.size == 1) trusted.entries.single().let { (id, state) ->
            add(if (state == "match") "On “${cfg.trustedName(id)}”" else "Outside “${cfg.trustedName(id)}”")
        } else if (trusted.isNotEmpty()) add("${trusted.size} network checks")
        if (down.isNotEmpty()) add(if (down.size == 1) "${cfg.routeName(down.first())} off" else "${down.size} VPNs off")
        if (privateRoutes.isNotEmpty()) add("Private routes unavailable")
        if (dns.isNotEmpty()) add(dnsFailures.getValue(dns))
        if (servers.isNotEmpty()) add(if (servers.size == 1) "${displayResolver(servers.first())} unavailable" else "${servers.size} DNS servers off")
        if (checksOutcome) add("Expect ${expectations[expected] ?: cfg.routeName(expected)}")
    }.joinToString(" · ")

    companion object { val empty = FailureScenario() }
}

// Keep credentials, full server configurations and node IDs out of the
// simulator. Route references, pool membership and DNS endpoints suffice.
internal fun Doc.simulationLinks() = JSONArray(connections.map { c ->
    doc("id" to c.id, "kind" to c.text("kind"), "provider" to c.text("provider"),
        "hops" to c.optJSONArray("hops"), "group" to c.text("group"), "dns" to c.optJSONArray("dns"))
})

@Composable
internal fun ScenarioChooser(
    cfg: Doc, profile: Doc, scenario: FailureScenario, env: Doc? = null, change: (FailureScenario) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Line("Simulate failures", scenario.summary(cfg).ifEmpty { "VPNs, private routes, DNS and network changes" },
        Icons.Outlined.Science, { open = true })
    if (!open) return
    var draft by remember { mutableStateOf(scenario) }
    val enabled = remember(profile) { profile.activeIds.toSet() }
    val active = remember(cfg, enabled) { cfg.connections.filter { it.id in enabled } }
    val hops = remember(cfg, profile) { cfg.activeWireHops(profile) }
    val servers = remember(active, profile, env?.optJSONArray("servers")?.toString()) {
        buildSet {
            addAll(env?.values("servers").orEmpty())
            add(profile.text("resolver"))
            add(profile.text("backupResolver"))
            for (rule in profile.rows("rules")) if (rule.optBoolean("enabled")) add(rule.text("resolver"))
            for (vpn in active) addAll(vpn.values("dns"))
            remove("")
        }.associateWith(::displayResolver)
    }
    val allLinks = remember(active, hops, cfg) {
        buildMap {
            for (link in active) put(link.id, link.name)
            if (hops.isNotEmpty()) for (link in cfg.connections) {
                if (link.id in hops && link.id !in this) put(link.id, "${link.name} · Chain hop")
            }
        }
    }
    val tails = active.filter { it.isTail && it.id !in draft.down }
    Sheet("Simulate failures", { open = false }) {
        Caption("Test ${profile.name} without changing your connection.")
        Panel {
            if (allLinks.isNotEmpty()) FailureSelection("Disconnected VPNs", allLinks, draft.down, cfg) {
                draft = draft.copy(down = it, privateRoutes = draft.privateRoutes - it)
            }
            if (hops.isNotEmpty()) Caption("A disconnected hop makes every chain using it unavailable.")
            if (tails.isNotEmpty()) FailureSelection("Unavailable private routes", tails.associate { it.id to it.name },
                draft.privateRoutes, cfg) { draft = draft.copy(privateRoutes = it) }
            Pick("DNS timeouts", draft.dns, dnsFailures) {
                draft = draft.copy(dns = it, servers = if (it == "all") emptySet() else draft.servers)
            }
            if (servers.isNotEmpty() && draft.dns != "all") {
                FailureSelection("Unavailable DNS servers", servers, draft.servers) { draft = draft.copy(servers = it) }
            }
            val default = if (env == null) "As recorded" else "Current network"
            Pick("Network", draft.network, mapOf("" to default) + networkChoices) {
                draft = draft.copy(network = it, ssid = if (it == "wifi") draft.ssid else "",
                    trusted = if (it == "wifi") draft.trusted else emptyMap())
            }
            if (draft.network == "wifi") {
                Field("Wi-Fi name", draft.ssid) { draft = draft.copy(ssid = it) }
                val networks = remember(cfg) { cfg.rows(TRUSTED) }
                if (networks.isNotEmpty()) Disclosure("Trusted networks",
                    if (draft.trusted.isEmpty()) "No readings" else "${draft.trusted.size} set") {
                    Caption("Set the result of each network check separately from the simulated Wi-Fi name.")
                    CaptureList {
                        items(networks, key = { it.id }) { network ->
                            Pick(network.name, draft.trusted[network.id].orEmpty(), trustedChoices) { reading ->
                                val next = if (reading.isEmpty()) draft.trusted - network.id else draft.trusted + (network.id to reading)
                                draft = draft.copy(trusted = next)
                            }
                        }
                    }
                }
            }
        }
        Panel {
            RoutePick(cfg, "Expected result", draft.expected, expectations + active.associate { it.id to it.name }, profile = profile) {
                draft = draft.copy(expected = it)
            }
        }
        if (draft.expected == "protected") Caption("An eligible backup outside the VPN also counts as a mismatch.")
        MainButton("Apply to test") { change(draft); open = false }
        if (draft.active || scenario.active) TextButton(onClick = { change(FailureScenario.empty); open = false }) {
            Text("Reset simulation")
        }
    }
}

@Composable
private fun FailureSelection(
    title: String, options: Map<String, String>, selected: Set<String>, cfg: Doc? = null, change: (Set<String>) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Line(title, selected.joinToString(limit = 3, truncated = "…") { options[it].orEmpty() }.ifBlank { "None" },
        onClick = { open = true })
    if (!open) return
    val folders = remember { VpnFolders() }
    val vpns = remember(cfg, options) { cfg?.connections?.filter { it.id in options }.orEmpty() }
    var query by remember { mutableStateOf("") }
    val term = query.trim()
    val byId = remember(vpns) { vpns.associateBy { it.id } }
    val row: @Composable (String) -> Unit = { id ->
        val detail = byId[id]?.let { if (it.isTail) "Tailscale" else it.text("provider") }.orEmpty()
        Line(options.getValue(id), detail, onClick = { change(if (id in selected) selected - id else selected + id) }) {
            Checkbox(id in selected, onCheckedChange = null)
        }
    }
    SheetFrame(title, { open = false }, titleAction = { TextButton(onClick = { open = false }) { Text("Done") } }) {
        if (options.size > 8) Box(Modifier.padding(horizontal = 18.dp)) {
            SearchField("Search", query) { query = it }
        }
        key(term) {
            SheetList {
                if (cfg == null) items(options.keys.filter { it.contains(term, true) }) { row(it) }
                else vpnRows(vpns.filter { it.name.contains(term, true) || it.vpnGroup.contains(term, true) ||
                    it.text("provider").contains(term, true) },
                    folders, term.isNotEmpty(), selected) { row(it.id) }
            }
        }
    }
}

internal fun String.expectationLabel() = when (this) {
    "met" -> "Matches expectation"
    "miss" -> "Unexpected result"
    else -> "Expectation uncertain"
}
