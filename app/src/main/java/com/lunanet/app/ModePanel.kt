package com.lunanet.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

@Composable
private fun ModeSelector(
    current: NetMode, custom: Boolean, label: String, initiallyOpen: Boolean, blockOther: Boolean, cancel: (() -> Unit)?,
    customize: () -> Unit, select: (NetMode) -> Unit,
) {
    var expansion by retain(current, initiallyOpen) { mutableStateOf<Boolean?>(null) }
    val expanded = expansion ?: initiallyOpen
    BackHandler(expansion == true) { expansion = false }
    val accessory = {
        expansion = false
        if (cancel != null) cancel() else customize()
    }
    val button = if (cancel != null) "Cancel" else "Edit defaults"
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 270.dp * LocalDensity.current.fontScale
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 48.dp)
                .semantics { stateDescription = current.title + if (expanded) " · Expanded" else " · Collapsed" }
                .clickable(role = Role.Button) { expansion = !expanded }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowRow(Modifier.weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    maxItemsInEachRow = if (compact) 1 else 2, itemVerticalAlignment = Alignment.CenterVertically) {
                    Text(label, style = MaterialTheme.typography.titleSmall)
                    if (!expanded) Text(current.title, style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary)
                }
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, "Choose mode",
                    tint = MaterialTheme.colorScheme.primary)
            }
            if (compact) CompactAction(button, if (cancel != null) Icons.Outlined.Close else Icons.Outlined.Tune,
                onClick = accessory)
            else TextButton(onClick = accessory) { Text(button) }
        }
    }
    if (expanded) {
        HorizontalDivider()
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            for (mode in NetMode.entries) {
                if (mode == NetMode.CUSTOM && !custom) continue
                val selected = mode == current
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).selectable(selected, role = Role.RadioButton) {
                    expansion = false
                    select(mode)
                }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    RadioButton(selected, onClick = null)
                    Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                        Text(mode.title, style = MaterialTheme.typography.titleMedium)
                        Caption(when (mode) {
                            NetMode.FIREWALL -> "Filter traffic without a VPN"
                            NetMode.VPN -> "Route internet traffic through WireGuard"
                            NetMode.TAILSCALE -> if (blockOther) "Private devices only · Other traffic blocked"
                                else "Private devices · Internet without a VPN"
                            NetMode.BOTH -> "VPN for internet · Tailscale for private devices"
                            NetMode.CUSTOM -> "Use your saved routes and DNS settings"
                        })
                    }
                }
            }
        }
    }
}

@Composable
internal fun ModePanel(
    cfg: Doc, p: Doc, live: Boolean, overridden: Boolean, busy: Boolean, draft: ModeChoice?, change: (ModeChoice?) -> Unit,
    import: () -> Unit, addTail: () -> Unit, edit: (Doc) -> Unit, customize: () -> Unit,
    apply: (ModeChoice) -> Unit, connections: () -> Unit, switchVpn: (() -> Unit)?,
    status: @Composable (String, ImageVector, Boolean, () -> Unit) -> Unit,
    session: @Composable ColumnScope.() -> Unit,
) {
    val current = cfg.homeChoice(p)
    val choice = (draft ?: current).let { pick ->
        if (p.optBoolean("noDirect")) pick.copy(blockOther = true) else pick
    }
    val mode = choice.mode
    val pending = choice != current || p.awaitingMode()
    val showCustom = p.has("customPlan") || current.mode == NetMode.CUSTOM
    val selectedVpn = cfg.connection(choice.vpnId)?.takeIf { it.isVpn }
    val networks = cfg.connections.filter { it.isTail && it.id in choice.tails }
    val missingVpn = mode.vpn && selectedVpn == null
    val missingTails = mode.tailscale && (networks.isEmpty() || networks.size != choice.tails.size)
    val restricted = mode == NetMode.FIREWALL && p.optBoolean("noDirect")
    var picker by retain(p.id, cfg.connections.size) { mutableStateOf<NetMode?>(null) }
    var help by retain(p.id, cfg.connections.size) { mutableStateOf(false) }
    val hasVpn = cfg.connections.any { it.isVpn }
    val hasTails = cfg.connections.any { it.isTail }
    val action = when {
        missingVpn -> if (hasVpn) "Choose VPN server" else "Import VPN file"
        missingTails -> if (hasTails) "Choose Tailscale network" else "Add Tailscale"
        restricted -> "Review traffic outside the VPN"
        live && mode == current.mode -> "Apply changes"
        live -> "Switch to ${mode.title}"
        mode == NetMode.VPN -> "Connect VPN"
        mode == NetMode.FIREWALL -> "Start firewall"
        mode == NetMode.TAILSCALE -> "Connect Tailscale"
        mode == NetMode.BOTH -> "Connect VPN + Tailscale"
        else -> "Start Luna Net"
    }
    val actionIcon = when {
        missingVpn -> if (hasVpn) Icons.Outlined.VpnKey else Icons.Outlined.FileOpen
        missingTails -> Icons.Outlined.Hub
        restricted -> Icons.Outlined.Tune
        else -> Icons.Outlined.PowerSettingsNew
    }
    val perform: () -> Unit = {
        when {
            missingVpn -> if (hasVpn) picker = NetMode.VPN else import()
            missingTails -> if (hasTails) picker = NetMode.TAILSCALE else addTail()
            restricted -> customize()
            else -> apply(choice)
        }
    }
    val plan = if (mode == NetMode.CUSTOM) cfg.planFor(p, choice) else null
    val showServer = mode.vpn && (!missingVpn || mode == NetMode.BOTH)
    val quickSwitch = switchVpn?.takeUnless { pending || busy }
    PageColumns(first = { status(action, actionIcon, !busy, perform) }, second = {
        Panel {
            key(p.id) {
                val label = when {
                    pending && live -> "Mode preview"
                    overridden -> "Saved mode"
                    else -> "Mode"
                }
                ModeSelector(mode, showCustom, label, !live && p.awaitingMode() && draft == null, choice.blockOther,
                    if (draft != null && choice != current) ({ change(null) }) else null, customize) { next ->
                    change(if (next == current.mode && next != mode) null else choice.copy(mode = next))
                }
            }
            if (showServer || mode.tailscale || plan != null) HorizontalDivider()
            if (showServer) {
                val detail = selectedVpn?.let { cfg.wireServerLabel(it) } ?: if (hasVpn) "Choose a saved VPN" else "Import a WireGuard file"
                if (quickSwitch == null) {
                    Line("Default VPN", detail, Icons.Outlined.VpnKey, { if (hasVpn) picker = NetMode.VPN else import() })
                } else BoxWithConstraints(Modifier.fillMaxWidth()) {
                    if (maxWidth < 260.dp * LocalDensity.current.fontScale) {
                        Line("Switch VPN", detail, Icons.Outlined.VpnKey, quickSwitch)
                    } else {
                        Line("Default VPN", detail, Icons.Outlined.VpnKey, quickSwitch) { SwitchVpnButton(quickSwitch) }
                    }
                }
            }
            if (mode == NetMode.BOTH) HorizontalDivider()
            if (mode.tailscale) {
                val title = when {
                    mode == NetMode.BOTH -> "Tailscale for private devices"
                    networks.size > 1 -> "Tailscale networks"
                    else -> "Tailscale network"
                }
                if (!missingTails || mode == NetMode.BOTH) {
                    Line(title, networks.joinToString { it.name }.ifEmpty {
                        if (hasTails) "Choose a network" else "Add Tailscale account"
                    }, Icons.Outlined.Hub, { if (hasTails) picker = NetMode.TAILSCALE else addTail() })
                }
                if (mode == NetMode.TAILSCALE) {
                    if (!missingTails) HorizontalDivider()
                    if (p.optBoolean("noDirect")) Line("Other internet traffic", "Blocked by Extra protection", Icons.Outlined.Block)
                    else Pick("Other internet traffic", if (choice.blockOther) "block" else "direct",
                        mapOf("direct" to "Wi-Fi or mobile data outside Tailscale", "block" to "Block unless a rule allows it")) {
                        change(choice.copy(blockOther = it == "block"))
                    }
                }
            }
            if (plan != null) {
                val selection = when {
                    plan.internet.isServerPool -> "Automatic"
                    cfg.connection(plan.internet)?.isVpn == true -> "Fixed server"
                    else -> ""
                }
                DefaultConnectionLine(joinFields(cfg.defaultDescription(plan), selection), if (pending) null else customize, quickSwitch)
                val others = plan.activeIds.filter { it != plan.internet }
                if (others.isNotEmpty()) {
                    HorizontalDivider()
                    val label = if (plan.internet.isServerPool) "Enabled VPNs and Tailscale networks" else "Other VPNs and Tailscale networks"
                    Line(label, others.joinToString { cfg.routeName(it) }, Icons.Outlined.Hub,
                        if (pending) null else connections)
                }
                if (pending) Line("Website lookups (DNS)", cfg.dnsDescription(plan))
            }
        }
        when {
            mode == NetMode.FIREWALL && !restricted && (!live || mode != current.mode) -> {
                Caption("Use your regular internet without a VPN.")
                if (localNetworkPromptDue()) Caption("For local devices, allow Nearby devices when asked.")
            }
            mode == NetMode.TAILSCALE && missingTails ->
                Caption("Connect to your private devices.")
        }
        if (restricted) RuleWarning("Traffic outside the VPN is blocked. Use a VPN or change Extra protection.")
        if (!live && mode.tailscale && networks.size == 1) {
            val network = networks.single()
            TextButton(onClick = { edit(network) }) { Text("Tailscale settings") }
        }
        if (live && pending && !(mode == NetMode.BOTH && (missingVpn || missingTails)))
            MainButton(action, !busy, onClick = perform)
        if (missingVpn && !hasVpn) Panel {
            Line("Where do I get a VPN file?", "WireGuard files (.conf) or ZIP", Icons.AutoMirrored.Outlined.HelpOutline, { help = true })
        }
    }, belowFirst = session)
    if (help) ImportHelp({ help = false }, import)
    picker?.let { kind ->
        ModeConnections(cfg, p, choice, kind, { picker = null }, { updated -> picker = null; change(updated) }) {
            if (kind == NetMode.VPN) import() else addTail()
        }
    }
}

internal fun Doc.displayServer() = listOf(text("provider"), name).distinct().filter { it.isNotBlank() }.joinToString(" · ")

@Composable
private fun ModeConnections(cfg: Doc, p: Doc, choice: ModeChoice, kind: NetMode, close: () -> Unit,
    select: (ModeChoice) -> Unit, add: () -> Unit) {
    val vpn = kind == NetMode.VPN
    var query by remember { mutableStateOf("") }
    val folders = remember { VpnFolders() }
    var selected by remember { mutableStateOf(choice.tails) }
    val exits = LocalExitLabels.current
    val matches = remember(query, cfg, kind, exits) {
        val terms = query.vpnSearchTerms()
        cfg.connections.filter { c ->
            (if (vpn) c.isVpn else c.isTail) && c.matchesVpnQuery(terms, exits[c.id])
        }.sortedWith(compareByDescending<Doc> { it.optBoolean("favorite") }.thenByDescending { it.optLong("recent") }.thenBy { it.name })
    }
    SheetFrame(if (vpn) "Default VPN" else "Tailscale networks", close) {
        Column(Modifier.padding(horizontal = 18.dp)) {
            if (vpn) Caption("Apps use this VPN when no rule matches.")
            if (vpn || cfg.connections.count { it.isTail } > 8) {
                SearchField("Search by name, provider or location", query) { query = it }
            }
            if (matches.isEmpty()) Caption("No matches")
        }
        SheetList {
            vpnRows(matches, folders, query.isNotBlank(), if (vpn) setOf(choice.vpnId) else selected.toSet()) { c ->
                val detail = if (vpn && !c.readyForQuickConnect) c.infoLine() + " · Check network or DNS settings" else c.infoLine()
                Line(c.name, joinFields(detail, cfg.wirePathLabel(c.id)), if (c.optBoolean("favorite")) Icons.Outlined.Star else null, {
                    if (vpn) select(choice.copy(vpnId = c.id))
                    else selected = if (c.id in selected) selected - c.id else selected + c.id
                }) {
                    if (vpn) RadioButton(choice.vpnId == c.id, null)
                    else Checkbox(c.id in selected, null)
                }
            }
        }
        HorizontalDivider()
        Column(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
            if (!vpn) MainButton("Use selected networks", selected.isNotEmpty()) { select(choice.copy(tails = selected)) }
            TextButton(onClick = add) { Text(if (vpn) "Import VPN file" else "Add Tailscale account") }
        }
    }
}

@Composable
internal fun ModeReview(request: ModeRequest, close: () -> Unit, apply: () -> Unit) = with(request) {
    DialogBack(close)
    AlertDialog(onDismissRequest = close,
        title = { Text(if (direct) "Use regular internet?" else if (live) "Switch to ${choice.mode.title}?" else "Check before connecting") },
        text = {
            ScrollList(contentPadding = PaddingValues(end = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (direct) item {
                    Text(if (choice.mode == NetMode.TAILSCALE) "Private devices use Tailscale. Other traffic goes outside the VPN."
                        else "Apps use Wi-Fi or mobile data outside a VPN. The firewall stays on.")
                    if (!live) Caption("Android requires VPN permission for filtering.")
                }
                if (warning != null) item { Text(warning, color = MaterialTheme.colorScheme.error) }
                items(effects) { Text(it) }
                item { Caption(config.lookupExplanation(next)) }
            }
        },
        confirmButton = { Button(onClick = apply) {
            Text(when {
                live -> "Switch mode"
                choice.mode == NetMode.FIREWALL -> "Start firewall"
                warning != null -> "Start anyway"
                else -> "Connect"
            })
        } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
