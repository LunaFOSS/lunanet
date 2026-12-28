package com.lunanet.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.isActive

internal const val WIRE_CHAINS = "WireGuard chains"

@Composable
internal fun WireChains(app: NetApplication, cfg: Doc, p: Doc, close: () -> Unit) {
    val live = app.liveProfile(cfg, p)
    val links by app.links.collectAsStateWithLifecycle()
    val chains = remember(cfg) { cfg.connections.filter { it.isChain } }
    var edit by rememberMenuState("", p.id)
    val active = remember(live) { live.activeIds.toSet() }
    val current = remember(cfg, links) { cfg.currentLinks(links).associateBy { it.text("ID") } }
    SheetFrame(WIRE_CHAINS, close) {
        SheetList {
            item {
                Caption("Save two or more VPNs as one connection. Traffic enters the first VPN and leaves through the last. You can still use each VPN on its own.")
            }
            if (cfg.connections.count { it.isWireServer } >= 2) item {
                Box(Modifier.padding(vertical = 16.dp)) {
                    MainButton("Add chain", icon = Icons.Outlined.Add) { edit = "new" }
                }
            } else item {
                Caption("Import at least two WireGuard VPNs in Network → Add.")
            }
            items(chains, key = { it.id }) { chain ->
                val status = if (chain.id in active) current[chain.id]?.linkState() ?: "Enabled" else "Off"
                val path = cfg.wirePathLabel(chain.id).takeUnless { it == chain.name }.orEmpty()
                Panel {
                    Line(chain.name, joinFields(path, status, cfg.connectionUse(live, chain)),
                        Icons.Outlined.Route, { edit = chain.id })
                }
            }
            if (chains.isEmpty()) item {
                Caption("New chains start off. Choose one in the VPN selector, or turn it on for rules in Network.")
            }
        }
    }
    if (edit == "new") WireChainEditor(app, cfg, p) { edit = "" }
    else if (edit.isNotEmpty()) cfg.connection(edit)?.let {
        WireChainEditor(app, cfg, p, it) { edit = "" }
    }
}

@Composable
internal fun WireChainRow(app: NetApplication, cfg: Doc, p: Doc, server: Doc) {
    if (!server.isWireServer || cfg.connections.none { it.isWireServer && it.id != server.id }) return
    var edit by rememberMenuState(false, p.id to server.id)
    Line("Create a chain", "Start with ${server.name}", Icons.Outlined.Route, { edit = true })
    if (edit) WireChainEditor(app, cfg, p, start = server.id) { edit = false }
}

@Composable
internal fun WireChainEditor(
    app: NetApplication, cfg: Doc, p: Doc, initial: Doc? = null, start: String? = null, close: () -> Unit,
) {
    val live = app.liveProfile(cfg, p)
    val links by app.links.collectAsStateWithLifecycle()
    val phase by app.phase.collectAsStateWithLifecycle()
    val servers = remember(cfg) { cfg.connections.filter { it.isWireServer }.associateBy { it.id } }
    val original = initial?.values("hops").orEmpty()
    val key = initial?.id ?: start
    val visit = rememberCoroutineScope()
    var draft by retain(key) {
        mutableStateOf(when {
            initial == null -> doc("id" to newId(), "kind" to "wg")
            initial.name == cfg.wirePathLabel(initial.id) -> initial.change("name" to "")
            else -> initial
        })
    }
    var hops by retain(key) { mutableStateOf(initial?.values("hops") ?: listOfNotNull(start)) }
    var pick by rememberMenuState(-1, key)
    var delete by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var issue by remember(draft, hops) { mutableStateOf("") }
    val path = hops.joinToString(" → ") { servers[it]?.name ?: "Unavailable" }
    val valid = hops.size >= 2 && hops.all { it in servers }
    val changed = initial == null || hops != original || draft.vpnGroup != initial.vpnGroup ||
        draft.name.trim().ifBlank { path } != initial.name || draft.text("provider").trim() != initial.text("provider")
    val active = draft.id in live.activeIds
    val status = remember(cfg, links, active, hops, initial) {
        if (active && hops == original) cfg.currentLinks(links).status(draft.id) else null
    }
    val health = status?.rows("Hops").orEmpty()
    fun save(remove: Boolean = false) {
        val chosen = draft.change("provider" to draft.text("provider").trim().ifBlank { null })
        val pathIds = hops
        saving = true
        app.save(onSaved = { if (visit.isActive) close() }, onError = { message ->
            if (visit.isActive) {
                saving = false
                issue = message
            }
        }) { current ->
            if (current.connections != cfg.connections || current.vpnGroupNames() != cfg.vpnGroupNames() ||
                current.profiles != cfg.profiles)
                throw InvalidSettings("VPNs or rules changed. Reopen the editor to try again.")
            if (remove) current.removeConnection(requireNotNull(initial))
            else {
                if (current.connection(chosen.id) !== initial)
                    throw InvalidSettings("This chain changed. Reopen it and try again.")
                val group = initial?.vpnGroup.orEmpty()
                val next = current.withWireChain(chosen.change("group" to group.ifEmpty { null }), pathIds)
                when {
                    chosen.vpnGroup != group -> next.moveToVpnGroup(setOf(chosen.id), chosen.vpnGroup)
                    chosen.text("provider") != initial?.text("provider").orEmpty() -> next.pruneServerWeights()
                    else -> next
                }
            }
        }
    }
    Sheet(if (initial == null) "Add chain" else "Chain details", close) {
        PageColumns(first = {
            Field("Name (optional)", draft.name, placeholder = "Use hop names") {
                draft = draft.change("name" to it)
            }
            if (draft.name.isBlank() && valid) Caption("Saves as $path")
            VpnGroupField(cfg, draft) { draft = draft.change("group" to it) }
            Section("Hop order")
            Caption("Sites see the last VPN as your exit. Tap a hop to replace it.")
            Panel {
                for ((index, hop) in hops.withIndex()) {
                    val role = when (index) {
                        0 -> "Entry"
                        hops.lastIndex -> "Exit"
                        else -> "Intermediate"
                    }
                    val state = health.getOrNull(index)
                    val handshake = state?.optLong("Handshake")?.takeIf { it > 0 }
                    if (index > 0) HorizontalDivider()
                    Line(servers[hop]?.displayServer() ?: "Unavailable", joinFields("${index + 1}. $role",
                        state?.linkState().orEmpty(), handshake?.let { "Last handshake · ${demandTime(it)}" }.orEmpty()),
                        onClick = { pick = index }) {
                        Row {
                            if (index > 0) CompactAction("Move hop ${index + 1} up", Icons.Outlined.ArrowUpward) {
                                hops = hops.toMutableList().apply { add(index - 1, removeAt(index)) }
                            }
                            if (index < hops.lastIndex) CompactAction("Move hop ${index + 1} down", Icons.Outlined.ArrowDownward) {
                                hops = hops.toMutableList().apply { add(index + 1, removeAt(index)) }
                            }
                            CompactAction("Remove hop ${index + 1}", Icons.Outlined.Close) { hops = hops - hop }
                        }
                    }
                }
                if (hops.size < servers.size) {
                    if (hops.isNotEmpty()) HorizontalDivider()
                    Line(when (hops.size) { 0 -> "Choose entry VPN"; 1 -> "Choose exit VPN"; else -> "Add hop" },
                        icon = Icons.Outlined.Add, onClick = { pick = hops.size })
                }
            }
            if (valid) TextButton(onClick = { hops = hops.reversed() }) { Text("Reverse order") }
            if (initial == null) {
                Caption("Saving leaves your current VPN connected. Choose the new chain in Network when you’re ready to use it.")
            } else if (active && hops != original && phase != Phase.OFF) {
                RuleWarning("Changing the order reconnects this chain and interrupts traffic using it.")
            }
            if (issue.isNotEmpty()) RuleWarning(issue)
            MainButton(if (initial == null) "Save chain" else "Save changes", valid && changed && !saving) { save() }
        }, second = {
            if (initial != null) {
                Section("In ${p.name}")
                Panel {
                    Line(initial.name, joinFields(status?.linkState().orEmpty(), cfg.connectionUse(live, initial)), Icons.Outlined.Route)
                    VpnStartupRow(app, cfg, p, live, initial, phase)
                }
                status?.optJSONObject("Demand")?.let { VpnDemandDetails(it) }
                if (status != null) VpnPerformance(status)
            }
            if (valid) {
                val next = remember(cfg, draft, hops) { cfg.withWireChain(draft, hops) }
                Disclosure("DNS and failures", next.chainDns(p, draft.id)) {
                    Line("Website lookups", next.chainDns(p, draft.id), Icons.Outlined.Dns)
                    Line("DNS backup", next.chainDns(p, draft.id, backup = true))
                    Line("VPN server names", "Android resolves the first VPN’s name. Each later name uses the preceding VPN’s DNS inside that tunnel. IP addresses need no lookup.")
                    Line("If any hop fails", "Luna never skips a hop. A group can try another VPN. Otherwise the route uses its configured backup or stops.", Icons.Outlined.Shield)
                    if (draft.matchesConnection(p.internet)) Line("Default route backup", next.defaultFailure(p))
                    for (shared in next.sharedBackupHops(p, draft.id)) RuleWarning(shared)
                    Caption("Rules can set their own routes and DNS. Global protections still apply.")
                }
            }
            Disclosure("Provider", draft.text("provider").ifBlank { "No provider" }) {
                Field("Provider name", draft.text("provider")) { draft = draft.change("provider" to it) }
                Caption("Use the same name as the provider on your other VPNs to include this chain in automatic selection when enabled.")
            }
            Caption("Chains can share a first hop. To reach the same WireGuard server over two different paths at once, use separate client keys.")
            if (initial != null) TextButton(onClick = { delete = true }, enabled = !saving) {
                Text("Remove chain", color = MaterialTheme.colorScheme.error)
            }
        })
    }
    if (pick >= 0) {
        val current = hops.getOrNull(pick)
        val choices = servers.values.filter { it.id == current || it.id !in hops }.associate { it.id to it.name }
        RoutePickerSheet(cfg, "Choose VPN for hop ${pick + 1}", current, choices, close = { pick = -1 }) { id ->
            hops = if (pick == hops.size) hops + id else hops.toMutableList().apply { set(pick, id) }
            pick = -1
        }
    }
    if (delete && initial != null) {
        val detail = cfg.removalDetails(p, initial, active && phase != Phase.OFF, false)
        DecisionDialog("Remove ${initial.name}?", detail, "Remove", { delete = false }) {
            delete = false
            save(remove = true)
        }
    }
}

internal fun Doc.chainDns(profile: Doc, exit: String, backup: Boolean = false): String {
    val route = if (backup) profile.text("dnsFallback") else profile.text("dns").ifBlank { "route" }
    val id = if (route == "route") exit else route
    if (id == "block" || id.isEmpty()) return if (backup) "None" else "Blocked"
    if (id.directRoute && profile.optBoolean("noDirect")) return "Direct DNS blocked"
    val path = when {
        id == "direct" -> "Outside the VPN"
        id == "lan" -> "Local network only"
        else -> wirePathLabel(id).ifEmpty { routeName(id) }
    }
    val custom = profile.text(if (backup) "backupResolver" else "resolver").resolverLabel()
    val target = when {
        custom.isNotBlank() -> custom
        id.directRoute -> "Network DNS"
        id.isServerPool -> "Selected VPN’s DNS"
        connection(id)?.isTail == true -> "Tailscale device names only"
        else -> connection(id)?.values("dns")?.joinToString()?.ifEmpty { null } ?: "No DNS server"
    }
    val off = id != exit && !id.directRoute && !hasSelectedServer(profile, id)
    return joinFields(path, target, if (off) "Unavailable" else "")
}

internal fun Doc.sharedBackupHops(profile: Doc, exit: String): List<String> = buildList {
    val path = wireChain(exit).toSet()
    val vpn = connection(exit) ?: return@buildList
    fun warn(key: String, label: String) {
        val backup = profile.text(key)
        if (backup !in profile.activeIds) return
        val shared = wireChain(backup).filter { it in path }
        if (shared.isEmpty()) return
        val names = shared.joinToString { connection(it)?.name ?: "Unavailable" }
        add("$label also depends on $names. A failure there affects both paths.")
    }
    if (vpn.matchesConnection(profile.internet)) warn("fallback", "The default backup")
    val dns = profile.text("dns").ifBlank { "route" }
    if (dns == "route" || vpn.matchesConnection(dns)) warn("dnsFallback", "The DNS backup")
}
