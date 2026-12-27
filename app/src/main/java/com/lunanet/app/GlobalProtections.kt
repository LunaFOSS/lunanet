package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal val protectionRequirements = mapOf(
    "vpn" to "VPN or Tailscale only",
    "direct" to "Direct only · no VPN",
    "lan" to "Local network only · no VPN",
    "privateDns" to "Block public DNS servers",
    "block" to "Block all matches",
)

private fun Doc.matchesProtectionApp(pkg: String) = pkg == "?" || packages().let { it.isEmpty() || pkg in it }

@Composable
private fun Doc.protectionsFor(pkg: String?) = remember(optJSONArray("protections"), pkg) {
    rows("protections").filter { pkg == null || it.matchesProtectionApp(pkg) }
}

private val scopeFields = listOf("apps", "domains", "ips")
private fun Doc.hasProtectionScope() = scopeFields.any { text(it).isNotBlank() }

@Composable
internal fun GlobalProtectionLink(app: NetApplication, cfg: Doc, profile: Doc, pkg: String? = null) {
    var open by rememberMenuState(false, pkg)
    val protections = cfg.protectionsFor(pkg)
    val detail = if (protections.isEmpty()) {
        if (pkg == null) "Restrict routes across all profiles" else "None for this app"
    } else "${protections.count { it.optBoolean("enabled") }} of ${protections.size} on · All profiles"
    Line("Global protections", detail, Icons.Outlined.Lock, { open = true })
    if (open) GlobalProtections(app, cfg, profile, pkg) { open = false }
}

@Composable
private fun ProtectionHelp() {
    HelpButton("How global protections work") {
        Line("All profiles", "Every matching protection must allow the route, including DNS and backups. Rules, approvals and priority can’t override a protection.")
        Line("Choose a route", "Set the route under Your rules or Network. A protection only blocks other routes.")
        Line("Unidentified apps", "If Android can’t identify an app, Luna applies every protection that matches the destination.")
        Line("Visibility", "Website protections need a visible name. Luna can only check DNS servers for lookups it handles.")
        Line("While Luna is on", "Protections cover traffic routed through Luna. Tools using a selected route count as Luna Net. VPN setup uses separate connections.")
    }
}

@Composable
internal fun GlobalProtections(
    app: NetApplication, cfg: Doc, profile: Doc, pkg: String? = null, close: () -> Unit,
) {
    val protections = cfg.protectionsFor(pkg)
    var editing by rememberMenuState<Doc?>(null, pkg)
    var enabling by rememberMenuState<Doc?>(null, pkg)
    fun toggle(item: Doc, enabled: Boolean) {
        app.save {
            it.checkPolicyEdit("protections", item, true)
            it.withPolicyEnabled("protections", item.id, enabled)
        }
    }
    SheetFrame("Global protections", close, titleAction = { ProtectionHelp() }) {
        SheetList {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(bottom = 10.dp)) {
                    if (pkg != null) Line(firewallAppName(pkg), "Includes shared protections", leading = { AppIcon(pkg) })
                    Caption("Profiles choose routes. Protections block conflicting routes and backups across all profiles.")
                    MainButton("Add protection", icon = Icons.Outlined.Add) {
                        editing = doc("id" to newId(), "requirement" to "vpn", "enabled" to true, "apps" to pkg.orEmpty())
                    }
                    if (protections.isEmpty()) Caption("For example, require a VPN for one app or keep work sites on a specific network.")
                }
            }
            items(protections, key = { it.id }) { item ->
                val required = item.text("requirement")
                val label = cfg.protectionLabel(required)
                val owner = item.packages().singleOrNull()
                Panel {
                    Line(item.name, label, onClick = { editing = item },
                        description = item.protectionScope(), leading = {
                            if (owner != null) AppIcon(owner) else Icon(Icons.Outlined.Lock, null)
                        }) {
                        Switch(item.optBoolean("enabled"), { enabled ->
                            if (enabled && !item.hasProtectionScope()) enabling = item else toggle(item, enabled)
                        }, Modifier.semantics { contentDescription = item.name })
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }
    editing?.let { initial ->
        ProtectionEditor(app, cfg, profile, initial) { editing = null }
    }
    enabling?.let { item ->
        HistoryConfirm("Enable ${item.name} for all apps in every profile?", "Enable", { enabling = null }, extra = {
            Text(cfg.protectionLabel(item.text("requirement")))
        }) {
            enabling = null
            toggle(item, true)
        }
    }
}

@Composable
private fun Doc.protectionScope(): String {
    val from = appLabels().ifBlank { "All apps" }
    val targets = listOf(RuleList.SITES, RuleList.IPS).map { it.summary(text(it.field)) }
        .filter(String::isNotEmpty).joinToString(" or ").ifEmpty {
            if (text("requirement") == "privateDns") "all DNS lookups" else "all destinations"
        }
    return "$from → $targets"
}

private fun Doc.protectionProblem(cfg: Doc, confirmedAll: Boolean): String? = when {
    name.isBlank() -> "Enter a protection name."
    cfg.rows("protections").any { it.id != id && it.name.equals(name.trim(), true) } -> "That protection name is taken."
    text("requirement") == "privateDns" && text("ips").isNotBlank() -> "Clear IP addresses to restrict DNS by app or website."
    scopeFields.any { text(it).isNotBlank() && ruleItems(text(it)).isEmpty() } ->
        "Enter an item or clear the empty list."
    !confirmedAll && !hasProtectionScope() -> "Choose an app or destination, or select all traffic."
    else -> null
}

@Composable
private fun ProtectionRequirement(cfg: Doc, profile: Doc, selected: String, choose: (String) -> Unit) {
    val choices = remember(cfg.optJSONArray("connections")) {
        protectionRequirements + cfg.connections.associate { it.id to it.name }
    }
    Panel {
        RoutePick(cfg, "Requirement", selected, choices, choose = choose)
        when (selected) {
            "vpn" -> Caption("Blocks regular internet and local access outside a tunnel.")
            "lan" -> Caption("Only private or link-local addresses on the direct route, including DNS servers.")
            "privateDns" -> Caption("Only private or link-local DNS servers, local answers and MagicDNS. Applies to lookups handled by Luna.")
            "direct" -> Caption("Blocks VPN and Tailscale routes, including DNS through them.")
            "block" -> Caption("Blocks matching traffic on every route.")
            else -> when {
                selected !in choices -> RuleWarning("This connection was removed. Matching traffic will stay blocked.")
                selected !in profile.activeIds -> RuleWarning("This connection is off in ${profile.name}. Matching traffic will be blocked.")
                else -> Caption("Only this connection can carry matches. Set the route under Your rules or Network.")
            }
        }
    }
}

@Composable
private fun ProtectionEditor(
    app: NetApplication, cfg: Doc, profile: Doc, initial: Doc, close: () -> Unit,
) {
    val exists = retain(initial) { cfg.rows("protections").any { it.id == initial.id } }
    var draft by retain(initial) { mutableStateOf(initial) }
    var all by retain(initial) { mutableStateOf(exists && !initial.hasProtectionScope()) }
    var apps by rememberMenuState(false, initial)
    var removing by rememberMenuState(false, initial)
    fun update(field: String, value: Any) {
        draft = draft.change(field to value)
        if (draft.hasProtectionScope()) all = false
    }
    val issue = draft.protectionProblem(cfg, all)
    val dns = draft.text("requirement") == "privateDns"
    Sheet(if (exists) "Edit protection" else "Add protection", close, titleAction = { ProtectionHelp() }) {
        PageColumns(first = {
            Field("Protection name", draft.name) { update("name", it) }
            ProtectionRequirement(cfg, profile, draft.text("requirement")) { update("requirement", it) }
            Panel {
                RuleApps(app, null, draft, draft.appLabels(), false, { apps = true }, ::update)
                val selected = draft.packages()
                if (app.packageName in selected) Caption("Luna Net includes tools that use a selected route. VPN setup stays separate.")
                if (selected.any { it != "?" }) Caption("Also applies when Android can’t identify the app.")
            }
        }, second = {
            Section(if (dns) "Limit to websites" else "Limit to destinations")
            RuleListField(RuleList.SITES, draft.text("domains")) { update("domains", it) }
            if (!dns || draft.text("ips").isNotBlank()) {
                RuleListField(RuleList.IPS, draft.text("ips")) { update("ips", it) }
                DevicePicker(cfg, "Add device") { device, _ -> update("ips", draft.addDeviceAddress(device)) }
            }
            if (!draft.hasProtectionScope()) {
                Toggle("Apply to all traffic", if (dns) "All DNS lookups handled by Luna" else "Every app and destination", all) { all = it }
            } else {
                Caption(draft.protectionScope())
                if (draft.text("ips").isNotBlank()) Caption("IP addresses match connections. Website names also cover DNS lookups.")
            }
            Toggle("Enabled after saving", "Across all profiles", draft.optBoolean("enabled")) { update("enabled", it) }
        })
        val submitted = remember(draft) {
            draft.change("name" to draft.name.trim()).apply {
                for (field in scopeFields) put(field, ruleItems(text(field)).joinToString(", "))
            }
        }
        if (issue != null) Caption(issue)
        else ConfigurationImpactButton(app, cfg, remember(cfg, submitted) { cfg.replace("protections", submitted) })
        PolicySubmit(app, profile, close, issue == null, "Save protection", null) {
            it.checkPolicyEdit("protections", initial, exists)
            it.replace("protections", submitted)
        }
        if (exists) TextButton(onClick = { removing = true }) {
            Text("Remove protection", color = MaterialTheme.colorScheme.error)
        }
    }
    if (apps) RuleAppPicker(app, draft.packages(), { apps = false }, includeLuna = true) { selected ->
        update("apps", selected.joinToString())
        apps = false
    }
    if (removing) HistoryConfirm("Remove ${initial.name} from all profiles?", "Remove", { removing = false }, extra = {
        ConfigurationImpactButton(app, cfg, remember(cfg, initial) { cfg.without("protections", initial.id) })
    }) {
        app.save {
            it.checkPolicyEdit("protections", initial, true)
            it.without("protections", initial.id)
        }
        close()
    }
}
