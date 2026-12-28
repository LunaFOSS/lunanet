package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal class VpnFolders {
    private var open by mutableStateOf(emptySet<String>())
    fun expanded(key: String) = key in open
    fun show(name: String) { open = open + "group:$name" }
    fun forget(name: String) { open = open - "group:$name" }
    fun toggle(key: String) { open = if (key in open) open - key else open + key }
}

@Composable
private fun VpnFolder(title: String, summary: String, expanded: Boolean, toggle: () -> Unit) {
    Surface(Modifier.padding(vertical = 3.dp), color = if (expanded) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium) {
        Box(Modifier.padding(horizontal = 14.dp)) {
            Line(title, summary, if (expanded) Icons.Outlined.FolderOpen else Icons.Outlined.Folder, toggle) {
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    if (expanded) "Collapse $title" else "Expand $title")
            }
        }
    }
}

// The library, mode switcher and single-route pickers share folder behavior.
// Filtering shows matches inside closed folders without changing the saved expansion state.
internal fun LazyListScope.vpnRows(
    entries: List<Doc>, folders: VpnFolders, searching: Boolean, selected: Set<String>,
    tools: (@Composable (String) -> Unit)? = null, savedFolders: List<String> = emptyList(),
    aggregate: Map<String, String> = emptyMap(), chooseGroup: (@Composable (String) -> Unit)? = null,
    row: @Composable (Doc) -> Unit,
) {
    val groups = entries.groupBy { it.vpnGroup }
    for (name in (groups.keys + aggregate.keys + savedFolders).filter(String::isNotBlank).sortedWith(String.CASE_INSENSITIVE_ORDER)) {
        val members = groups[name].orEmpty()
        val route = "group:$name"
        val open = searching || folders.expanded(route)
        val count = members.count { it.id in selected }
        val details = listOfNotNull(
            when (members.size) { 0 -> if (name in savedFolders) "Empty" else null; 1 -> "1 saved"; else -> "${members.size} saved" },
            when { route in selected -> "Group selected"; count > 0 -> "$count selected"; else -> null }
        ).joinToString(" · ")
        item("folder:$route") {
            if (searching) Section(name)
            else VpnFolder(name, details, open) { folders.toggle(route) }
        }
        if (open) {
            if (tools != null && !searching) item("tools:$route") { tools(name) }
            if (name in aggregate && chooseGroup != null) item(route) { chooseGroup(name) }
            items(members, key = { "vpn:" + it.id }) { Box(Modifier.padding(start = 14.dp)) { row(it) } }
        }
    }
    items(groups[""].orEmpty(), key = { "vpn:" + it.id }) { row(it) }
}

@Composable
internal fun RoutePick(
    cfg: Doc?, title: String, selected: String, options: Map<String, String>,
    placeholder: String? = null, defaultDetail: String = "", profile: Doc? = null, choose: (String) -> Unit,
) {
    val saved = remember(cfg) { cfg?.connections.orEmpty().associateBy { it.id } }
    if (saved.isEmpty() && TAIL_BACKUP !in options) {
        Pick(title, selected, options, placeholder = placeholder, choose = choose)
        return
    }
    var show by remember { mutableStateOf(false) }
    val exits = LocalExitLabels.current
    val selectedName = options[selected]?.let { label ->
        when {
            selected in exits -> "Tailscale · $label · ${exits[selected]}"
            saved[selected]?.isTail == true -> "Saved Tailscale network · $label"
            else -> label
        }
    }
    Line(title, placeholder ?: selectedName ?: "Unavailable", onClick = { show = true }) {
        Icon(Icons.Outlined.ExpandMore, title)
    }
    if (show) RoutePickerSheet(cfg, title, selected.takeIf { placeholder == null }, options, defaultDetail, profile,
        close = { show = false }) {
        show = false
        choose(it)
    }
}

@Composable
internal fun RoutePickerSheet(
    cfg: Doc?, title: String, current: String?, options: Map<String, String>, defaultDetail: String = "",
    profile: Doc? = null, close: () -> Unit, choose: (String) -> Unit,
) {
    val saved = remember(cfg) { cfg?.connections.orEmpty().associateBy { it.id } }
    val folders = remember { VpnFolders() }
    var query by remember { mutableStateOf("") }
    val term = query.trim()
    val exits = LocalExitLabels.current
    val matches = remember(term, saved, options, exits) {
        val terms = term.vpnSearchTerms()
        options.filter { (id, label) -> saved[id].matchesVpnQuery(terms, exits[id], label) }
    }
    val option: @Composable (String, String, String) -> Unit = { id, name, detail ->
        Line(name, detail, onClick = { choose(id) }) {
            RadioButton(current == id, onClick = null)
        }
    }
    SheetFrame(title, close) {
        if (options.size > 8 || query.isNotEmpty()) Box(Modifier.padding(horizontal = 18.dp)) {
            SearchField("Search", query) { query = it }
        }
        key(term) {
            SheetList {
                if (matches.isEmpty()) item { Caption("No matches") }
                val providers = matches.filterKeys { it.startsWith("provider:") }
                val groups = matches.filterKeys { it.startsWith("group:") }.mapKeys { it.key.removePrefix("group:") }
                val system = matches.filterKeys { it !in saved && !it.startsWith("group:") && it !in providers }
                items(system.keys.toList(), key = { "system:$it" }) { id ->
                    option(id, system.getValue(id), when (id) {
                        "default" -> defaultDetail
                        TAIL_BACKUP -> "Use the only connected Tailscale network that lists this device or subnet."
                        else -> ""
                    })
                }
                val servers = matches.keys.mapNotNull { saved[it] }
                if (servers.isNotEmpty() || groups.isNotEmpty() || providers.isNotEmpty()) item { Section("VPNs & Tailscale") }
                if (providers.isNotEmpty()) {
                    val open = term.isNotEmpty() || folders.expanded("providers")
                    if (term.isEmpty()) item("providers") {
                        VpnFolder("Choose by provider", providers[current] ?: "Automatic server selection", open) { folders.toggle("providers") }
                    }
                    if (open) items(providers.keys.toList(), key = { it }) { id ->
                        Box(Modifier.padding(start = 14.dp)) { option(id, providers.getValue(id), "Automatically choose an active VPN from this provider") }
                    }
                }
                vpnRows(servers, folders, term.isNotEmpty(), setOfNotNull(current), aggregate = groups, chooseGroup = { name ->
                    Box(Modifier.padding(start = 14.dp)) {
                        option("group:$name", "Any VPN in $name", "Automatically choose an active WireGuard VPN")
                    }
                }) { server ->
                    option(server.id, server.name, when {
                        server.id in exits -> "Tailscale · ${exits[server.id]}"
                        server.isTail -> "Saved Tailscale network · Use only this one"
                        else -> joinFields(server.infoLine(), saved.wirePathLabel(server.id))
                    })
                }
            }
        }
    }
}
