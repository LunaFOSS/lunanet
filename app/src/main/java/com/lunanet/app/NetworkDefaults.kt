package com.lunanet.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForwardIos
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal enum class NetworkSetting { DEFAULT, DNS, DNS_PROTECTION, BACKUP, SELECTION, CHAINS, PRIVATE_DEVICES, DEVICES, PROTECTION }

@Composable
internal fun NetworkDefaults(
    app: NetApplication, cfg: Doc, p: Doc, defaults: () -> Unit, switchVpn: (() -> Unit)?,
    open: (NetworkSetting) -> Unit,
) {
    Panel {
        val connection = when {
            p.internet == "block" && !p.awaitingMode() -> cfg.accessDescription(p)
            p.internet == "direct" && !p.optBoolean("noDirect") -> "Regular internet · no VPN"
            else -> cfg.defaultDescription(p, includeFailure = false)
        }
        val exit = LocalExitLabels.current[p.internet]
        DefaultConnectionLine(if (exit == null) connection else "$connection · $exit", defaults, switchVpn)
        val selection = remember(cfg, p) { cfg.serverSelectionLabel(p) }
        NetworkRow("Server selection", selection, icon = Icons.Outlined.Speed) { open(NetworkSetting.SELECTION) }
        if (remember(cfg) { cfg.connections.count { it.isVpn } >= 2 }) {
            val chains = cfg.connections.filter { it.isChain }
            val label = when (chains.size) {
                0 -> "Use two or more VPNs in order"
                1 -> cfg.wireServerLabel(chains.single())
                else -> "${chains.size} paths"
            }
            NetworkRow(WIRE_CHAINS, label, icon = Icons.Outlined.Route) { open(NetworkSetting.CHAINS) }
        }
        HorizontalDivider()
        val backup = cfg.defaultFailure(p)
        val dns = cfg.ruleDnsDescription(p)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val measurer = rememberTextMeasurer()
            // Each column needs half the gutter, the chevron and its inset.
            val valueWidth = maxWidth / 2 - 8.dp - 13.dp - 8.dp
            val limits = Constraints(maxWidth = with(LocalDensity.current) { valueWidth.roundToPx().coerceAtLeast(0) })
            val style = MaterialTheme.typography.bodyMedium
            fun fits(value: String) = !measurer.measure(value, style, maxLines = 2, constraints = limits).hasVisualOverflow
            if (p.internet != "block" && maxWidth >= 290.dp * LocalDensity.current.fontScale && fits(backup) && fits(dns)) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    NetworkRow("If it fails", backup, Modifier.weight(1f), stacked = true) { open(NetworkSetting.BACKUP) }
                    NetworkRow("DNS", dns, Modifier.weight(1f), stacked = true) { open(NetworkSetting.DNS) }
                }
            } else Column {
                if (p.internet != "block") NetworkRow("If it fails", backup) { open(NetworkSetting.BACKUP) }
                NetworkRow("DNS", dns) { open(NetworkSetting.DNS) }
            }
        }
        NetworkRow("Extra protection", p.protectionSummary(), icon = Icons.Outlined.Shield) { open(NetworkSetting.PROTECTION) }
    }
    Panel {
        val count = cfg.optJSONArray("devices")?.length() ?: 0
        NetworkRow("Saved devices", if (count == 0) "Addresses, paths and services" else "$count saved", icon = Icons.Outlined.Devices) {
            open(NetworkSetting.DEVICES)
        }
        if (cfg.hasTailRule(p)) {
            TailRuleRow(app, cfg, p) { open(NetworkSetting.PRIVATE_DEVICES) }
        }
    }
}

@Composable
internal fun NetworkRow(
    label: String, value: String, modifier: Modifier = Modifier, icon: ImageVector? = null,
    stacked: Boolean = false, open: () -> Unit,
) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = open)
        .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween,
            maxItemsInEachRow = if (stacked) 1 else Int.MAX_VALUE, itemVerticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.padding(end = 8.dp), style = MaterialTheme.typography.titleSmall)
            if (value.isNotEmpty()) Caption(value)
        }
        Icon(Icons.AutoMirrored.Outlined.ArrowForwardIos, null, Modifier.size(13.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun NetworkSettingSheet(setting: NetworkSetting, app: NetApplication, cfg: Doc, p: Doc, close: () -> Unit) {
    when (setting) {
        NetworkSetting.DEFAULT -> AccessSettings(app, cfg, p, close = close)
        NetworkSetting.DNS -> DnsSettings(app, cfg, p, close)
        NetworkSetting.DNS_PROTECTION -> DnsProtectionSettings(app, p, close)
        NetworkSetting.CHAINS -> WireChains(app, cfg, p, close)
        NetworkSetting.SELECTION -> ServerSelectionSheet(app, cfg, p, close)
        NetworkSetting.DEVICES -> SavedDevices(app, cfg, p, close)
        NetworkSetting.BACKUP -> {
            // Review the selected backup with the same safeguards and activation options as the default.
            var choice by remember(p.id, p.internet) { mutableStateOf<String?>(null) }
            if (choice == null) {
                RoutePickerSheet(cfg, "If the default connection fails", p.text("fallback"),
                    cfg.failureChoices() - p.internet, profile = p, close = close) { choice = it }
            } else {
                AccessSettings(app, cfg, p, initialBackup = choice, close = close)
            }
        }
        NetworkSetting.PRIVATE_DEVICES -> TailRuleSheet(app, cfg, p, close)
        NetworkSetting.PROTECTION -> {
            var draft by remember(p.id) { mutableStateOf(p) }
            Sheet("Extra protection", close) {
                Panel { ProtectionOptions(draft) { draft = it } }
                val protection = draft
                SavePolicy(app, p, close) { current -> current.withProtection(protection) }
            }
        }
    }
}

private fun Doc.protectionSummary() = when {
    optBoolean("noDirect") && optBoolean("requireOwner") -> "Traffic outside the VPN and unidentified apps blocked"
    optBoolean("noDirect") -> "Traffic outside the VPN blocked"
    optBoolean("requireOwner") -> "Unidentified apps blocked"
    else -> "Off"
}

private fun Doc.withProtection(draft: Doc) = change(
    "noDirect" to draft.optBoolean("noDirect"), "requireOwner" to draft.optBoolean("requireOwner"),
)

@Composable
internal fun CustomModeNotice(cfg: Doc, current: Doc, proposed: Doc) {
    if (!proposed.awaitingMode() && cfg.modeOf(proposed) == NetMode.CUSTOM &&
        (current.awaitingMode() || cfg.modeOf(current) != NetMode.CUSTOM)) {
        Caption("Saving switches Home to Custom mode.")
    }
}

@Composable
private fun ProtectionOptions(draft: Doc, update: (Doc) -> Unit) {
    val direct = when {
        draft.internet.directRoute -> "Includes your default connection, local devices, DNS and backups."
        draft.text("fallback").directRoute -> "Includes your backup connection, local devices and DNS."
        else -> "Includes local devices, DNS and backups. Overrides rules that skip the VPN."
    }
    Toggle("Block traffic outside the VPN", direct, draft.optBoolean("noDirect")) { update(draft.change("noDirect" to it)) }
    Toggle("Block unidentified apps", "May also block DNS lookups.",
        draft.optBoolean("requireOwner")) { update(draft.change("requireOwner" to it)) }
}

@Composable
internal fun AccessSettings(
    app: NetApplication, cfg: Doc, p: Doc, initialBackup: String? = null, initialRoute: String? = null, close: () -> Unit,
) {
    var draft by remember {
        mutableStateOf(when {
            initialRoute != null -> p.withDefault(initialRoute)
            initialBackup != null -> p.change("fallback" to initialBackup)
            else -> p
        })
    }
    var add by remember { mutableStateOf(emptyMap<String, Int>()) }
    val route = draft.text("route")
    val fallback = draft.text("fallback")
    val routeChanged = route != p.text("route")
    val activate = routeChanged && cfg.connections.any { it.id == route } && route !in p.activeIds
    val previous = cfg.connection(p.internet)?.takeIf { routeChanged && it.id in p.activeIds }
    var keep by remember(route) { mutableStateOf(previous?.conflictsWithWireRoute(cfg.connection(route)) != true) }
    val phase by app.phase.collectAsStateWithLifecycle()
    Sheet("Internet access", close) {
        val control = app.automationControls(p)["default"]
        if (control == null) Caption(when {
            route.isServerPool -> "Luna automatically chooses a server for traffic without its own route."
            cfg.connection(route)?.isVpn == true -> FIXED_SERVER_DETAIL
            else -> "Apps use the default connection when no rule matches."
        })
        else Line("Default set by $control", "You’re editing the saved default for ${p.name}. It takes effect when the automation ends.", Icons.Outlined.Bolt)
        Panel {
            RoutePick(cfg, "Default connection", route, cfg.accessChoices(), profile = p) {
                draft = draft.withDefault(it)
            }
            if (route != "block") RoutePick(cfg, "If that fails", fallback, cfg.failureChoices() - route, profile = p) {
                draft = draft.change("fallback" to it)
            }
        }
        if (route == "block") Caption(if (draft.optBoolean("tailRoutes"))
            "Only Tailscale routes and rule exceptions can connect."
            else "Only apps allowed by a rule can connect.")
        if (activate) Caption("Saving turns on ${cfg.routeName(route)} for this profile.")
        if (previous != null) KeepPrevious(cfg, previous, draft, phase != Phase.OFF, keep) { keep = it }
        if (route != "block" && routeChanged) {
            val preview = if (activate) draft.toggleLink(route, true) else draft
            Line("Website lookups (DNS)", cfg.ruleDnsDescription(preview), Icons.Outlined.Dns)
        }
        if (route != "block" && fallback == "direct" && !draft.optBoolean("noDirect"))
            RuleWarning("Apps can go online without a VPN if this fails.")
        if (cfg.tailBackupName(route, fallback) != null && !draft.optBoolean("noDirect")) {
            TailBackupAdvice(cfg, draft, fallback)
        } else {
            RouteAdvice(cfg, draft, route)
            if (fallback != "direct" || draft.optBoolean("noDirect")) RouteAdvice(cfg, draft, fallback)
        }
        InactiveConnections(cfg, draft, if (activate) listOf(fallback) else listOf(route, fallback), add) { add = it }
        if (cfg.hasTailRule(draft)) {
            Panel {
                Toggle(TAIL_RULE_TITLE, TAIL_RULE_DETAIL, draft.optBoolean("tailRoutes")) {
                    draft = draft.change("tailRoutes" to it)
                }
            }
        }
        Disclosure("Extra protection", draft.protectionSummary(),
            initiallyOpen = draft.optBoolean("noDirect") || draft.optBoolean("requireOwner")) {
            ProtectionOptions(draft) { draft = it }
        }
        val submitted = draft
        val requested = if (activate) add + (route to 0) else add
        val keepPrevious = keep
        val applyChanges: (Doc) -> Doc = { cur ->
            val next = cur.change("route" to route, "fallback" to fallback,
                "explicitRoute" to submitted.optBoolean("explicitRoute"), "tailRoutes" to submitted.optBoolean("tailRoutes"))
                .withProtection(submitted)
            val enabled = next.connectChosen(requested, listOf(route, fallback))
            if (!keepPrevious && previous != null && cfg.canRelease(enabled, previous)) enabled.toggleLink(previous.id, false)
            else enabled
        }
        CustomModeNotice(cfg, p, applyChanges(p))
        SavePolicy(app, p, close, edit = applyChanges)
    }
}
