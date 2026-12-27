package com.lunanet.app

import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

@Composable
internal fun ProtectionAudit(
    app: NetApplication, cfg: Doc, p: Doc, policy: AndroidVpnProtection? = null, close: () -> Unit,
) {
    val phase by app.phase.collectAsStateWithLifecycle()
    val applied by app.appliedProfile.collectAsStateWithLifecycle()
    val protections by app.appliedProtections.collectAsStateWithLifecycle()
    val trusted by app.appliedTrustedNetworks.collectAsStateWithLifecycle()
    val android = policy ?: androidVpnProtection(app, phase)
    val live = app.liveProfile(cfg, p)
    var result by remember(cfg, live) { mutableStateOf<ProtectionAuditResult?>(null) }
    LaunchedEffect(cfg, live) {
        while (true) {
            val audit = auditProtection(cfg, live, System.currentTimeMillis())
            result = audit
            val next = audit.nextExpiry ?: break
            delay(next - System.currentTimeMillis())
        }
    }
    val state = when (phase) {
        Phase.OFF -> "Luna Net is off"
        Phase.STARTING -> "Starting…"
        Phase.STOPPING -> "Stopping…"
        Phase.ERROR -> "Connection error"
        Phase.ON -> if (applied === p && protections === cfg.optJSONArray("protections") &&
            trusted === cfg.optJSONArray(TRUSTED))
            "Active profile" else "Applying changes…"
    }
    Sheet("Protection audit", close, titleAction = { AuditHelp() }) {
        PageColumns(first = {
            Section("${p.name} · $state")
            AutomationSummary(app, cfg, p)
            AuditRoutes(app, cfg, p, phase, android, result)
        }, second = {
            AuditRules(app, cfg, p, result)
            AuditReports(app, p)
        })
    }
}

@Composable
private fun AuditHelp() {
    HelpButton("What this checks") {
        Line("Current choices", "This checks the selected profile including active automations. Global protections can block any listed route, including backups. Recorded activity shows the paths Luna Net observed.")
        Line("Android VPN settings", "Always-on VPN restarts Luna Net. Turn on Block connections without VPN to keep apps offline while Luna Net is stopped.")
        Line("Traffic without a VPN", "Apps can reach the internet or local devices over your usual network. Luna still applies its firewall rules, even with Android’s VPN switches on.")
        Line("Rules", "Includes enabled, unexpired rules. Conditions, priority, stops and blocks can prevent a choice from applying. Use Test a rule in Tools for a specific request.")
        Line("DNS", "A lookup can use a different route from the connection. Local answers, MagicDNS and blocked lookups skip the DNS backup. A rule can also disable it. Apps can use their own encrypted DNS.")
        Line("Luna Net’s own connections", "VPN setup, endpoint lookups and Tailscale coordination can use your network directly. Manual tools use the route you choose.")
    }
}

@Composable
private fun AuditRoutes(
    app: NetApplication, cfg: Doc, p: Doc, phase: Phase, policy: AndroidVpnProtection, result: ProtectionAuditResult?,
) {
    val live = app.liveProfile(cfg, p)
    var defaults by rememberMenuState(false, p.id)
    var setting by rememberMenuState<NetworkSetting?>(null, p.id)
    val system = when {
        policy.verified -> "Always-on VPN · ${policy.status(policy.alwaysOn)}\nBlock connections without VPN · ${policy.status(policy.lockdown)}"
        phase == Phase.ON || phase == Phase.ERROR -> "Unknown · Waiting for Android"
        else -> "Unknown · Start Luna Net to check"
    }
    Panel {
        GlobalProtectionLink(app, cfg, p)
        HorizontalDivider()
        Line("Traffic without a VPN", result?.directSummary ?: "Checking…", Icons.Outlined.Route,
            { setting = NetworkSetting.PROTECTION })
        HorizontalDivider()
        Line("Android VPN settings", system, Icons.Outlined.Settings,
            { app.openSettings(Settings.ACTION_VPN_SETTINGS) })
    }
    Section("Connections")
    Panel {
        NetworkRow("Default connection", cfg.defaultDescription(live, includeFailure = false)) { defaults = true }
        if (live.internet != "block") {
            val failure = if (live.internet.directRoute && live.optBoolean("noDirect")) "Backup skipped · Traffic outside the VPN blocked"
                else cfg.defaultFailure(live)
            NetworkRow("If it fails", failure) { setting = NetworkSetting.BACKUP }
        }
        if (cfg.hasTailRule(live)) {
            val summary = when {
                !live.optBoolean("tailRoutes") -> "Off"
                cfg.connections.none { it.isTail && it.id in live.activeIds } -> "No network selected"
                else -> "On · Your rules take priority"
            }
            NetworkRow(TAIL_RULE_TITLE, summary) { setting = NetworkSetting.PRIVATE_DEVICES }
        }
        val localPaths = result?.localDevicePaths.orEmpty()
        if (localPaths.isNotEmpty()) {
            val summary = if (live.optBoolean("noDirect")) "Blocked outside the VPN"
                else localPaths.joinToString(limit = 3)
            NetworkRow("Local device paths", summary) { setting = NetworkSetting.DEVICES }
        }
        NetworkRow("Unidentified apps", if (live.optBoolean("requireOwner")) "Blocked" else "Follow rules and defaults") {
            setting = NetworkSetting.PROTECTION
        }
    }
    Section("DNS")
    Panel {
        NetworkRow("DNS lookups", cfg.auditDns(live)) { setting = NetworkSetting.DNS }
        NetworkRow("If DNS fails", cfg.auditDnsBackup(live)) { setting = NetworkSetting.DNS }
    }
    if (defaults) AccessSettings(app, cfg, p) { defaults = false }
    setting?.let { NetworkSettingSheet(it, app, cfg, p) { setting = null } }
}

@Composable
private fun AuditRules(app: NetApplication, cfg: Doc, p: Doc, result: ProtectionAuditResult?) {
    var group by rememberMenuState<AuditGroup?>(null, p.id)
    var review by rememberMenuState(false, p.id)
    var edit by rememberMenuState<Doc?>(null, p.id)
    var subscription by rememberMenuState<Doc?>(null, p.id)
    Section("Profile rules")
    if (result == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else {
        val all = result.groups.getValue(AuditGroup.ALL)
        val findings = all.sumOf { it.findings.size }
        Panel {
            if (all.isEmpty()) Line("No enabled profile rules")
            else {
                for ((category, choices) in result.groups) {
                    if (choices.isNotEmpty()) {
                        NetworkRow(category.title, choices.size.toString()) { group = category }
                    }
                }
                if (findings > 0) {
                    HorizontalDivider()
                    NetworkRow("Review rules", if (findings == 1) "1 finding" else "$findings findings") { review = true }
                }
            }
        }
        if (result.subscriptions.isNotEmpty()) {
            val live = app.liveProfile(cfg, p)
            Section("Automatic list updates")
            Panel {
                for (list in result.subscriptions) {
                    val route = list.text("via")
                    val detail = when {
                        route == "direct" && live.optBoolean("noDirect") -> "Downloads outside the VPN blocked"
                        route == "direct" -> "Outside the VPN"
                        route !in live.activeIds -> "Connection off"
                        else -> cfg.routeWithStartup(live, route)
                    }
                    NetworkRow(list.name, detail) { subscription = list }
                }
            }
        }
    }
    group?.let { selected ->
        SheetFrame(selected.title, { group = null }) {
            val choices = result?.groups?.getValue(selected)
            when {
                choices == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                choices.isEmpty() -> Section("No matching rules")
                else -> SheetList {
                    items(choices, key = { it.rule.id }) { item ->
                        Panel {
                            val note = item.auditNote(cfg, p)
                            if (note.isNotEmpty()) Caption(note)
                            RuleLine(cfg, p, item.rule, item.index + 1, { edit = p.rows("rules").find { it.id == item.rule.id } })
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                }
            }
        }
    }
    if (review) SheetFrame("Review rules", { review = false }) {
        RuleReview(cfg, p, remember(p) { p.rows("rules") }) { edit = it }
    }
    edit?.let { RuleEditor(app, cfg, p, it) { edit = null } }
    subscription?.let { ListEditor(app, cfg, p, it) { subscription = null } }
}

private fun AuditedRule.auditNote(cfg: Doc, p: Doc) = buildList {
    addAll(direct)
    if (backup.isNotEmpty() && !backup.directRoute) {
        if (p.optBoolean("noDirect") && rule.text("route").directRoute) add("Backup skipped")
        else {
            val name = if (backup == TAIL_BACKUP) "Matching Tailscale network" else cfg.routeName(backup)
            add(if (cfg.hasSelectedServer(p, backup)) "Backup via $name" else "Backup off · $name")
        }
    }
    if (direct.isNotEmpty() && p.optBoolean("noDirect")) add("This profile blocks traffic outside the VPN")
    for (finding in findings) when (finding.check) {
        RuleCheck.SKIPPED, RuleCheck.DUPLICATE, RuleCheck.ROUTES, RuleCheck.DNS -> {
            val earlier = finding.earlier ?: continue
            val action = when (finding.check) {
                RuleCheck.SKIPPED -> "Skipped by"
                RuleCheck.DUPLICATE -> "Same as"
                RuleCheck.ROUTES -> "Route conflicts with"
                else -> "DNS conflicts with"
            }
            add("$action rule ${earlier + 1}")
        }
        RuleCheck.IMPOSSIBLE, RuleCheck.MISSING -> add(finding.detail)
        else -> Unit
    }
}.joinToString(" · ")

@Composable
private fun AuditReports(app: NetApplication, p: Doc) {
    var report by rememberMenuState<ProtectionPage?>(null, p.id)
    Section("Recorded activity · All profiles")
    Panel {
        for (page in ProtectionPage.entries) {
            if (page != ProtectionPage.entries.first()) HorizontalDivider()
            val icon = when (page) {
                ProtectionPage.DIRECT -> Icons.Outlined.Route
                ProtectionPage.DNS -> Icons.Outlined.Dns
                ProtectionPage.TIMELINE -> Icons.Outlined.History
            }
            Line(page.title, icon = icon, onClick = { report = page })
        }
    }
    report?.let { ProtectionReports(app, p, it) { report = null } }
}
