package com.lunanet.app

import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal class AppPolicyList(
    val mode: String,
    val source: String,
    val rules: List<IndexedValue<Doc>>,
    val decisions: List<Doc>,
)

// Show possible matches in their original priority order. Only a specific
// request can settle destination filters, conditions and early stops.
internal fun Doc.appPolicies(pkg: String): AppPolicyList {
    val key = pkg.ifEmpty { "?" }
    val rules = rows("rules").withIndex().filter { (_, rule) ->
        val apps = rule.selectedPackages(this)
        apps.isEmpty() || key in apps || rule.optBoolean("matchAnyTarget") &&
            (rule.text("domains").isNotBlank() || rule.text("ips").isNotBlank() ||
                rule.text("destinationGroup").isNotBlank())
    }
    val firewall = interactive
    val decisions = firewall.rows("grants").filter { it.appliesToApp(this, key) }
    val appMode = firewall.watchMode(key)
    val selected = watchedApps()
    val (mode, source) = when {
        appMode.isNotEmpty() -> appMode to "App override"
        selected.isNotEmpty() && key !in selected -> "off" to "Outside selected apps"
        else -> firewall.text("mode").ifEmpty { "off" } to "Profile default"
    }
    return AppPolicyList(mode, source, rules, decisions)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppPolicies(
    app: NetApplication, profile: Doc, pkg: String, edit: (RuleDraft) -> Unit, close: () -> Unit,
) {
    val settings by app.settings.collectAsStateWithLifecycle()
    val cfg = settings ?: return
    val appKey = pkg.ifEmpty { "?" }
    val policies = remember(profile, appKey) { profile.appPolicies(appKey) }
    val needsCompanies = remember(policies) { policies.decisions.any { it.has("company") } }
    var showDecisions by remember(profile.id, appKey) { mutableStateOf(false) }
    var editing by rememberMenuState<Doc?>(null, profile.id to appKey)
    var access by rememberMenuState(false, profile.id to appKey)
    val companies = if (needsCompanies || editing != null) rememberCompanies() else emptyMap()
    SheetFrame("Rules and approvals", close, titleAction = {
        HelpButton("Which policies appear here?") {
            Caption("Global protections apply across profiles. Other settings belong to the current profile. A destination, condition or earlier rule can change which rules run.")
            Section("Shared settings")
            Caption("Editing a rule or decision for several apps changes it for all of them. Under Any list, a destination can match even when this app isn’t listed.")
            Section("Saved decisions")
            Caption("Luna checks approvals after rules and filter lists. A saved approval can’t undo a block.")
        }
    }) {
        val rulesList = rememberLazyListState()
        val decisionsList = rememberLazyListState()
        SecondaryTabRow(selectedTabIndex = if (showDecisions) 1 else 0) {
            Tab(selected = !showDecisions, onClick = { showDecisions = false },
                text = { Text("Rules (${policies.rules.size})") })
            Tab(selected = showDecisions, onClick = { showDecisions = true },
                text = { Text("Decisions (${policies.decisions.size})") })
        }
        SheetList(if (showDecisions) decisionsList else rulesList) {
            item {
                Panel {
                    val mode = if (profile.awaitingMode()) "No mode selected" else cfg.modeOf(profile).title
                    Line(firewallAppName(appKey), joinFields(profile.name, mode), leading = { AppIcon(appKey) })
                    HorizontalDivider()
                    Line("Unfamiliar traffic", joinFields(firewallModes[policies.mode].orEmpty(), policies.source),
                        Icons.Outlined.Shield, { access = true })
                    GlobalProtectionLink(app, cfg, profile, appKey)
                }
            }
            if (showDecisions) {
                if (policies.decisions.isEmpty()) item { Line("No saved decisions for this app") }
                else if (policies.mode == "off") item {
                    Line("Decisions inactive", "Turn on approvals under Unfamiliar traffic to use them for this app.")
                }
                items(policies.decisions) { grant ->
                    val shared = grant.text("app").isEmpty()
                    val action = if (grant.text("action") == "allow") "Allow" else "Block"
                    val company = grant.text("company")
                    Line(joinFields(action, if (shared) grant.firewallApps(profile) else "This app"),
                        grant.firewallDestination(profile, companies[company] ?: company),
                        description = grant.firewallConditions(profile, cfg), onClick = { editing = grant },
                        leading = { if (shared) Icon(Icons.Outlined.Apps, null) else AppIcon(appKey) })
                    HorizontalDivider()
                }
            } else {
                if (policies.rules.isEmpty()) item { Line("No rules for this app") }
                items(policies.rules) { (index, rule) ->
                    if (!rule.optBoolean("enabled")) Caption("Disabled")
                    RuleLine(cfg, profile, rule, index + 1, { edit(RuleDraft(rule)) }, showFolder = true)
                    HorizontalDivider()
                }
            }
        }
    }
    if (access) AppAccessEditor(app, cfg, profile, appKey) { access = false }
    editing?.let { grant ->
        DecisionEditor(app, cfg, profile, grant, saved = true, companies = companies) { editing = null }
    }
}
