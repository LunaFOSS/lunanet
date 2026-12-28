package com.lunanet.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

// Providers may use the same code for a country, state or other region.
private fun Doc.location() = listOf(text("country"), text("city")).filter(String::isNotBlank).joinToString(" · ")
internal fun Doc.infoLine(): String {
    val label = when {
        isTail -> "Saved Tailscale network"
        isChain -> joinFields("WireGuard chain", text("provider"))
        else -> text("provider").ifBlank { "WireGuard" }
    }
    return listOf(label, location(), vpnGroup).filter(String::isNotBlank).joinToString(" · ")
}

internal fun String.vpnSearchTerms() = trim().split(Regex("\\s+")).filter(String::isNotEmpty)

internal fun Doc?.matchesVpnQuery(terms: List<String>, exit: String? = null, label: String? = null): Boolean {
    if (terms.isEmpty()) return true
    val details = this?.infoLine()
    return terms.all { term ->
        label?.contains(term, true) == true || exit?.contains(term, true) == true ||
            details?.contains(term, true) == true || this != null && (name.contains(term, true) ||
            text("endpoint").contains(term, true) || text("host").contains(term, true))
    }
}

internal class ServerFilters {
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    var filter by mutableStateOf(ServerFilter.ALL)
    val folders = VpnFolders()
    class Request(val setting: NetworkSetting?)
    var pending by mutableStateOf<Request?>(null)
        private set

    fun open(setting: NetworkSetting) { pending = Request(setting) }
    fun openAdd() { pending = Request(null) }
    fun consume(request: Request) {
        if (pending === request) pending = null
    }

    fun reset() {
        closeSearch()
        filter = ServerFilter.ALL
    }

    fun closeSearch() {
        searching = false
        query = ""
    }
}

@Composable
internal fun Servers(app: NetApplication, cfg: Doc, p: Doc, phase: Phase, links: List<Doc>, filters: ServerFilters, import: () -> Unit, tail: () -> Unit,
    edit: (Doc) -> Unit, favorite: (Doc) -> Unit, select: (Doc, Boolean) -> Unit, toggle: (Doc, Boolean) -> Unit,
    defaults: () -> Unit, start: () -> Unit, addRule: (Doc) -> Unit, switchVpn: (() -> Unit)?, swap: (Doc) -> Unit) {
    val on = phase != Phase.OFF
    val query = filters.query
    val filter = filters.filter
    val exits = LocalExitLabels.current
    val connections = remember(cfg) { cfg.connections }
    val request = filters.pending
    var setting by retain(p.id) { mutableStateOf(request?.setting) }
    var add by retain(connections.size) { mutableStateOf(request != null && request.setting == null) }
    if (request != null) SideEffect {
        setting = request.setting
        add = request.setting == null
        filters.consume(request)
    }
    setting?.let { NetworkSettingSheet(it, app, cfg, p) { setting = null } }
    if (connections.isEmpty() && (filters.searching || filter != ServerFilter.ALL)) {
        LaunchedEffect(Unit) {
            filters.reset()
        }
    }
    var folderAction by remember { mutableStateOf<FolderAction?>(null) }
    val folders = remember(cfg) { cfg.vpnGroupNames() }
    var deleting by remember { mutableStateOf("") }
    var rename by remember { mutableStateOf("") }
    var manage by retain(p, cfg) { mutableStateOf("") }
    val available = phase != Phase.STOPPING && phase != Phase.STARTING
    val live = app.liveProfile(cfg, p)
    val controls = app.automationControls(p)
    val ids = remember(live) { live.activeIds.toSet() }
    val hops = remember(cfg, live) { cfg.activeWireHops(live) }
    val hasOnDemand = remember(live) { live.onDemandIds().any { it in ids && it != live.internet } }
    val first = p.awaitingMode()
    val library = rememberLazyListState()
    val list = if (filters.searching) rememberLazyListState() else library
    var focusSearch by remember { mutableStateOf(false) }
    val newFolder = { folderAction = FolderAction.Create }
    var revealFolder by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = filters.searching || filter != ServerFilter.ALL) {
        if (filters.searching) filters.closeSearch() else filters.filter = ServerFilter.ALL
    }
    val ordered = remember(cfg, live, query, filter, exits) {
        val terms = query.vpnSearchTerms()
        connections.filter { c ->
            filter.includes(c, ids) && c.matchesVpnQuery(terms, exits[c.id])
        }.sortedWith(if (filter == ServerFilter.RECENT) compareByDescending { it.optLong("recent") }
            else compareBy({ it.id != live.internet }, { it.id !in ids }, { it.text("provider") }, { it.text("country") }, { it.name }))
    }
    if (rename.isNotEmpty()) FolderNameDialog(rename, { rename = "" }, cfg::vpnFolderNameError) { name ->
        val from = rename
        rename = ""
        app.save(onSaved = { filters.folders.forget(from); filters.folders.show(name) }) { it.renameVpnGroup(from, name) }
    }
    if (deleting.isNotEmpty()) DecisionDialog("Delete empty folder?", "Delete the folder “$deleting”?", "Delete",
        { deleting = "" }) {
        val name = deleting
        deleting = ""
        app.save(onSaved = { filters.folders.forget(name) }) { it.deleteVpnFolder(name) }
    }
    cfg.connection(manage)?.let { c ->
        Sheet(c.name, { manage = "" }) {
            Caption(c.infoLine())
            Panel {
                Line(if (c.isTail) "Tailscale settings" else if (c.isChain) "Chain details" else "VPN details", if (c.isTail)
                    "Sign-in, devices and exit node" else if (c.isChain) "Name, folder and hop order" else "Name, folder and WireGuard settings", Icons.Outlined.Settings, {
                    edit(c)
                })
                if (c.isVpn) {
                    VpnStartupRow(app, cfg, p, live, c, phase) { manage = "" }
                    WireChainRow(app, cfg, p, c)
                }
                Line("Move to folder", c.vpnGroup.ifEmpty { "No folder" }, Icons.AutoMirrored.Outlined.DriveFileMove,
                    { folderAction = FolderAction.MoveOne(c) })
                Line("Route apps through ${c.name}", "Choose apps and create a rule", Icons.Outlined.Widgets, { addRule(c) })
                if ("default" in controls) Line("Default connection", "Controlled by ${controls["default"]}", Icons.Outlined.Bolt)
                else if (c.id == p.internet) Line("Change default connection", icon = Icons.Outlined.Language, onClick = defaults)
                else if (available && (c.isVpn || c.text("exit").isNotEmpty()))
                    Line("Use as default", "For traffic without a matching rule", Icons.Outlined.Language, { select(c, false) })
            }
            if (c.isVpn && !c.canCarryInternet()) Caption("This VPN only covers some addresses. Choose them in Rules.")
            else if (c.isVpn && c.values("dns").isEmpty()) Caption("No DNS server for this VPN. Choose one in Network → DNS.")
        }
    }
    if (add) Sheet("Add to Network", { add = false }, titleAction = {
        HelpButton("Using multiple VPNs") {
            Text("Turn on the VPNs and Tailscale networks you want to use together. Your default connection stays the same.")
            Spacer(Modifier.height(8.dp))
            Text("Assign apps or destinations in Rules.")
        }
    }) {
        AddConnections(import, tail, newFolder)
    }
    folderAction?.let { action ->
        FolderManager(app, cfg, action, { folderAction = null }) { folder ->
            folderAction = null
            add = false
            manage = ""
            if (action == FolderAction.Create) {
                filters.reset()
                filters.folders.show(folder)
                revealFolder = folder
            }
        }
    }
    @Composable
    fun defaultsPanel() {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AutomationSummary(app, cfg, p)
            NetworkDefaults(app, cfg, live, defaults, switchVpn) { setting = it }
            if (!on && !first) MainButton("Start Luna Net", onClick = start)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val wide = canSplitPage(maxWidth)
        val compact = (if (wide) maxWidth / 2 else maxWidth) < 345.dp * LocalDensity.current.fontScale
        // Keep search and filters close in long lists, but give short windows the full height.
        val pinActions = !filters.searching && maxHeight >= 460.dp * LocalDensity.current.fontScale && !compact
        LaunchedEffect(revealFolder, folders, wide) {
            val name = revealFolder ?: return@LaunchedEffect
            if (name !in folders) return@LaunchedEffect
            // Wide layouts keep defaults outside the list. Each expanded folder
            // contributes one toolbar and a row for each member.
            val before = folders.takeWhile { it != name }
            val expanded = before.filter { filters.folders.expanded("group:$it") }.toSet()
            val headers = if (wide) 1 else 2
            val index = headers + before.size + expanded.size + connections.count { it.vpnGroup in expanded }
            val visible = list.layoutInfo.visibleItemsInfo
            val inset = if (pinActions) visible.firstOrNull { it.key == "vpn-actions" }?.size ?: 0 else 0
            if (index > headers && visible.none { it.key == "tools:group:$name" && it.offset >= inset }) {
                list.scrollToItem(index, -inset)
            }
            revealFolder = null
        }
        Row(Modifier.widthIn(max = pageWidth()).fillMaxSize()) {
            if (wide) Box(Modifier.weight(1f)) { Page { defaultsPanel() } }
            ScrollList(Modifier.weight(1f).fillMaxHeight(), state = list,
                contentPadding = PaddingValues(start = if (wide) 0.dp else 18.dp, end = 18.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!wide && !filters.searching) item("default-connection") { defaultsPanel() }
                if (connections.isEmpty() && folders.isEmpty()) {
                    item("add-first") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Section("No VPNs or Tailscale networks")
                            AddConnections(import, tail, newFolder)
                        }
                    }
                    return@ScrollList
                }
                val actions: @Composable () -> Unit = {
                    val showFilters = connections.size > 1 || filter != ServerFilter.ALL || filters.searching
                    if (filters.searching) {
                        VpnSearchField(query, focusSearch, focused = { focusSearch = false }, close = filters::closeSearch) {
                            filters.query = it
                            list.requestScrollToItem(0)
                        }
                    } else {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Section(if (on || connections.isEmpty() || hasOnDemand) "VPNs & Tailscale" else "Connect on start")
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (showFilters) CompactAction("Search VPNs", Icons.Outlined.Search) {
                                    filters.searching = true
                                    focusSearch = true
                                }
                                if (connections.isNotEmpty()) FolderMenu(compact = compact) { folderAction = it }
                                FilledTonalButton(onClick = { add = true }, contentPadding = PaddingValues(horizontal = 12.dp)) {
                                    Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Add")
                                }
                            }
                        }
                    }
                    if (showFilters) VpnFilterBar(filter) {
                        if (filters.filter != it) {
                            filters.filter = it
                            if (list.firstVisibleItemIndex > 0) list.requestScrollToItem(if (wide || filters.searching) 0 else 1)
                        }
                    }
                }
                if (pinActions) stickyHeader("vpn-actions") {
                    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)) { actions() }
                } else item("vpn-actions") { actions() }
                val filtered = filter != ServerFilter.ALL || filters.searching
                if (ordered.isEmpty() && filtered) item {
                    val empty = when {
                        query.isNotBlank() -> "No matches"
                        filter == ServerFilter.FAVORITES -> "No favorites yet. Tap a star to add one."
                        filter == ServerFilter.SELECTED -> "No connections selected in this profile."
                        filter == ServerFilter.RECENT -> "No recent connections."
                        filter == ServerFilter.TAILSCALE -> "No saved Tailscale networks."
                        else -> "No saved WireGuard VPNs."
                    }
                    Caption(empty)
                    TextButton(onClick = { filters.reset() }) { Text("Show all") }
                }
                val card: @Composable (Doc) -> Unit = { c ->
                    val selected = c.id in ids
                    val state = links.status(c.id)
                    val inUse = selected && on
                    val control = controls["link/${c.id}"]
                    val role = joinFields(cfg.connectionUse(live, c), control?.let { "Automation · $it" }.orEmpty())
                    val startsOnDemand = c.id != live.internet && live.savedIdleMinutes(c.id) > 0
                    val path = remember(c, cfg) { if (c.isChain) cfg.wirePathLabel(c.id).takeUnless { it == c.name } else null }
                    ConnectionCard(c, state, exits[c.id] ?: path, role, selected, on, c.id in hops, startsOnDemand, available && control == null, compact,
                        edit, favorite, toggle, options = { manage = c.id }) {
                        when {
                            inUse && state?.needsLogin() == true -> FilledTonalButton(onClick = { edit(c) }) { Text("Sign in") }
                            first && !on && c.isVpn -> FilledTonalButton(onClick = { select(c, true) }) {
                                Text(if (c.readyForQuickConnect) "Connect VPN" else "Review and connect")
                            }
                            on && "default" !in controls && switchVpn != null && c.isVpn && c.id != p.internet && !cfg.needsSwitchReview(p, c) ->
                                TextButton(onClick = { swap(c) }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                                    Text("Switch here")
                                }
                            "default" !in controls && c.id != p.internet && (c.isVpn || c.text("exit").isNotEmpty()) ->
                                TextButton(onClick = { select(c, false) }, enabled = available,
                                    contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Use as default") }
                            c.isTail && inUse && state?.isReady() == true -> TextButton(onClick = { edit(c) },
                                contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Devices & exit node") }
                        }
                    }
                }
                // Search and filters show matches immediately, even in closed folders.
                // A flat list also keeps Recent in time order across the whole library.
                if (filtered) items(ordered, key = { "vpn:" + it.id }) { card(it) }
                else vpnRows(ordered, filters.folders, false, ids, savedFolders = folders, tools = { name ->
                    FolderTools(cfg, name, add = { folderAction = FolderAction.AddTo(name) },
                        rename = { rename = name }, delete = { deleting = name })
                }, row = card)
            }
        }
    }
}

@Composable
private fun VpnSearchField(
    query: String, focusSearch: Boolean, focused: () -> Unit, close: () -> Unit, edit: (String) -> Unit,
) {
    val focus = remember { FocusRequester() }
    OutlinedTextField(query, edit, Modifier.fillMaxWidth().focusRequester(focus),
        label = { Text("Search by name, provider or location") }, singleLine = true,
        leadingIcon = { CompactAction("Close search", Icons.AutoMirrored.Outlined.ArrowBack, onClick = close) },
        trailingIcon = if (query.isEmpty()) null else ({
            CompactAction("Clear search", Icons.Outlined.Clear) {
                edit("")
                focus.requestFocus()
            }
        }),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
    if (focusSearch) LaunchedEffect(Unit) {
        focus.requestFocus()
        focused()
    }
}

@Composable
private fun ConnectionCard(
    c: Doc, state: Doc?, exit: String?, use: String, selected: Boolean, on: Boolean, hop: Boolean, onDemand: Boolean,
    available: Boolean, compact: Boolean, edit: (Doc) -> Unit, favorite: (Doc) -> Unit,
    toggle: (Doc, Boolean) -> Unit, options: () -> Unit, action: @Composable () -> Unit,
) {
    val inUse = selected && on
    val saved = c.optBoolean("favorite")
    val star: @Composable () -> Unit = {
        CompactAction(if (saved) "Remove ${c.name} from favorites" else "Add ${c.name} to favorites",
            if (saved) Icons.Outlined.Star else Icons.Outlined.StarOutline, active = saved) { favorite(c) }
    }
    val label = when {
        hop && !selected -> "Standalone use off"
        onDemand && !selected -> "Off · On demand when enabled"
        !selected -> "Off"
        onDemand && !on -> "On demand"
        onDemand -> joinFields("On demand", state?.linkState().orEmpty())
        !on -> "On at start"
        state?.needsLogin() == true -> "Sign in required"
        else -> state?.linkState() ?: "Connecting…"
    }
    Panel {
        val subtitle = when {
            !c.isTail -> c.infoLine()
            c.name.equals("Tailscale", ignoreCase = true) -> "Saved network"
            else -> "Tailscale"
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.weight(1f)) {
                Line(c.name, if (c.isTail) joinFields(subtitle, c.vpnGroup) else subtitle,
                    onClick = { edit(c) })
            }
            if (!compact) star()
            Switch(checked = selected, enabled = available, onCheckedChange = { toggle(c, it) },
                modifier = Modifier.semantics {
                    contentDescription = when {
                        hop -> "Use ${c.name} as a standalone VPN"
                        onDemand -> "Connect ${c.name} on demand"
                        on -> "Connection to ${c.name}"
                        else -> "Connect ${c.name} on start"
                    }
                })
        }
        if (!exit.isNullOrEmpty()) Caption(exit)
        val latency = if (c.isVpn) state?.optJSONObject("Quality")?.optLong("LatencyMs") else state?.optLong("Latency")
        val timing = latency?.takeIf { inUse && state?.sleeping != true && it > 0 }?.let { " · $it ms" }.orEmpty()
        val role = use.ifEmpty { if (selected) "No traffic assigned" else "" }
        val status: @Composable () -> Unit = {
            Text(listOf(label + timing, role).filter(String::isNotBlank).joinToString(" · "),
                style = MaterialTheme.typography.labelLarge,
                color = when {
                    !selected -> MaterialTheme.colorScheme.onSurfaceVariant
                    inUse && state != null && !state.sleeping && !state.isReady() && !state.isConnecting() ->
                        MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.primary
                })
        }
        if (compact) status()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically) {
                if (!compact) status()
                action()
            }
            if (compact) star()
            CompactAction("Options for ${c.name}", Icons.Outlined.MoreVert, onClick = options)
        }
        if (c.isVpn && !c.canCarryInternet()) Caption("Only covers some addresses")
        else if (c.isVpn && c.values("dns").isEmpty()) Caption("No DNS server in this file")
    }
}
