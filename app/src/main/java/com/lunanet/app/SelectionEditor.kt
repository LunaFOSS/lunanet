package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private fun selectionDetail(id: String) = when (id) {
    "balanced" -> "Weigh connection time, reliability and transfer speeds."
    "latency" -> "Favor servers that connect quickly."
    "speed" -> "Favor faster downloads and uploads."
    "reliability" -> "Favor consistent connection times and fewer failures."
    "leastBusy" -> "Choose the server with the fewest open or pending connections."
    "lowestTraffic" -> "Choose the server transferring the least data right now."
    "roundRobin" -> "Give each available server a turn."
    "weighted" -> "Give some servers a larger share of new connections."
    "random" -> "Pick an available server at random."
    "" -> "Choose again for every new connection."
    "app" -> "Keep a server for each app Luna can identify."
    "destination" -> "Reuse a server across apps for the same website or IP."
    "appDestination" -> "Keep a server for each app and website or IP pair."
    "interval" -> "Switch servers for new connections after a set time."
    "session" -> "Switch when an app connects again after a break."
    else -> ""
}

@Composable
private fun SelectionPick(
    title: String, selected: String, first: String, options: Map<String, String>,
    second: String, extra: Map<String, String>, choose: (String) -> Unit,
) {
    var open by rememberMenuState(false)
    val detail = if (selected in serverRotations) joinFields(second, extra.getValue(selected))
        else (options[selected] ?: extra.getValue(selected))
    Line(title, detail, onClick = { open = true }) { Icon(Icons.Outlined.ExpandMore, title) }
    if (open) Sheet(title, { open = false }) {
        for ((heading, group) in listOf(first to options, second to extra)) {
            Section(heading)
            Panel {
                for ((id, label) in group) Line(label, selectionDetail(id), onClick = {
                    open = false
                    choose(id)
                }) { RadioButton(selected == id, null) }
            }
        }
    }
}

private val performanceStrategies = serverStrategies - balancingStrategies.keys

@Composable
internal fun SelectionEditor(app: NetApplication, cfg: Doc, p: Doc, pool: String?, close: () -> Unit) {
    val original = retain(p.id, pool) { p }
    val defaults = remember(original) { original.serverSelection }
    val previous = remember(original, pool) { if (pool == null) defaults else original.poolSelections[pool] }
    val servers = retain(p.id, pool) { cfg.connections.filter { it.isVpn && (pool == null || it.matchesConnection(pool)) } }
    SelectionForm(
        pool?.let(::poolTitle) ?: "Profile settings", original, servers, previous, defaults,
        if (pool == null) null else "Use profile settings",
        if (pool == null) "Applies to providers and folders without custom settings in ${original.name}." else defaults.summary,
        close,
    ) { next, valid ->
        PolicySubmit(app, p, close, valid && previous != next, "Save changes", null) { current ->
            if (current.connections.filter { it.isVpn && (pool == null || it.matchesConnection(pool)) } != servers)
                throw InvalidSettings("VPNs changed. Reopen these settings.")
            current.updateProfile(original.id) { latest ->
                if (latest.serverSelection != defaults || pool != null && latest.poolSelections[pool] != previous)
                    throw InvalidSettings("Server selection changed. Reopen these settings.")
                if (pool == null) requireNotNull(next).applyTo(latest) else latest.withPoolSelection(pool, next)
            }
        }
    }
}

@Composable
internal fun RuleSelectionField(cfg: Doc, p: Doc, draft: Doc, pools: Set<String>, update: (Doc) -> Unit) {
    val previous = draft.selectionOverride
    var open by rememberMenuState(false, draft.id)
    Panel {
        Line("Server selection", previous?.let { "Custom · ${it.summary}" } ?: "Use provider and folder settings",
            onClick = { open = true })
    }
    if (open) {
        val servers = remember(cfg, pools) {
            cfg.connections.filter { server -> server.isVpn && (pools.isEmpty() || pools.any(server::matchesConnection)) }
        }
        val defaults = pools.firstOrNull()?.let(p::selectionFor) ?: p.serverSelection
        val hint = when (pools.size) {
            0 -> "The default currently uses a fixed route. These settings apply when it uses a provider or folder."
            1 -> joinFields(poolTitle(pools.first()), defaults.summary)
            else -> "Each provider or folder uses its own settings."
        }
        SelectionForm("Server selection", p, servers, previous, defaults, "Use provider and folder settings",
            hint, { open = false }, rule = true) { next, valid ->
            MainButton("Done", valid) {
                update(draft.change("serverSelection" to next?.encode()))
                open = false
            }
        }
    }
}

@Composable
private fun SelectionForm(
    title: String, original: Doc, servers: List<Doc>, previous: ServerSelection?, defaults: ServerSelection,
    inheritLabel: String?, hint: String, close: () -> Unit, rule: Boolean = false,
    submit: @Composable (ServerSelection?, Boolean) -> Unit,
) {
    val base = previous ?: defaults
    val ids = remember(servers) { servers.mapTo(hashSetOf()) { it.id } }
    val enabled = remember(original, ids) { original.activeIds.filterTo(hashSetOf()) { it in ids } }
    val hasWaiting = remember(original, ids) { original.onDemandIds().any { it in ids && it != original.internet } }
    var inherit by retain(original, title) { mutableStateOf(previous == null) }
    var strategy by retain(original, title) { mutableStateOf(base.strategy) }
    var reuse by retain(original, title) { mutableStateOf(base.rotation.ifEmpty { base.stick }) }
    val interval = retain(original, title) { VpnTimerInput(base.minutes) }
    var weights by retain(original, title) { mutableStateOf(base.weights.filterKeys { it in ids }) }
    var waiting by retain(original, title) { mutableStateOf(base.includeWaiting) }
    val rotating = reuse in serverRotations
    val balancing = strategy in balancingStrategies
    val duration = if (reuse.isEmpty()) 30 else interval.minutes

    Sheet(title, close) {
        if (inheritLabel == null) Caption(hint)
        else Panel { Toggle(inheritLabel, hint, inherit) { inherit = it } }
        if (rule) Caption("Custom settings apply only to providers and folders this rule chooses for connections, backups or DNS. Each keeps separate turns and timers.")
        if (!inherit) {
            Panel {
                SelectionPick("Choose servers by", strategy, "Performance", performanceStrategies,
                    "Share new connections", balancingStrategies) { strategy = it }
                Caption(when {
                    balancing && rotating -> "Luna balances each app’s first server choice and later switches."
                    balancing && reuse.isNotEmpty() -> "Luna balances new choices when it can’t reuse a server."
                    else -> selectionDetail(strategy)
                })
                if (strategy == "weighted" && servers.isNotEmpty()) {
                    var show by rememberMenuState(false)
                    val detail = when (weights.size) {
                        0 -> "All equal"
                        1 -> "1 custom weight"
                        else -> "${weights.size} custom weights"
                    }
                    Line("Server weights", detail, onClick = { show = true })
                    if (show) WeightEditor(servers, enabled, weights, { show = false }) {
                        weights = it
                        show = false
                    }
                }
                if (balancing && (hasWaiting || waiting)) {
                    Toggle("Include waiting VPNs", if (waiting) "Give on-demand VPNs a turn. Only the chosen one starts."
                        else "Prefer VPNs that are already running.", waiting) { waiting = it }
                }
            }
            Panel {
                SelectionPick("Reuse and rotation", reuse, "Choose a server", serverScopes,
                    "Rotate per app", serverRotations) { reuse = it }
                if (reuse.isNotEmpty()) {
                    Caption(when (reuse) {
                        "interval" -> "Each app’s timer starts with its first successful connection. Open connections stay on their server."
                        "session" -> "The break starts when the app’s last connection closes. A DNS lookup through this route can restart the timer."
                        else -> selectionDetail(reuse)
                    })
                    val label = when (reuse) {
                        "interval" -> "Rotate every"
                        "session" -> "New session after"
                        else -> "For up to"
                    }
                    interval.Field(label)
                }
            }
            if (enabled.size < 2 && (balancing || rotating)) {
                Caption("Turn on at least two VPNs in the same provider or folder to switch servers.")
            }
            if (rotating) {
                Caption(if (hasWaiting) "Rotation can start a waiting VPN. If no other server is available, Luna keeps the current one."
                    else "Luna switches each app to another available server when possible.")
            }
        }
        val next = if (!inherit && duration != null) ServerSelection(
            strategy, if (rotating) "app" else reuse, duration, if (rotating) reuse else "",
            if (strategy == "weighted") weights else emptyMap(), balancing && waiting,
        ) else null
        submit(next, inherit || next != null)
    }
}

@Composable
private fun WeightEditor(
    servers: List<Doc>, enabled: Set<String>, initial: Map<String, Int>, close: () -> Unit,
    save: (Map<String, Int>) -> Unit,
) {
    var draft by retain { mutableStateOf(initial.mapValues { it.value.toString() }) }
    var query by retain { mutableStateOf("") }
    val invalid = draft.entries.firstOrNull { it.value.toIntOrNull() !in 1..100 }
    val matches = remember(servers, query) {
        val terms = query.vpnSearchTerms()
        servers.filter { it.matchesVpnQuery(terms) }.sortedByDescending { it.id in enabled }
    }
    SheetFrame("Server weights", close, titleAction = {
        TextButton(enabled = invalid == null, onClick = {
            save(draft.mapValues { it.value.toInt() }.filterValues { it != 1 })
        }) { Text("Done") }
    }) {
        Column(Modifier.padding(horizontal = 18.dp)) {
            if (servers.size > 6) SearchField("Search VPNs", query) { query = it }
            Caption("Use 1–100. A weight of 2 aims for twice as many turns as 1.")
            if (invalid != null) RuleWarning("Enter 1 to 100 for ${servers.first { it.id == invalid.key }.displayServer()}.")
            if (matches.isEmpty()) Caption("No matching VPNs")
        }
        key(query) {
            SheetList {
                items(matches, key = { it.id }) { vpn ->
                    val name = vpn.displayServer()
                    val chain = if (vpn.isChain) "Chain · ${vpn.values("hops").size} hops" else ""
                    Line(name, joinFields(vpn.vpnGroup, chain, if (vpn.id !in enabled) "Off" else "")) {
                        Box(Modifier.width(96.dp).semantics { contentDescription = "Weight for $name" }) {
                            NumberField("Weight", draft[vpn.id] ?: "1") { draft = draft + (vpn.id to it) }
                        }
                    }
                }
            }
        }
    }
}
