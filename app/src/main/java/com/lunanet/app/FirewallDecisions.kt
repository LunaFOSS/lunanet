package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FactCheck
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private val actions = mapOf("allow" to "Allow", "block" to "Block")

@Composable
internal fun rememberCompanies(): Map<String, String> {
    val names by produceState<Map<String, String>>(emptyMap()) {
        value = withContext(Dispatchers.Default) { DomainCatalog.bundled.companies("") }
    }
    return names
}

@Composable
internal fun SavedDecisions(app: NetApplication, cfg: Doc, profile: Doc, close: () -> Unit) {
    val grants = remember(profile) { profile.interactive.rows("grants") }
    var editing by remember { mutableStateOf<Doc?>(null) }
    var search by remember { mutableStateOf("") }
    val companies = rememberCompanies()
    val packages = remember(grants, profile) {
        grants.flatMap { it.groupApps(profile) + it.text("app") }.filter { it.isNotBlank() && it != "?" }.toSet()
    }
    val names = rememberAppNames(packages)
    val visible = remember(search, grants, names, companies, profile, cfg) {
        val term = search.trim()
        if (term.isBlank()) grants else grants.filter { grant ->
            firewallKeys.any { grant.text(it).contains(term, true) } ||
                names[grant.text("app")]?.contains(term, true) == true ||
                grant.groupApps(profile).any { it.contains(term, true) || names[it]?.contains(term, true) == true } ||
                grant.groupLabel(SharedGroup.APPS, profile).contains(term, true) ||
                grant.firewallConditions(profile, cfg).contains(term, true) ||
                grant.firewallDestination(profile, companies[grant.text("company")].orEmpty()).contains(term, true) ||
                grant.text("action").contains(term, true)
        }
    }
    SheetFrame("Saved decisions", close, titleAction = {
        CompactAction("Add decision", Icons.Outlined.Add) { editing = doc("id" to newId(), "action" to "allow") }
    }) {
        Column(Modifier.padding(horizontal = 18.dp)) {
            Caption("Applies only to apps set to Ask first or Block unless approved. Blocks take priority.")
            if (grants.isNotEmpty()) Field("Search apps and destinations", search) { search = it }
        }
        SheetList {
            if (visible.isEmpty()) item {
                Line(if (grants.isEmpty()) "No saved decisions" else "No matches", icon = Icons.AutoMirrored.Outlined.FactCheck)
            }
            items(visible, key = { it.id }) { grant ->
                val pkg = grant.text("app")
                val company = companies[grant.text("company")] ?: grant.text("company")
                Line(joinFields(actions[grant.text("action")].orEmpty(), names[pkg] ?: grant.firewallApps(profile)),
                    grant.firewallDestination(profile, company), description = grant.firewallConditions(profile, cfg),
                    leading = { if (grant.text("appGroup").isNotEmpty()) Icon(Icons.Outlined.Apps, null) else AppIcon(pkg) },
                    onClick = { editing = grant })
            }
        }
    }
    editing?.let { grant ->
        DecisionEditor(app, cfg, profile, grant, grants.any { it.id == grant.id }, companies) { editing = null }
    }
}

@Composable
internal fun DecisionEditor(app: NetApplication, cfg: Doc, profile: Doc, original: Doc, saved: Boolean,
    companies: Map<String, String>, close: () -> Unit) {
    var draft by remember { mutableStateOf(original) }
    var picking by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val editor = rememberCoroutineScope()
    fun set(key: String, value: String) { draft = draft.change(key to value.ifEmpty { null }) }
    val pkg = draft.text("app")
    val action = draft.text("action")
    Sheet(if (saved) "Edit decision" else "Add decision", close) {
        Panel {
            Pick("Action", action, actions) { set("action", it) }
            Line("App", if (draft.has("appGroup")) "Choose one instead" else firewallAppName(pkg),
                leading = { AppIcon(pkg) }, onClick = { picking = true },
                action = if (pkg.isNotEmpty()) ({ CompactAction("Use all apps", Icons.Outlined.Clear) { set("app", "") } }) else null)
            SharedGroupPicker(app, profile, SharedGroup.APPS, draft.text("appGroup")) {
                if (it.isNotEmpty()) set("app", "")
                set("appGroup", it)
            }
        }
        Section("Destination")
        Panel {
            Field("Exact website name", draft.text("domain")) { set("domain", it) }
            Field("IP address", draft.text("ip")) { set("ip", it) }
            SharedGroupPicker(app, profile, SharedGroup.DESTINATIONS, draft.text("destinationGroup")) {
                set("destinationGroup", it)
            }
            Disclosure("Company or operator", joinFields(companies[draft.text("company")].orEmpty(), draft.text("operator"),
                draft.text("asn"))) {
                val options = remember(companies) { mapOf("" to "Any company") + companies }
                Pick("Company", draft.text("company"), options) { set("company", it) }
                Field("Network operator", draft.text("operator")) { set("operator", it) }
                Field("Network number (ASN)", draft.text("asn")) { set("asn", it) }
            }
        }
        Panel {
            Disclosure("Network, port and time", draft.firewallConditions(profile, cfg)) {
                Pick("Network", draft.text("network"), ruleNetworks) {
                    set("network", it)
                    if (it != "wifi") set("ssid", "")
                }
                if (draft.text("network") == "wifi" || draft.has("ssid"))
                    Field("Wi-Fi name", draft.text("ssid")) { set("ssid", it) }
                NetworkGroupField(app, cfg, profile, draft) { draft = it }
                Pick("Protocol", draft.text("protocol"), ruleProtocols) { set("protocol", it) }
                Field("Port", draft.text("port")) { set("port", it) }
                SharedGroupPicker(app, profile, SharedGroup.SERVICES, draft.text("serviceGroup")) { set("serviceGroup", it) }
                SharedGroupPicker(app, profile, SharedGroup.SCHEDULE, draft.text("schedule")) { set("schedule", it) }
            }
        }
        val snapshot = draft
        if (snapshot.hasFirewallTarget()) {
            Caption("All selected conditions must match.")
            DecisionPreview(cfg, profile, snapshot, actions.getValue(action), "Always", companies[snapshot.text("company")].orEmpty())
        } else Caption("Choose an app, destination or network.")
        val issue = snapshot.sharedReferenceProblem(profile, cfg)
        if (issue != null) RuleWarning(issue)
        FirewallSave(app, cfg, profile, close, snapshot.hasFirewallTarget() && issue == null, "Save decision") {
            if (saved && it.rows("grants").find { g -> g.id == original.id } !== original)
                throw InvalidSettings("This decision has changed. Reopen it before saving.")
            it.withGrant(snapshot, action, original.id)
        }
        if (saved) TextButton({ confirm = true }) {
            Text("Remove decision", color = MaterialTheme.colorScheme.error)
        }
    }
    if (picking) AppPicker(app, { picking = false }) { set("appGroup", ""); set("app", it); picking = false }
    if (confirm) DecisionDialog("Remove decision?", "Future requests will follow the remaining decisions and app settings.",
        "Remove", { confirm = false }) {
        confirm = false
        app.save(onSaved = { if (editor.isActive) close() }) { cfg ->
            cfg.editFirewall(profile) { it.without("grants", original.id) }
        }
    }
}

@Composable
internal fun TemporaryDecisions(app: NetApplication, cfg: Doc, profile: Doc, rows: List<Doc>, close: () -> Unit) {
    var ending by remember { mutableStateOf("") }
    val companies = rememberCompanies()
    SheetFrame("Temporary decisions", close) {
        SheetList {
            if (rows.isEmpty()) item { Caption("No temporary decisions") }
            items(rows, key = { it.id }) { row ->
                val grant = row.getJSONObject("scope")
                val pkg = grant.text("app")
                val company = companies[grant.text("company")] ?: grant.text("company")
                val title = joinFields(actions[row.text("action")].orEmpty(), grant.firewallApps(profile))
                Line(title, grant.firewallDestination(profile, company),
                    leading = { if (grant.text("appGroup").isNotEmpty()) Icon(Icons.Outlined.Apps, null) else AppIcon(pkg) },
                    description = joinFields(grant.firewallConditions(profile, cfg), "Until ${learningTime(row.optLong("expires"))}"),
                    action = { CompactAction("End decision", Icons.Outlined.TimerOff) { ending = row.id } })
            }
        }
    }
    if (ending.isNotBlank()) DecisionDialog("End decision?", "Future requests will follow the usual firewall settings.",
        "End now", { ending = "" }) {
        app.firewall.revoke(ending)
        ending = ""
    }
}
