package com.lunanet.app

import androidx.compose.foundation.layout.*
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
    val matches = remember(options, query) {
        val terms = query.vpnSearchTerms()
        if (terms.isEmpty()) options else options.filter { it.matchesVpnQuery(terms) }
    }
    SheetFrame("Switch VPN", close) {
        Column(Modifier.padding(horizontal = 18.dp)) {
            Caption(if (running) "Current default · ${previous.displayServer()}" else "Default on start · ${previous.displayServer()}")
            SearchField("Search VPNs", query) { query = it }
            if (matches.isEmpty()) Caption("No matches")
        }
        val scroll = key(query) { rememberLazyListState() }
        SheetList(scroll) {
            items(matches, key = { it.id }) { c ->
                val review = remember(c, profile) { cfg.needsSwitchReview(profile, c) }
                val detail = if (review) joinFields(c.infoLine(), "Review settings") else c.infoLine()
                Line(c.name, detail, if (c.optBoolean("favorite")) Icons.Outlined.Star else Icons.Outlined.VpnKey,
                    onClick = { choose(c, keep || required) }) {
                    Icon(if (review) Icons.Outlined.Tune else Icons.Outlined.SwapHoriz, null)
                }
                HorizontalDivider()
            }
        }
        HorizontalDivider()
        Column(Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
            if (required) Caption("${previous.name} stays on for your existing settings.")
            else KeepPreviousChoice(previous, running, keep) { keep = it }
        }
    }
}

internal data class ServerChoice(val server: Doc, val connect: Boolean, val keepPrevious: Boolean = true)

@Composable
internal fun KeepPrevious(cfg: Doc, previous: Doc, next: Doc, running: Boolean, keep: Boolean, set: (Boolean) -> Unit) {
    if (!cfg.canRelease(next, previous)) Caption("${previous.name} stays on for your existing settings.")
    else KeepPreviousChoice(previous, running, keep, set)
}

@Composable
private fun KeepPreviousChoice(previous: Doc, running: Boolean, keep: Boolean, set: (Boolean) -> Unit) {
    Toggle("Keep ${previous.name} on", when {
        !keep && running -> "${previous.name} will disconnect."
        !keep -> "${previous.name} won’t connect on start."
        running -> "Available for rules"
        else -> "Connect on start"
    }, keep, set)
}

@Composable
internal fun SwitchServer(cfg: Doc, p: Doc, running: Boolean, choice: ServerChoice, close: () -> Unit, confirm: (Boolean) -> Unit) {
    val dest = choice.server
    val previous = cfg.connection(p.internet)?.takeIf { it.id != dest.id && it.id in p.activeIds }
    var keep by remember { mutableStateOf(choice.keepPrevious) }
    val next = cfg.chooseServer(p.id, dest.id, keep).profiles.first { it.id == p.id }
    val warning = cfg.planWarning(next)
    Sheet("Use ${dest.name} as default?", close) {
        Caption("Apps use this connection when no rule matches.")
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
