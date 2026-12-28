package com.lunanet.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@Composable
internal fun LocalAnswerFields(app: NetApplication, cfg: Doc, p: Doc, draft: Doc, update: (Doc) -> Unit) {
    Field("IP addresses to return", draft.text("answer"), lines = 3, placeholder = "e.g. 192.168.1.42", trailingIcon = {
        HelpButton("How local DNS answers work") {
            Line("Addresses", "Enter up to eight IPv4 or IPv6 addresses, separated by spaces or commas. Luna returns only the requested address type.")
            Line("Connections", "Choose a route separately. Selecting a Tailscale device copies its current addresses and selects its network.")
            Line("Conditions", "A lookup uses port 53. A port condition for a website, such as 443, won’t match its DNS lookup.")
            Line("Private names", "While enabled in this profile, these names stay local for every app unless another DNS rule for the name wins.")
        }
    }) { update(draft.change("answer" to it)) }
    DevicePicker(cfg, "Fill virtual IP and route") { device, _ ->
        update(draft.change("answer" to device.text("virtual"), "route" to device.text("route"), "fallback" to ""))
    }
    TailDestinationPicker(app, cfg, p, devicesOnly = true) { network, addresses ->
        update(draft.change("answer" to addresses, "route" to network, "fallback" to ""))
    }
    Caption("Luna answers on this device. If conditions don’t match, lookups stay blocked unless another DNS rule covers the name.")
}

@Composable
internal fun RuleDnsFields(app: NetApplication, cfg: Doc, p: Doc, draft: Doc, update: (Doc) -> Unit) {
    val server = draft.text("resolver")
    val lookup = draft.text("dns").ifBlank { if (server.isNotBlank()) "route" else "" }
    val choices = remember(cfg, draft.text("task")) {
        buildMap {
            put("", "Keep existing DNS settings")
            if (draft.text("task") != "ip") put(LOCAL_ANSWER, LOCAL_ANSWER_LABEL)
            putAll(cfg.lookupChoices())
        }
    }
    RoutePick(cfg, "Where DNS lookups go", lookup, choices, profile = p) {
        update(draft.withDnsChoice(it))
    }
    if (draft.localAnswer) {
        LocalAnswerFields(app, cfg, p, draft, update)
        return
    }
    if (lookup == "block") return
    RouteAdvice(cfg, p, lookup, dns = true, resolver = server, selection = draft.selectionOverride)
    Disclosure("Custom DNS server", server.resolverLabel()) {
        ResolverFields(server) { resolver ->
            update(draft.change("resolver" to resolver))
        }
    }
    if (lookup.isNotEmpty() && (cfg.connection(lookup)?.isTail != true || server.isNotBlank())) {
        val backup = p.text("dnsFallback")
        val detail = when {
            draft.optBoolean("dnsNoFallback") -> "If the selected DNS servers fail, stop the lookup."
            backup.isBlank() || backup == "block" -> "No backup set in this profile."
            else -> joinFields("If the selected DNS servers fail, try ${cfg.routeName(backup)}.",
                p.text("backupResolver").resolverLabel())
        }
        Toggle("Use profile DNS backup", detail, !draft.optBoolean("dnsNoFallback")) { enabled ->
            update(draft.change("dnsNoFallback" to if (enabled) null else true))
        }
        if (!draft.optBoolean("dnsNoFallback")) p.plainBackupWarning(server)?.let { RuleWarning(it) }
    }
}

@Composable
internal fun rememberRuleRouteOptions(cfg: Doc, draft: Doc): RuleRouteOptions {
    val action = draft.text("route")
    val backup = draft.text("fallback")
    val deviceRoutes = remember(cfg, draft.text("ips"), draft.optBoolean("matchAnyTarget"), draft.targetCount()) {
        cfg.deviceTargets(draft).flatMap { it.devicePaths() }.mapTo(mutableSetOf()) { it.text("route") }
    }
    return remember(cfg, action, backup, deviceRoutes) { RuleRouteOptions(cfg, action, backup, deviceRoutes) }
}

internal class RuleRouteOptions(
    private val cfg: Doc, val action: String, val backup: String, private val deviceRoutes: Set<String>,
) {
    private val backupChoices = cfg.ruleFailureChoices(action, backup).forDeviceRoutes(deviceRoutes, backup)
    private val tailBackup = cfg.tailBackupName(action, backup) != null
    val deviceTarget = deviceRoutes.isNotEmpty()
    private val hasFailover = action.isNotEmpty() && action != "block" && action != "default"
    val backupSummary: String? get() = if (hasFailover && (!tailBackup || deviceRoutes.isNotEmpty()))
        "If unavailable · ${backupChoices[backup] ?: "Block"}" else null

    @Composable
    fun Fields(
        app: NetApplication, p: Doc, draft: Doc, primaryDns: Boolean, update: (Doc) -> Unit,
    ) {
        val task = draft.text("task")
        val shortcut = task == LOCAL_ANSWER
        val options = remember(cfg, shortcut, deviceRoutes, action) {
            val routes = cfg.ruleChoices()
            (if (shortcut) routes - "block" else routes).forDeviceRoutes(deviceRoutes, action)
        }
        val label = when (task) {
            LOCAL_ANSWER -> "Route for connections"
            "route" -> "Connection for these apps"
            else -> "What should happen?"
        }
        val defaultDetail = when {
            deviceRoutes.isNotEmpty() -> "Try the device’s available paths in order."
            p.awaitingMode() -> "Set in Network → Default connection"
            else -> cfg.defaultDescription(p)
        }
        RoutePick(cfg, label, action, options, profile = p,
            placeholder = if (draft.needsAction()) "Choose a connection" else null, defaultDetail = defaultDetail) {
            update(draft.withRuleRoute(it))
        }
        if (primaryDns && !shortcut) RuleDnsFields(app, cfg, p, draft, update)
        if (draft.localAnswer && action.isEmpty() && !draft.needsAction() && p.internet == "block" && !p.awaitingMode()) {
            Caption("This profile blocks by default. Choose a route here or allow the lookup in a separate routing rule.")
        }
        if (action == "default" && deviceRoutes.isEmpty()) {
            Caption(cfg.accessDescription(p))
            if (p.internet.isServerPool) RouteAdvice(cfg, p, p.internet, selection = draft.selectionOverride)
            if (p.optBoolean("tailRoutes")) Caption("Automatic Tailscale routing still applies to private devices and shared networks.")
        }
        if (draft.needsAction() && cfg.connections.isEmpty()) Caption("Add a VPN or Tailscale under Network.")
        if (deviceRoutes.isEmpty() && (!tailBackup || p.optBoolean("noDirect")))
            RouteAdvice(cfg, p, action, selection = draft.selectionOverride)
        if (deviceRoutes.isNotEmpty() && action.directRoute && p.optBoolean("noDirect"))
            RuleWarning("This profile blocks the local path.")
        if (hasFailover && (backupChoices.size > 1 || backup.isNotBlank())) {
            val backupDetail = when {
                deviceRoutes.isEmpty() -> cfg.defaultBackupDescription(p)
                deviceRoutes.size == 1 -> "No other saved path yet. Luna will block the connection if this path fails."
                else -> "Luna tries the device’s other saved paths in order."
            }
            RoutePick(cfg, "If that fails", backup, backupChoices, profile = p, defaultDetail = backupDetail) {
                update(draft.change("fallback" to it))
            }
            when {
                backup == "default" && deviceRoutes.isNotEmpty() -> {
                    Caption(backupDetail)
                    if ("lan" in deviceRoutes && !action.directRoute && !p.optBoolean("noDirect"))
                        RuleWarning("The saved local path goes outside the VPN.")
                }
                backup == "default" -> {
                    Caption("Follows this profile’s default · $backupDetail")
                    if (p.internet.isServerPool && p.internet != action) RouteAdvice(cfg, p, p.internet, selection = draft.selectionOverride)
                    if (action == p.internet || action.directRoute && p.internet.directRoute)
                        Caption("Luna won’t try the same connection twice.")
                    if (p.optBoolean("tailRoutes") && p.internet != "block")
                        Caption("Automatic Tailscale routing still applies to private devices and shared networks.")
                    if (p.text("fallback").isNotBlank()) Caption("Luna won’t try the profile’s own backup after this.")
                    if (p.internet.directRoute && !p.optBoolean("noDirect") && !action.directRoute)
                        RuleWarning(if (p.internet == "lan") "Local traffic can go outside the VPN if this fails."
                            else "These apps can go online without a VPN if this fails.")
                }
                deviceRoutes.isNotEmpty() -> if (backup.isNotEmpty() && backup !in deviceRoutes && backup != TAIL_BACKUP)
                    RuleWarning("This backup isn’t a saved path for the device.")
                tailBackup -> if (!p.optBoolean("noDirect")) TailBackupAdvice(cfg, p, backup)
                backup == "direct" && !p.optBoolean("noDirect") -> RuleWarning("These apps can go online without a VPN if this fails.")
                else -> RouteAdvice(cfg, p, backup, selection = draft.selectionOverride)
            }
        }
    }
}
