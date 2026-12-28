package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

internal val ruleNetworks = mapOf("" to "Any network", "wifi" to "Wi-Fi", "mobile" to "Mobile data",
    "ethernet" to "Ethernet", "other" to "Other")
internal val ruleProtocols = mapOf("" to "TCP and UDP", "tcp" to "TCP", "udp" to "UDP")
internal val rulePhases = mapOf("" to "Any time", "foreground" to "In use", "background" to "In the background")

internal fun Doc.routes(): Map<String, String> = buildMap {
    put("block", "Block")
    put("direct", "Direct internet")
    put("lan", "Local network only")
    for (c in connections) {
        put(c.id, c.name)
        if (c.isVpn) {
            c.text("provider").takeIf(String::isNotBlank)?.let { put("provider:$it", "Provider · $it") }
            c.text("group").takeIf(String::isNotBlank)?.let { put("group:$it", "Group · $it") }
        }
    }
}

internal fun Doc.routeName(id: String) = if (id == LOCAL_ANSWER) LOCAL_ANSWER_LABEL else routes()[id] ?: "Unavailable"

private val builtInRoutes = mapOf(
    "direct" to "Regular internet · no VPN", "lan" to "Local network only", "block" to "Block",
)
private fun Doc.connectionChoices() = routes().filterKeys { it !in builtInRoutes }

internal fun Doc.accessChoices() = builtInRoutes + connectionChoices()
internal fun Doc.failureChoices() = mapOf("" to "Block until available") + (accessChoices() - "block")
internal const val DEFAULT_CONNECTION_LABEL = "Use the default connection"
internal const val TAIL_BACKUP = "tail:auto"
internal const val TAIL_BACKUP_LABEL = "Auto-match a Tailscale network"
internal val String.directRoute get() = this == "direct" || this == "lan"

internal fun Doc.tailBackupName(route: String, backup: String): String? = when {
    !route.directRoute || backup.isBlank() -> null
    backup == TAIL_BACKUP -> "the matching Tailscale network"
    else -> connection(backup)?.takeIf { it.isTail }?.let { "the “${it.name}” Tailscale network" }
}

internal fun Doc.ruleFailureChoices(route: String, current: String) = buildMap {
    put("", "Block until available")
    if (route.directRoute && (current == TAIL_BACKUP || connections.any { it.isTail })) {
        put(TAIL_BACKUP, TAIL_BACKUP_LABEL)
    }
    if (route != "default") put("default", DEFAULT_CONNECTION_LABEL)
    putAll(accessChoices() - "block" - route)
}

@Composable
internal fun TailBackupAdvice(cfg: Doc, p: Doc, backup: String) {
    val automatic = backup == TAIL_BACKUP
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (automatic && cfg.connections.none { it.isTail && it.id in p.activeIds })
                RuleWarning("Turn on a Tailscale network in Network to use this backup.")
            else Caption("Luna skips the direct attempt when only Tailscale has a route to a private address.")
        }
        HelpButton("How Tailscale backup works") {
            if (automatic) Line("Matching network",
                "Exactly one connected Tailscale network must list the device or shared subnet. Exit nodes are excluded.")
            else Line("Selected network",
                "Only ${cfg.routeName(backup)} can serve as the backup. It must list the device or shared subnet. Public internet access needs an exit node.")
            Line("No local route", "If Android has no local route to a shared private address, Luna uses Tailscale immediately. This is common on mobile data.")
            Line("Local route or unknown", "Luna tries your current network first. A device with the same address on another Wi-Fi network could answer.")
            Line("If the direct attempt fails", "For a matching private address, Luna tries Tailscale after a TCP failure or two seconds. It never resends unanswered UDP packets.")
            Caption("The backup works even if the Tailscale system rule is off. DNS settings still apply.")
        }
    }
}

internal fun Doc.ruleChoices() = mapOf("default" to DEFAULT_CONNECTION_LABEL) + builtInRoutes +
    ("" to "Keep existing routing rules") + connectionChoices()

internal fun Doc.defaultBackupDescription(p: Doc): String = when {
    p.awaitingMode() -> "Set in Network → Default connection"
    p.internet == "block" -> if (p.optBoolean("tailRoutes")) "Tailscale devices and shared networks only" else "Block"
    p.internet == "direct" && !p.optBoolean("noDirect") -> "Regular internet · no VPN"
    else -> defaultDescription(p, includeFailure = false)
}

internal fun Doc.backupPathLabel(path: String) =
    if (optBoolean("defaultBackup")) joinFields("Default connection", path) else path

// For warnings, include local paths when the rule explicitly targets saved devices.
internal fun Doc.directRuleBackup(p: Doc, rule: Doc): String? {
    val backup = rule.text("fallback")
    if (backup != "default") return backup.takeIf { it.directRoute }
    if (rule.text("route").directRoute) return null
    val targets = deviceTargets(rule)
    if (targets.isEmpty()) return p.internet.takeIf { it.directRoute }
    return "lan".takeIf { targets.any { device -> device.devicePaths().any { it.text("route") == "lan" } } }
}

internal fun Doc.accessDescription(p: Doc): String {
    val fallback = p.text("fallback")
    return when (val key = p.text("route")) {
        "block" -> if (p.optBoolean("tailRoutes") && connections.any { it.isTail && it.id in p.activeIds })
            "Tailscale devices and shared networks only"
            else "Blocked unless a rule allows it"
        "direct", "lan" -> {
            if (p.optBoolean("noDirect")) return "Traffic outside the VPN blocked"
            val label = if (key == "lan") "Local network only" else "Wi-Fi or mobile data without a VPN"
            tailBackupName(key, fallback)?.let { "$label · Backup via $it" } ?: label
        }
        else -> when {
            key !in routes() -> "Connection missing. Choose another."
            !hasSelectedServer(p, key) -> defaultDescription(p)
            connection(key)?.let { it.isTail && it.text("exit").isBlank() } == true ->
                "${routeName(key)} · Devices and shared networks only"
            fallback.isBlank() -> "${routeName(key)} · Block if unavailable"
            fallback in listOf("direct", "lan") && p.optBoolean("noDirect") -> "${routeName(key)} · Direct backup blocked"
            fallback == "direct" -> "${routeName(key)} · Backup without a VPN"
            else -> "${routeName(key)} · Backup via ${routeName(fallback)}"
        }
    }
}

@Composable
internal fun RuleWarning(message: String) {
    Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun RouteAdvice(
    cfg: Doc, p: Doc, route: String, dns: Boolean = false, resolver: String = "", selection: ServerSelection? = null,
) {
    when {
        route in listOf("direct", "lan") && p.optBoolean("noDirect") ->
            RuleWarning("This profile blocks traffic outside the VPN.")
        route == "direct" && dns && '#' in resolver -> Caption("Encrypted lookups go outside the VPN.")
        route == "direct" -> Caption(if (dns) "Your network may see the names you look up."
            else "Your network may see which sites you visit.")
        route == "lan" -> Caption("Local traffic goes outside the VPN.")
        route.isServerPool -> {
            val enabled = p.activeIds.toSet()
            val count = cfg.connections.count { it.id in enabled && it.matchesConnection(route) }
            if (count == 0) RuleWarning("Select a server in this group under Network.")
            else Caption(if (count == 1) "Automatic · 1 server selected" else "Automatic · $count servers · ${(selection ?: p.selectionFor(route)).summary}")
        }
        else -> {
            val c = cfg.connection(route) ?: return
            if (p.onDemandMinutes(route) > 0) Caption("${c.name} connects on demand.")
            if (c.isTail) {
                if (dns) Caption("MagicDNS covers Tailscale devices. Public sites need custom DNS and an exit node.")
                else if (c.text("exit").isBlank()) Caption("Private devices and shared networks only. Internet access needs an exit node.")
            }
        }
    }
}

@Composable
internal fun InactiveConnections(
    cfg: Doc, p: Doc, routes: List<String>, add: Map<String, Int>, update: (Map<String, Int>) -> Unit,
) {
    val enabled = p.activeIds
    for (c in cfg.connections) {
        if (c.id !in routes || c.id in enabled) continue
        key(c.id) {
            if (c.isVpn && c.id != p.internet) {
                val minutes = p.savedIdleMinutes(c.id).takeIf { it > 0 } ?: DEFAULT_IDLE_MINUTES
                Pick("Connect ${c.name}", add[c.id]?.toString().orEmpty(), mapOf(
                    "" to "Keep off",
                    "0" to "Always connected",
                    minutes.toString() to "On demand · Disconnect after ${timeoutLabel(minutes * 60)} idle",
                ), hint = "Applies to this VPN throughout the profile. Change the idle time in Network → When to connect.") {
                    update(if (it.isEmpty()) add - c.id else add + (c.id to it.toInt()))
                }
            } else {
                Toggle("Connect ${c.name} with this profile", if (c.id in add) "" else "Currently off",
                    c.id in add) { update(if (it) add + (c.id to 0) else add - c.id) }
            }
        }
    }
}

// Ignore choices for routes the user subsequently removed from the draft.
internal fun Doc.connectChosen(requested: Map<String, Int>, targets: List<String>): Doc {
    var result = this
    for ((id, minutes) in requested) {
        if (id !in targets) continue
        result = result.toggleLink(id, true)
        if (id != internet) result = result.withIdleMinutes(id, minutes)
    }
    return result
}
