package com.lunanet.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal const val FIXED_SERVER_DETAIL = "This server stays fixed. Rules and backups can use other VPNs."

internal fun Doc.serverSelectionLabel(profile: Doc): String {
    if (profile.internet.isServerPool) {
        val choice = profile.selectionFor(profile.internet)
        val label = "Automatic · " + serverStrategies.getValue(choice.strategy)
        return if (choice.rotation.isEmpty()) label else "$label · Rotates per app"
    }
    if (connection(profile.internet)?.isVpn == true) return "Fixed server"
    val uses = profile.automaticRoutes(this, System.currentTimeMillis())
    return if (uses.isEmpty()) "Not in use" else "Automatic · " + uses.joinToString(" · ")
}

private fun Doc.automaticRoutes(cfg: Doc, now: Long) = buildList {
    if (internet.isServerPool) add("Default connection")
    if (text("fallback").isServerPool) add("Backup")
    if (text("dns").isServerPool) add("DNS")
    if (text("dnsFallback").isServerPool) add("DNS backup")
    val count = rows("rules").count { rule ->
        rule.optBoolean("enabled") && rule.optLong("expires") !in 1..now &&
            rule.rulePools(this@automaticRoutes, cfg.deviceTargets(rule).isNotEmpty()).isNotEmpty()
    }
    if (count > 0) add(if (count == 1) "1 rule" else "$count rules")
}

@Composable
internal fun ServerSelectionSheet(app: NetApplication, cfg: Doc, p: Doc, close: () -> Unit) {
    val links by app.links.collectAsStateWithLifecycle()
    val live = app.liveProfile(cfg, p)
    Sheet("Server selection", close, titleAction = {
        HelpButton("How server selection works") {
            Line("Fixed server", "Choose a server by name. Turning on another VPN makes it available to rules without changing your default.")
            Line("Automatic", "Turn on WireGuard servers from the same provider or folder. Choose that provider or folder for the default, a rule, DNS or a backup.")
            if (cfg.connections.any { it.isChain }) Line(WIRE_CHAINS, "A group can choose a chain as one VPN. Its individual servers are separate choices only when enabled.")
            Line("New connections", "Luna picks an eligible server within that provider or folder. Open connections stay on their server.")
            Line("Balancing and rotation", "Set a preference for the profile or customize a provider or folder. To change it for one rule, open Server selection in the rule editor.")
            Line("Rule settings", "A custom rule takes precedence over provider, folder and profile settings. It keeps its own turns and timers.")
            Line("Keeping a server", "The timer starts after a successful connection. A failure, network change or profile switch can end it early.")
        }
    }) {
        PageColumns(first = {
            DefaultServerChoice(app, cfg, p)
            val uses = remember(cfg, live) { live.automaticRoutes(cfg, System.currentTimeMillis()) }
            Section("Automatic selection")
            Caption(when {
                uses.isEmpty() -> "Set up balancing, reuse and rotation here. Choose a provider or folder as a route to use these settings."
                live.internet.isServerPool -> uses.joinToString(" · ")
                else -> "Applies to " + uses.joinToString(" · ") + " only"
            })
            AutomaticSettings(app, cfg, p)
        }, second = {
            ServerQualityList(cfg, live, links)
        })
    }
}

@Composable
private fun AutomaticSettings(app: NetApplication, cfg: Doc, p: Doc) {
    var profile by rememberMenuState(false, p.id)
    var pools by rememberMenuState(false, p.id)
    val overrides = remember(p) { p.poolSelections }
    Panel {
        Line("Profile settings", p.serverSelection.summary, onClick = { profile = true })
        HorizontalDivider()
        val detail = when (overrides.size) {
            0 -> "All use profile settings"
            1 -> overrides.entries.first().let { joinFields(poolTitle(it.key), it.value.summary) }
            else -> "${overrides.size} customized"
        }
        Line("Providers and folders", detail, onClick = { pools = true })
    }
    if (profile) SelectionEditor(app, cfg, p, null) { profile = false }
    if (pools) PoolSettings(app, cfg, p, overrides) { pools = false }
}

internal fun poolTitle(pool: String) =
    (if (pool.startsWith("group:")) "Folder · " else "Provider · ") + activityRouteLabel(pool)

@Composable
private fun PoolSettings(
    app: NetApplication, cfg: Doc, p: Doc, overrides: Map<String, ServerSelection>, close: () -> Unit,
) {
    val pools = remember(cfg, p) {
        val available = cfg.routes().keys.filter { it.isServerPool }
        (available + overrides.keys).distinct().sortedWith(compareBy(
            { it != p.internet }, { it !in overrides }, { poolTitle(it).lowercase() }))
    }
    var edit by rememberMenuState<String?>(null, p.id)
    var query by retain { mutableStateOf("") }
    val matches = remember(pools, query) { pools.filter { poolTitle(it).contains(query.trim(), true) } }
    val defaults = remember(p) { p.serverSelection.summary }
    SheetFrame("Providers and folders", close) {
        if (pools.size > 6) Box(Modifier.padding(horizontal = 18.dp)) {
            SearchField("Search providers and folders", query) { query = it }
        }
        key(query) {
            SheetList {
                if (matches.isEmpty()) item { Caption(if (pools.isEmpty()) "No VPN providers or folders" else "No matches") }
                items(matches, key = { it }) { pool ->
                    val state = overrides[pool]?.let { "Custom · ${it.summary}" } ?: "Profile · $defaults"
                    Line(poolTitle(pool), joinFields(if (p.internet == pool) "Default connection" else "", state),
                        onClick = { edit = pool })
                }
            }
        }
    }
    edit?.let { pool -> SelectionEditor(app, cfg, p, pool) { edit = null } }
}

internal fun Doc.selectedServerGroups(profile: Doc): Map<String, String> {
    val enabled = profile.activeIds.toSet()
    val counts = buildList {
        for (c in connections) if (c.isVpn && c.id in enabled) {
            if (c.vpnGroup.isNotEmpty()) add("group:${c.vpnGroup}")
            if (c.text("provider").isNotBlank()) add("provider:" + c.text("provider"))
        }
    }.groupingBy { it }.eachCount()
    return counts.mapValues { (route, n) -> joinFields(poolTitle(route), "$n selected") }
}

@Composable
private fun DefaultServerChoice(app: NetApplication, cfg: Doc, p: Doc) {
    val servers = remember(cfg) { cfg.connections.filter { it.isVpn }.associate { it.id to it.displayServer() } }
    if (servers.isEmpty()) {
        Caption("Import a WireGuard file in Network to choose a VPN server.")
        return
    }
    val groups = remember(cfg, p) { cfg.selectedServerGroups(p) }
    val fixed = p.internet in servers
    val automatic = p.internet.isServerPool
    val control = app.automationControls(p)["default"]
    Section(if (control == null) "Default connection" else "Saved default")
    if (control != null) Caption("$control controls the current default. Changes apply when it ends.")
    if (!fixed && !automatic) Caption(cfg.defaultDescription(p))
    var showServers by rememberMenuState(false, p.id)
    var showGroups by rememberMenuState(false, p.id)
    var review by rememberMenuState<String?>(null, p.id)
    Panel {
        Line("Fixed server", if (fixed) cfg.defaultDescription(p) else "Choose one VPN",
            leading = { RadioButton(fixed, null, Modifier.semantics { selected = fixed }) },
            onClick = { showServers = true })
        HorizontalDivider()
        Line("Automatic", when {
            automatic -> cfg.defaultDescription(p)
            groups.isEmpty() -> "Turn on a VPN with a provider or folder first."
            else -> "Let Luna choose from a provider or folder"
        }, leading = { RadioButton(automatic, null, Modifier.semantics { selected = automatic }, enabled = groups.isNotEmpty()) },
            onClick = if (groups.isEmpty()) null else ({ showGroups = true }))
    }
    if (fixed) Caption(FIXED_SERVER_DETAIL)
    if (showServers) RoutePickerSheet(cfg, "Choose a fixed server", p.internet, servers, profile = p, close = { showServers = false }) {
        showServers = false
        if (it != p.internet || it !in p.activeIds) review = it
    }
    if (showGroups) PickOptions("Choose a provider or folder", p.internet, groups,
        close = { showGroups = false }) { if (it != p.internet) review = it }
    review?.let { AccessSettings(app, cfg, p, initialRoute = it) { review = null } }
}
