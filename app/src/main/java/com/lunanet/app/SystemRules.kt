package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal const val TAIL_RULE_TITLE = "Automatic Tailscale routing"
internal const val TAIL_RULE_DETAIL = "Use Tailscale for private devices and shared networks unless your own rule chooses a route."

// This system rule lives in the profile. Never copy a changing network map
// into the saved user rules, where stale addresses could override the router.
internal fun Doc.hasTailRule(p: Doc) = p.optBoolean("tailRoutes") || connections.any { it.isTail }

private val dnsLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

// A peer name becomes editable rule syntax. Accept only one device label
// in the network's MagicDNS suffix, with no wildcards or list separators.
private fun magicName(name: String, suffix: String): String {
    val host = name.removeSuffix(".").lowercase()
    val zone = suffix.removeSuffix(".").lowercase()
    if (zone.isEmpty() || host.length > 253 || host.substringAfter('.', "") != zone) return ""
    return host.takeIf { it.split('.').all(dnsLabel::matches) }.orEmpty()
}

internal data class TailDestination(
    val network: String,
    val label: String,
    val addresses: List<String>,
    val peer: String,
    val online: Boolean,
    val subnet: Boolean,
    val dnsName: String = "",
) {
    fun exception(): Doc {
        val draft = newRule().change("route" to network, "ips" to addresses.joinToString())
        if (subnet || dnsName.isBlank()) return draft
        return draft.change("domains" to "=${dnsName.substringBefore('.')}, =$dnsName",
            "matchAnyTarget" to true, "dns" to network)
    }
    fun matches(term: String) = label.contains(term, true) || peer.contains(term, true) ||
        addresses.any { it.contains(term, true) }
}

internal data class TailRuleNetwork(
    val id: String, val name: String, val status: String, val running: Boolean, val suffix: String,
    val targets: List<TailDestination>, val remembered: Int,
) {
    fun search(term: String): TailRuleNetwork? {
        if (term.isEmpty() || name.contains(term, true) || suffix.contains(term, true)) return this
        val matches = targets.filter { it.matches(term) }
        return if (matches.isEmpty()) null else copy(targets = matches)
    }
}

private fun Doc.selectedTailnets(p: Doc): List<Doc> {
    val selected = p.activeIds.toSet()
    return connections.filter { it.isTail && it.id in selected }
}

internal fun Doc.tailRuleNetworks(p: Doc, phase: Phase, links: List<Doc>): List<TailRuleNetwork> {
    return selectedTailnets(p).map { network ->
        // Status can briefly outlive a connection or belong to a sign-in attempt.
        val link = if (phase == Phase.ON) links.status(network.id) else null
        val tail = link?.takeIf { it.text("State") == "Running" }?.optJSONObject("Tail")
            ?.takeIf { it.text("State") == "Running" }
        val suffix = tail?.text("Suffix").orEmpty()
        val status = when (phase) {
            Phase.ON -> link?.linkState() ?: "Connecting…"
            Phase.STARTING -> "Connecting…"
            Phase.OFF -> "Starts with Luna Net"
            Phase.STOPPING -> "Disconnecting…"
            Phase.ERROR -> "Connection error"
        }
        val targets = buildList {
            val peers = tail?.optJSONArray("Peers") ?: return@buildList
            for (index in 0 until peers.length()) {
                val peer = peers.getJSONObject(index)
                // A personal exit node is also a device. Provider exits belong in the
                // exit picker, but any advertised subnet remains a separate destination.
                val device = !peer.isMullvadExit
                if (!device && peer.isNull("Routes")) continue
                val name = peer.text("Name")
                val online = peer.optBoolean("Online")
                if (device) {
                    val ips = peer.values("IPs").filter(String::isNotBlank)
                    if (ips.isNotEmpty()) add(TailDestination(network.id, name.ifBlank { "Device" }, ips, name, online,
                        subnet = false, dnsName = magicName(name, suffix)))
                }
                for (prefix in peer.values("Routes")) {
                    // An exit node's default route is never a shared private destination.
                    if (prefix.substringAfter('/', "").toIntOrNull()?.let { it > 0 } != true) continue
                    add(TailDestination(network.id, prefix, listOf(prefix), name, online, subnet = true))
                }
            }
        }.sortedByDescending { it.subnet }
        TailRuleNetwork(network.id, network.name, status, tail != null, suffix, targets,
            if (tail == null) 0 else link?.optInt("Remembered") ?: 0)
    }
}

@Composable
internal fun rememberTailNetworks(app: NetApplication, cfg: Doc, p: Doc): List<TailRuleNetwork> {
    val phase by app.phase.collectAsStateWithLifecycle()
    val links by app.links.collectAsStateWithLifecycle()
    return remember(cfg, p, phase, links) { cfg.tailRuleNetworks(p, phase, links) }
}

private fun List<TailRuleNetwork>.summary(): String {
    val subnets = sumOf { it.targets.count(TailDestination::subnet) }
    val devices = sumOf { it.targets.size } - subnets
    if (isEmpty()) return "No Tailscale network selected"
    if (devices + subnets == 0) return if (size == 1) first().name + " · " + first().status else "$size networks selected"
    return listOfNotNull(
        if (devices == 1) "1 device" else if (devices > 0) "$devices devices" else null,
        if (subnets == 1) "1 shared network" else if (subnets > 0) "$subnets shared networks" else null,
    ).joinToString(" · ")
}

@Composable
internal fun TailRuleSetting(app: NetApplication, cfg: Doc, draft: Doc, change: (Boolean) -> Unit) {
    var preview by remember { mutableStateOf(false) }
    Panel {
        Toggle(TAIL_RULE_TITLE, TAIL_RULE_DETAIL,
            draft.optBoolean("tailRoutes"), change)
        TextButton(onClick = { preview = true }) { Text("View system rule") }
    }
    if (preview) TailRuleSheet(app, cfg, draft, { preview = false })
}

@Composable
internal fun TailRuleRow(app: NetApplication, cfg: Doc, p: Doc, open: () -> Unit) {
    val selected = remember(cfg, p) { cfg.selectedTailnets(p).isNotEmpty() }
    val enabled = p.optBoolean("tailRoutes")
    var confirmOff by remember(enabled) { mutableStateOf(false) }
    fun change(value: Boolean) {
        app.save { it.updateProfile(p.id) { current -> current.change("tailRoutes" to value) } }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val route = if (enabled && !selected) "No network selected" else "Tailscale"
        NetworkRow("Private devices", route, Modifier.weight(1f), open)
        Switch(enabled, { if (it) change(true) else confirmOff = true },
            modifier = Modifier.semantics { contentDescription = TAIL_RULE_TITLE })
    }
    if (confirmOff) DecisionDialog("Turn off automatic Tailscale routing?",
        "Private addresses and device names may use your default connection. Your rules and Tailscale connections stay on.",
        "Turn off", { confirmOff = false }) {
        confirmOff = false
        change(false)
    }
}

@Composable
private fun TailRuleHelp() {
    HelpButton("How Tailscale routing works") {
        Line("Your rules come first",
            "A direct rule for local addresses also covers shared subnets. Choose a Tailscale backup under “If that fails” to reach them away from home.")
        Line("While connecting",
            "Automatic routes and short names like nas wait for the device lists from all selected Tailscale networks.")
        Line("Overlapping networks",
            "Luna blocks a destination that could belong to multiple networks. Create an exception to choose one network for the device and its MagicDNS names.")
        Line("Old destinations",
            "Automatic routing still blocks missing names, addresses and shared networks after a restart. Review them on the connected network to forget individual entries.")
        Caption("Unmatched Tailscale addresses and names ending in .ts.net are also blocked.")
    }
}

@Composable
internal fun TailRuleSheet(
    app: NetApplication, cfg: Doc, p: Doc, close: () -> Unit, env: Doc? = null,
    request: (String, Doc) -> Doc = { op, args -> Native.request(op, args) },
) {
    val networks = rememberTailNetworks(app, cfg, p)
    val enabled = p.optBoolean("tailRoutes")
    var query by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf<TailDestination?>(null) }
    var exception by remember { mutableStateOf<Doc?>(null) }
    var test by remember { mutableStateOf<TraceTarget?>(null) }
    var review by remember(p.id) { mutableStateOf<String?>(null) }
    val results = remember(networks, query) { networks.mapNotNull { it.search(query.trim()) } }
    SheetFrame(TAIL_RULE_TITLE, close, titleAction = { TailRuleHelp() }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (enabled) "On · Use the matching Tailscale network" else "Off · Automatic routing is disabled",
                style = MaterialTheme.typography.titleSmall)
            Caption("Your rules run first. Rules that choose Tailscale as a route or backup work even when this is off.")
            if (networks.sumOf { it.targets.size } > 8 || query.isNotEmpty()) {
                Caption(networks.summary())
                Field("Search devices, networks or IPs", query) { query = it }
            }
        }
        key(query) {
            SheetList {
                if (networks.isEmpty()) item { Line("No network selected", "Turn on a Tailscale network in Network.") }
                else if (results.isEmpty()) item { Line("No matches") }
                for (network in results) {
                    item {
                        Section(network.name)
                        Caption(listOfNotNull(network.status, network.suffix.takeIf(String::isNotBlank)?.let {
                            "MagicDNS · $it"
                        }).joinToString(" · "))
                        if (network.remembered > 0) TextButton({ review = network.id }) {
                            Text("Review old destinations")
                        }
                        if (network.targets.isEmpty()) Line(if (network.running) "No shared networks or devices"
                            else "Connect to see devices and shared networks.")
                    }
                    items(network.targets) { target ->
                        val shared = target.subnet
                        val detail = if (shared) "Shared by ${target.peer.ifBlank { "a subnet router" }}"
                            else target.addresses.joinToString("\n")
                        val interactive = env != null
                        val selected = expanded == target
                        Line(target.label, if (target.online) detail else "$detail · Offline",
                            if (shared) Icons.Outlined.Lan else Icons.Outlined.Devices,
                            onClick = if (interactive) ({ expanded = if (selected) null else target }) else null) {
                            if (interactive) Icon(if (selected) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                        }
                        if (interactive && selected) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                TextButton({ test = TraceTarget(ip = target.addresses.first().substringBefore('/')) }) {
                                    Text("Test route")
                                }
                                if (target.dnsName.isNotBlank()) TextButton({ test = TraceTarget(dnsName = target.dnsName) }) {
                                    Text("Test DNS")
                                }
                                TextButton({ exception = target.exception() }) { Text("Create exception") }
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
    // Keep the live list, scroll position and open destination underneath child editors.
    exception?.let { RuleEditor(app, cfg, p, it, onSaved = { close() }) { exception = null } }
    test?.let { target -> if (env != null) Trace(app, cfg, p, env, { test = null }, target) }
    review?.let { id ->
        val network = networks.firstOrNull { it.id == id && it.running }
        val dismiss = { review = null }
        if (network == null) Sheet("Old destinations", dismiss) { Caption("This network is no longer connected.") }
        else key(id) { OldDestinationsSheet(app, network, dismiss, request) }
    }
}
