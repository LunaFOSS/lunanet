package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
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
    val peerId: String,
    val status: String,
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
    fun search(term: String, saved: SavedPeers? = null): TailRuleNetwork? {
        if (term.isEmpty() || name.contains(term, true) || suffix.contains(term, true)) return this
        val matches = targets.filter {
            it.matches(term) || !it.subnet && saved?.find(id, it.addresses)?.matchesSavedName(term) == true
        }
        return if (matches.isEmpty()) null else copy(targets = matches)
    }
}

private fun Doc.selectedTailnets(p: Doc): List<Doc> {
    val selected = p.activeIds.toSet()
    return connections.filter { it.isTail && it.id in selected }
}

internal fun Doc.runningTail() = takeIf { text("State") == "Running" }?.optJSONObject("Tail")
    ?.takeIf { it.text("State") == "Running" }

internal fun Doc.tailDestinations(network: String, suffix: String): List<TailDestination> {
    // Provider exits stay in the exit picker. A personal exit is also a device.
    if (isMullvadExit && isNull("Routes")) return emptyList()
    val name = text("Name")
    val peerId = if (isMullvadExit) "" else text("ID")
    return buildList {
        if (!isMullvadExit) {
            val ips = values("IPs").filter(String::isNotBlank)
            if (ips.isNotEmpty()) add(TailDestination(network, name.ifBlank { "Device" }, ips, name, peerId,
                tailPathLabel(), subnet = false, dnsName = magicName(name, suffix)))
        }
        for (prefix in values("Routes")) {
            // Exit routes never count as shared private subnets.
            if (prefix.substringAfter('/', "").toIntOrNull()?.let { it > 0 } != true) continue
            val status = if (optBoolean("Online")) "" else "Offline"
            add(TailDestination(network, prefix, listOf(prefix), name, peerId, status, subnet = true))
        }
    }
}

internal fun Doc.tailRuleNetworks(p: Doc, phase: Phase, links: List<Doc>): List<TailRuleNetwork> {
    return selectedTailnets(p).map { network ->
        // Status can briefly outlive a connection or belong to a sign-in attempt.
        val link = if (phase == Phase.ON) links.status(network.id) else null
        val tail = link?.runningTail()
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
                addAll(peers.getJSONObject(index).tailDestinations(network.id, suffix))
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
    val profile = app.liveProfile(cfg, p)
    return remember(cfg, profile, phase, links) { cfg.tailRuleNetworks(profile, phase, links) }
}

@Composable
internal fun TailRuleRow(app: NetApplication, cfg: Doc, p: Doc, open: () -> Unit) {
    val selected = remember(cfg, p) { cfg.selectedTailnets(p).isNotEmpty() }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val detail = if (p.optBoolean("tailRoutes") && !selected) "No network selected" else ""
        NetworkRow(TAIL_RULE_TITLE, detail, Modifier.weight(1f), icon = Icons.Outlined.Hub, open = open)
        TailRuleSwitch(app, p)
    }
}

@Composable
private fun TailRuleSwitch(app: NetApplication, p: Doc) {
    val enabled = p.optBoolean("tailRoutes")
    var confirmOff by remember(p.id, enabled) { mutableStateOf(false) }
    fun change(value: Boolean) {
        app.save { it.updateProfile(p.id) { current -> current.change("tailRoutes" to value) } }
    }
    Switch(enabled, { if (it) change(true) else confirmOff = true },
        modifier = Modifier.semantics { contentDescription = TAIL_RULE_TITLE })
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
        Line("Saved devices",
            "Use a saved hostname or virtual IP to follow the device’s access paths. Connecting to a Tailscale IP directly skips the path list.")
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
internal fun TailRouteActions(
    target: TailDestination, test: (TraceTarget) -> Unit, create: (Doc) -> Unit, viewRouter: (() -> Unit)? = null,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (address in target.addresses) {
            val label = if (target.addresses.size == 1) "Test route" else if (':' in address) "Test IPv6" else "Test IPv4"
            TextButton({ test(TraceTarget(ip = address.substringBefore('/'))) }) { Text(label) }
        }
        if (target.dnsName.isNotBlank()) TextButton({ test(TraceTarget(dnsName = target.dnsName)) }) { Text("Test DNS") }
        TextButton({ create(target.exception()) }) { Text("Create exception") }
        if (viewRouter != null) TextButton(viewRouter) { Text("View router") }
    }
}

@Composable
internal fun TailRuleSheet(
    app: NetApplication, cfg: Doc, p: Doc, close: () -> Unit,
    request: (String, Doc) -> Doc = { op, args -> Native.request(op, args) },
) {
    val networks = rememberTailNetworks(app, cfg, p)
    val enabled = p.optBoolean("tailRoutes")
    var query by retain { mutableStateOf("") }
    var expanded by retain { mutableStateOf<TailDestination?>(null) }
    var device by rememberMenuState<TailDestination?>(null, p.id)
    var exception by rememberMenuState<Doc?>(null, p.id)
    var test by rememberMenuState<TraceTarget?>(null, p.id)
    var review by rememberMenuState<String?>(null, p.id)
    val term = query.trim()
    val saved = remember(cfg) { SavedPeers(cfg) }
    val results = remember(networks, term, saved) { networks.mapNotNull { it.search(term, saved) } }
    SheetFrame(TAIL_RULE_TITLE, close, titleAction = { TailRuleHelp() }) {
        if (networks.sumOf { it.targets.size } > 8 || query.isNotEmpty()) {
            Box(Modifier.padding(horizontal = 18.dp)) {
                SearchField("Search devices, networks or IPs", query) { query = it }
            }
        }
        key(term) {
            SheetList {
                if (term.isEmpty()) item {
                    Panel {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text("${p.name} profile", style = MaterialTheme.typography.titleSmall)
                                Caption(if (enabled) "Use Tailscale for these devices and subnets unless a rule chooses another route."
                                    else "Off. Your Tailscale rules and backups still work.")
                            }
                            TailRuleSwitch(app, p)
                        }
                    }
                }
                if (networks.isEmpty()) item { Line("No network selected", "Turn on a Tailscale network in Network.") }
                else if (results.isEmpty()) item { Line("No matches") }
                for (network in results) {
                    item {
                        Section(network.name)
                        val suffix = network.suffix
                        Caption(joinFields(network.status, if (suffix.isBlank()) "" else "MagicDNS · $suffix"))
                        if (network.targets.size > 8) {
                            val subnets = network.targets.count { it.subnet }
                            val devices = network.targets.size - subnets
                            Caption(joinFields(if (devices == 1) "1 device" else "$devices devices",
                                if (subnets == 1) "1 subnet" else "$subnets subnets"))
                        }
                        if (network.remembered > 0) TextButton({ review = network.id }) {
                            Text("Review old destinations")
                        }
                        if (network.targets.isEmpty()) Line(if (network.running) "No shared networks or devices"
                            else "Connect to see devices and shared networks.")
                    }
                    items(network.targets) { target ->
                        if (target.subnet) {
                            val selected = expanded == target
                            val detail = "Shared by ${target.peer.ifBlank { "a subnet router" }}"
                            Line(target.label, joinFields(detail, target.status), Icons.Outlined.Lan,
                                { expanded = if (selected) null else target }) {
                                Icon(if (selected) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                            }
                            if (selected) TailRouteActions(target, { test = it }, { exception = it },
                                viewRouter = if (target.peerId.isEmpty()) null else ({ device = target }))
                        } else {
                            val alias = saved.find(network.id, target.addresses)
                            val label = joinFields(target.status, alias?.let { "Saved as ${it.name}" }.orEmpty())
                            val detail = target.addresses.joinToString("\n", prefix = label + "\n")
                            Line(target.label, detail, if (alias == null) Icons.Outlined.Devices else Icons.Outlined.Bookmark,
                                { device = target })
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
    device?.let { TailDeviceSheet(app, cfg, p, it.network, it.peerId) { device = null } }
    exception?.let { RuleEditor(app, cfg, p, it) { exception = null } }
    test?.let { target -> Trace(app, cfg, p, deviceEnvironment(app, cfg), { test = null }, target) }
    review?.let { id ->
        val network = networks.firstOrNull { it.id == id && it.running }
        val dismiss = { review = null }
        if (network == null) Sheet("Old destinations", dismiss) { Caption("This network is no longer connected.") }
        else key(id) { OldDestinationsSheet(app, network, dismiss, request) }
    }
}
