package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

internal fun Doc.hasVpnAlternatives(profile: Doc): Boolean =
    profile.internet in profile.activeIds && connection(profile.internet)?.isVpn == true &&
        connections.any { it.isVpn && it.id != profile.internet }

// A swap only changes the default and the two participating VPNs. Reuse chooseServer
// so rules, DNS, backups, list downloads and other selected connections stay intact.
internal fun Doc.needsSwitchReview(profile: Doc, target: Doc): Boolean {
    if (!target.readyForQuickConnect || target.id == profile.text("fallback")) return true
    val next = profile.toggleLink(target.id, true).withDefault(target.id)
    return planWarning(next) != null
}

@Composable
internal fun SwitchVpnButton(open: () -> Unit) {
    TextButton(onClick = open, contentPadding = PaddingValues(horizontal = 8.dp)) {
        Text("Switch VPN")
    }
}

@Composable
internal fun DefaultConnectionLine(detail: String, edit: (() -> Unit)?, switchVpn: (() -> Unit)?) {
    val settings: @Composable () -> Unit = {
        Line("Default connection", detail, Icons.Outlined.Language, edit)
    }
    if (switchVpn == null) {
        settings()
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 285.dp * LocalDensity.current.fontScale) {
            Column(horizontalAlignment = Alignment.End) {
                settings()
                SwitchVpnButton(switchVpn)
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { settings() }
                SwitchVpnButton(switchVpn)
            }
        }
    }
}

@Composable
internal fun VpnSwitchPicker(
    cfg: Doc, profile: Doc, running: Boolean, close: () -> Unit, choose: (Doc, Boolean) -> Unit,
) {
    val previous = cfg.connection(profile.internet) ?: return
    val required = remember(cfg, profile, previous) { profile.refersTo(previous) || cfg.hasDeviceOn(previous.id) }
    var keep by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val options = remember(cfg, previous) {
        cfg.connections.filter { it.isVpn && it.id != previous.id }
            .sortedWith(compareByDescending<Doc> { it.optBoolean("favorite") }
                .thenByDescending { it.optLong("recent") }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }
    val active = remember(profile) { profile.activeIds.toSet() }
    val filters = remember(options, active) {
        listOf(ServerFilter.ALL, ServerFilter.SELECTED, ServerFilter.FAVORITES, ServerFilter.RECENT)
            .filter { filter -> options.any { filter.includes(it, active) } }
    }
    var filter by remember(filters, options.size) { mutableStateOf(ServerFilter.ALL) }
    val matches = remember(options, query, active, filter) {
        val terms = query.vpnSearchTerms()
        val found = options.filter { filter.includes(it, active) && it.matchesVpnQuery(terms) }
        if (filter == ServerFilter.RECENT) found.sortedByDescending { it.optLong("recent") } else found
    }
    val keepChoice: @Composable () -> Unit = {
        if (required) PreviousNeeded(profile, previous)
        else KeepPreviousChoice(cfg, profile, previous, running, keep) { keep = it }
    }
    val filterChoice: @Composable () -> Unit = {
        if (options.size > 6 && filters.size > 1) VpnFilterBar(filter, filters) { filter = it }
    }
    SheetFrame("Switch VPN", close) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = canSplitPage(maxWidth)
            val short = maxHeight < 380.dp * LocalDensity.current.fontScale
            val label = if (running) "Current default" else "Default on start"
            val current = "$label · ${cfg.wireServerLabel(previous)}"
            val scroll = key(query, filter) { rememberLazyListState() }
            Row {
                if (wide) Box(Modifier.weight(1f)) {
                    Page {
                        Caption(current)
                        SearchField("Search VPNs", query) { query = it }
                        filterChoice()
                        keepChoice()
                    }
                }
                Column(Modifier.weight(1f)) {
                    if (!wide) Column(Modifier.padding(horizontal = 18.dp)) {
                        if (!short) Caption(current)
                        SearchField("Search VPNs", query) { query = it }
                        if (!short) filterChoice()
                    }
                    SheetList(scroll) {
                        if (!wide && short) item {
                            filterChoice()
                            keepChoice()
                            HorizontalDivider()
                        }
                        switchOptions(cfg, profile, matches) { choose(it, keep || required) }
                    }
                    if (!wide && !short) {
                        HorizontalDivider()
                        Box(Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) { keepChoice() }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.switchOptions(cfg: Doc, profile: Doc, matches: List<Doc>, choose: (Doc) -> Unit) {
    if (matches.isEmpty()) item { Line("No matches") }
    items(matches, key = { it.id }) { c ->
        val review = remember(cfg, c, profile) { cfg.needsSwitchReview(profile, c) }
        val detail = if (review) joinFields(c.infoLine(), "Review settings") else c.infoLine()
        Line(c.name, joinFields(detail, cfg.wirePathLabel(c.id)), if (c.optBoolean("favorite")) Icons.Outlined.Star else Icons.Outlined.VpnKey,
            onClick = { choose(c) }) {
            Icon(if (review) Icons.Outlined.Tune else Icons.Outlined.SwapHoriz, null)
        }
        HorizontalDivider()
    }
}

internal data class ServerChoice(val server: Doc, val connect: Boolean, val keepPrevious: Boolean = true)

@Composable
internal fun KeepPrevious(cfg: Doc, previous: Doc, next: Doc, running: Boolean, keep: Boolean, set: (Boolean) -> Unit) {
    val conflict = previous.conflictsWithWireRoute(cfg.connection(next.internet))
    when {
        conflict && !cfg.canRelease(next, previous) -> RuleWarning("${previous.name} can’t run alongside this VPN. Change the settings that still need it or turn it off in Network before switching.")
        conflict -> Caption("Switching turns off ${previous.name}. These routes use the same WireGuard server through different paths.")
        !cfg.canRelease(next, previous) -> PreviousNeeded(next, previous)
        else -> KeepPreviousChoice(cfg, next, previous, running, keep, set)
    }
}

@Composable
private fun PreviousNeeded(profile: Doc, previous: Doc) {
    if (profile.savedIdleMinutes(previous.id) > 0) Caption("${previous.name} returns to on demand for your existing settings.")
    else Caption("${previous.name} stays on for your existing settings.")
}

@Composable
private fun KeepPreviousChoice(cfg: Doc, profile: Doc, previous: Doc, running: Boolean, keep: Boolean, set: (Boolean) -> Unit) {
    Toggle("Keep ${previous.name} on", when {
        !keep && cfg.isWireHop(previous.id) -> "Chains can still use this VPN when needed."
        !keep && running -> "${previous.name} will disconnect."
        !keep -> "${previous.name} won’t connect on start."
        profile.savedIdleMinutes(previous.id) > 0 -> "Connect on demand"
        running -> "Available for rules"
        else -> "Connect on start"
    }, keep, set)
}

@Composable
internal fun SwitchServer(cfg: Doc, p: Doc, running: Boolean, choice: ServerChoice, close: () -> Unit, confirm: (Boolean) -> Unit) {
    val dest = choice.server
    val previous = cfg.connection(p.internet)?.takeIf { it.id != dest.id && it.id in p.activeIds }
    var keep by remember { mutableStateOf(choice.keepPrevious && !dest.conflictsWithWireRoute(previous)) }
    val next = cfg.chooseServer(p.id, dest.id, keep).profiles.first { it.id == p.id }
    val warning = cfg.planWarning(next)
    Sheet("Use ${dest.name} as default?", close) {
        Caption(if (dest.isVpn) FIXED_SERVER_DETAIL else "Apps use this connection when no rule matches.")
        Panel {
            if (!p.awaitingMode()) Line("Current default", cfg.defaultDescription(p), Icons.Outlined.Language)
            val exit = LocalExitLabels.current[dest.id]
            val label = cfg.defaultDescription(next)
            Line("New default", if (exit == null) label else "$label · $exit",
                if (dest.isTail) Icons.Outlined.Hub else Icons.Outlined.VpnKey)
            Line("Website lookups (DNS)", cfg.ruleDnsDescription(next), Icons.Outlined.Dns)
            Line("If it fails", cfg.defaultFailure(next), Icons.Outlined.Shield)
        }
        if (previous != null) KeepPrevious(cfg, previous, next, running, keep) { keep = it }
        CustomModeNotice(cfg, p, next)
        if (warning != null) Text(warning, color = MaterialTheme.colorScheme.error)
        MainButton(if (running) "Set as default" else if (!choice.connect) "Save for next start" else if (warning != null) "Connect anyway" else "Connect") { confirm(keep) }
    }
}
