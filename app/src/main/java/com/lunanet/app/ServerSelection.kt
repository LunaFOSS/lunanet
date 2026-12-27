package com.lunanet.app

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val serverStrategies = linkedMapOf(
    "balanced" to "Balanced", "latency" to "Fast connections",
    "speed" to "High transfer speeds", "reliability" to "Reliable connections",
)

internal val serverScopes = linkedMapOf(
    "" to "Per connection", "app" to "Per app",
    "destination" to "Per destination", "appDestination" to "Per app and destination",
)

private val intervals = linkedMapOf(
    "5" to "5 minutes", "15" to "15 minutes", "30" to "30 minutes", "60" to "1 hour",
    "240" to "4 hours", "1440" to "1 day", "" to "Custom",
)

internal data class ServerSelection(val strategy: String = "balanced", val stick: String = "", val minutes: Int = 30) {
    val summary get() = joinFields(serverStrategies.getValue(strategy), serverScopes.getValue(stick),
        if (stick.isEmpty()) "" else timeoutLabel(minutes * 60))

    fun applyTo(profile: Doc): Doc {
        val settings = if (this == ServerSelection()) null else doc("strategy" to strategy, "stick" to stick, "minutes" to minutes)
        return profile.change("serverSelection" to settings)
    }
}

internal val Doc.serverSelection: ServerSelection get() {
    val settings = optJSONObject("serverSelection") ?: return ServerSelection()
    return ServerSelection(settings.text("strategy", "balanced"), settings.text("stick"), settings.optInt("minutes", 30))
}

internal fun Doc.checkServerSelection() {
    if (!has("serverSelection")) return
    val settings = requireNotNull(optJSONObject("serverSelection"))
    for (key in settings.keys()) {
        val value = settings.get(key)
        require(when (key) {
            "strategy" -> value is String && value in serverStrategies
            "stick" -> value is String && value in serverScopes
            "minutes" -> value is Int && value in 1..1440
            else -> false
        })
    }
}

internal const val FIXED_SERVER_DETAIL = "This server stays fixed. Rules and backups can use other VPNs."

internal fun Doc.serverSelectionLabel(profile: Doc): String? {
    if (profile.internet.isServerPool) return "Automatic · " + serverStrategies.getValue(profile.serverSelection.strategy)
    val multiple = connections.count { it.isVpn } > 1
    if (connection(profile.internet)?.isVpn == true) {
        return if (multiple || profile.automaticRoutes(System.currentTimeMillis()).isNotEmpty()) "Fixed server" else null
    }
    val uses = profile.automaticRoutes(System.currentTimeMillis())
    return when {
        uses.isNotEmpty() -> "Automatic · " + uses.joinToString(" · ")
        multiple -> "Not in use"
        else -> null
    }
}

private fun Doc.automaticRoutes(now: Long) = buildList {
    if (internet.isServerPool) add("Default connection")
    if (text("fallback").isServerPool) add("Backup")
    if (text("dns").isServerPool) add("DNS")
    if (text("dnsFallback").isServerPool) add("DNS backup")
    val count = rows("rules").count { rule ->
        rule.optBoolean("enabled") && rule.optLong("expires") !in 1..now &&
            (rule.text("route").isServerPool || rule.text("fallback").isServerPool || rule.text("dns").isServerPool)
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
            Line("New connections", "Luna picks an eligible server within that provider or folder. Open connections stay on their server.")
            Line("Keeping a server", "The timer starts after a successful connection. A failure, network change or profile switch can end it early.")
        }
    }) {
        PageColumns(first = {
            DefaultServerChoice(app, cfg, p)
            val uses = remember(live) { live.automaticRoutes(System.currentTimeMillis()) }
            if (uses.isNotEmpty()) {
                Section("Automatic selection")
                Caption(if (live.internet.isServerPool) uses.joinToString(" · ")
                    else "Applies to " + uses.joinToString(" · ") + " only")
                SelectionEditor(app, p, close)
            }
        }, second = {
            ServerQualityList(cfg, live, links)
        })
    }
}

@Composable
private fun SelectionEditor(app: NetApplication, p: Doc, close: () -> Unit) {
    val original = retain(p.id) { p.serverSelection }
    var strategy by retain(p.id) { mutableStateOf(original.strategy) }
    var stick by retain(p.id) { mutableStateOf(original.stick) }
    var minutes by retain(p.id) { mutableStateOf(original.minutes.toString()) }
    var custom by retain(p.id) { mutableStateOf(minutes !in intervals) }
    val duration = if (stick.isEmpty()) 30 else minutes.toIntOrNull()?.takeIf { it in 1..1440 }
    Panel {
        Pick("Prefer", strategy, serverStrategies) { strategy = it }
        Caption(when (strategy) {
            "latency" -> "Favors servers that connect quickly."
            "speed" -> "Favors servers with faster downloads or uploads."
            "reliability" -> "Favors consistent connection times and fewer failures."
            else -> "Weighs connection time, reliability and transfer speeds."
        })
        HorizontalDivider(Modifier.padding(top = 10.dp))
        Pick("Choose a server", stick, serverScopes) { stick = it }
        if (stick.isNotEmpty()) {
            Caption(when (stick) {
                "app" -> "Reuse a server when Luna can identify the app."
                "destination" -> "Share a server across apps for the same hostname or, if unknown, IP."
                else -> "Reuse a server for each known app and hostname, or IP if the name is unknown."
            })
            Pick("For up to", if (custom) "" else minutes, intervals) {
                custom = it.isEmpty()
                if (!custom) minutes = it
            }
            if (custom) NumberField("Minutes (1–1,440)", minutes) { minutes = it }
            if (duration == null) RuleWarning("Enter 1 to 1,440 minutes.")
        }
    }
    val submitted = duration?.let { ServerSelection(strategy, stick, it) }
    SavePolicy(app, p, close, enabled = submitted != null && submitted != original) { current ->
        if (current.serverSelection != original) throw InvalidSettings("Server selection changed. Reopen it to review the new settings.")
        requireNotNull(submitted).applyTo(current)
    }
}

private fun Doc.selectedServerGroups(profile: Doc): Map<String, String> {
    val enabled = profile.activeIds.toSet()
    val counts = buildList {
        for (c in connections) if (c.isVpn && c.id in enabled) {
            if (c.vpnGroup.isNotEmpty()) add("group:${c.vpnGroup}")
            if (c.text("provider").isNotBlank()) add("provider:" + c.text("provider"))
        }
    }.groupingBy { it }.eachCount()
    val names = routes()
    return counts.mapValues { (route, n) -> joinFields(names.getValue(route), "$n selected") }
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
    if (showServers) RoutePickerSheet(cfg, "Choose a fixed server", p.internet, servers, close = { showServers = false }) {
        showServers = false
        if (it != p.internet || it !in p.activeIds) review = it
    }
    if (showGroups) PickOptions("Choose a provider or folder", p.internet, groups,
        close = { showGroups = false }) { if (it != p.internet) review = it }
    review?.let { AccessSettings(app, cfg, p, initialRoute = it) { review = null } }
}
