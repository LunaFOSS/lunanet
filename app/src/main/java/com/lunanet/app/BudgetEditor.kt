package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive

private val appScopes = mapOf("all" to "All apps", "apps" to "Selected apps", "group" to "An app group")
private val weekStarts = dayNames.mapIndexed { index, day -> (index + 1).toString() to day }.toMap()

private fun Doc.appScope() = when {
    text("appGroup").isNotEmpty() -> "group"
    text("apps").isNotEmpty() -> "apps"
    else -> "all"
}

// Only offer the shortcut when the selection can be expressed without widening its scope.
internal fun HistoryQuery.budgetFilters(cfg: Doc, profile: Doc): Doc? {
    if (excludingApps || search.isNotBlank() || appGroup?.available == false) return null
    if (filters.any { it !in setOf(HistoryFilter.MOBILE, HistoryFilter.WIFI, HistoryFilter.DIRECT) }) return null
    if (exact.keys.any { it !in setOf(HistoryField.APP, HistoryField.NETWORK, HistoryField.TUNNEL, HistoryField.PROVIDER) }) return null
    val networks = listOfNotNull(exact[HistoryField.NETWORK], "mobile".takeIf { HistoryFilter.MOBILE in filters },
        "wifi".takeIf { HistoryFilter.WIFI in filters }).distinct()
    if (networks.size > 1 || networks.any { it !in budgetNetworks }) return null
    val tunnel = exact[HistoryField.TUNNEL]?.let { name ->
        cfg.connections.singleOrNull { it.name == name }?.id ?: return null
    }
    val provider = exact[HistoryField.PROVIDER]?.let { "provider:$it" }
    val routes = listOfNotNull(tunnel, provider, "direct".takeIf { HistoryFilter.DIRECT in filters })
    if (routes.size > 1 || routes.any { it !in cfg.trafficRoutes() }) return null
    if (selectedApps.isEmpty() && routes.isEmpty() && networks.isEmpty()) return null
    val group = appGroup?.takeIf { individualApps.isEmpty() && it.profileId == profile.id }
    val apps = if (group != null) "" else selectedApps.joinToString { it.ifEmpty { "?" } }
    return doc("apps" to apps, "appGroup" to group?.groupId, "route" to routes.singleOrNull(),
        "network" to networks.singleOrNull())
}

@Composable
internal fun BudgetEditor(
    app: NetApplication, cfg: Doc, profile: Doc, initial: Doc,
    query: HistoryQuery = HistoryQuery(), routes: Map<String, String> = cfg.trafficRoutes(), onSaved: (() -> Unit)? = null,
    close: () -> Unit,
) {
    val original = initial.takeIf { it.has("name") }
    val filters = remember(cfg, profile, query) { if (original == null) query.budgetFilters(cfg, profile) else null }
    val uses = remember(profile, initial) { profile.budgetUses(initial.id) }
    var name by retain(initial) { mutableStateOf(initial.name) }
    var enabled by retain(initial) { mutableStateOf(initial.optBoolean("enabled", true)) }
    var period by retain(initial) { mutableStateOf(initial.text("period", "month")) }
    var day by retain(initial) { mutableStateOf(initial.optInt("day", 1).toString()) }
    val amount = retain(initial) { TrafficAmount(initial.optLong("limit"), defaultUnit = "GB") }
    val limit = amount.bytes
    var scope by retain(initial) { mutableStateOf(initial.appScope()) }
    var selection by retain(initial) { mutableStateOf(initial) }
    var warn by retain(initial) { mutableStateOf(initial.optInt("warn", 80) > 0) }
    var threshold by retain(initial) { mutableStateOf(initial.optInt("warn").takeIf { it > 0 }?.toString() ?: "80") }
    var block by retain(initial) { mutableStateOf(initial.optBoolean("block")) }
    var saving by remember { mutableStateOf(false) }
    var remove by rememberMenuState(false)
    var reschedule by rememberMenuState(false)
    val editor = rememberCoroutineScope()
    val draft = remember(name, enabled, period, day, limit, scope, selection, warn, threshold, block) {
        initial.change("name" to name.trim(), "enabled" to enabled, "period" to period, "day" to day.toIntOrNull(),
            "limit" to limit, "warn" to if (warn) threshold.toIntOrNull() else 0,
            "block" to block, "apps" to selection.text("apps").takeIf { scope == "apps" },
            "appGroup" to selection.text("appGroup").takeIf { scope == "group" },
            "network" to selection.text("network"), "route" to selection.text("route"))
    }
    val problem = remember(profile, draft, routes, scope, warn, amount.invalid) {
        when {
            amount.invalid -> "Enter a smaller limit or choose another unit."
            scope == "apps" && draft.packages().isEmpty() -> "Choose at least one app."
            scope == "group" && draft.text("appGroup").isEmpty() -> "Choose an app group."
            draft.text("route") !in routes -> "Choose an available route."
            warn && draft.optInt("warn") !in 1..99 -> "Enter a warning from 1% to 99%."
            else -> profile.budgetProblem(draft)
        }
    }
    var error by remember(draft) { mutableStateOf("") }
    fun save(next: Doc?) {
        if (saving) return
        saving = true
        app.saveBudget(profile.id, original, next, saved = {
            if (editor.isActive) {
                if (next != null) onSaved?.invoke()
                close()
            }
        }, error = { saving = false; error = it })
    }
    FilterSheet(if (original == null) "New budget" else "Edit budget", close, actions = {
        Column(Modifier.fillMaxWidth()) {
            if (error.isNotEmpty()) RuleWarning(error)
            else if (problem != null && (name.isNotBlank() || limit != null || amount.invalid)) RuleWarning(problem)
            MainButton(if (saving) "Saving…" else "Save budget", enabled = !saving && problem == null) {
                if (draft.changedBudgetPeriod(original)) reschedule = true else save(draft)
            }
        }
    }) {
        Page {
            PageColumns(first = {
                Section(profile.name)
                Panel {
                    Field("Budget name", name) { name = it }
                    Spacer(Modifier.height(8.dp))
                    amount.Fields("Data limit")
                    Pick("Reset schedule", period, budgetPeriods) {
                        if (it != period) day = "1"
                        period = it
                    }
                    when (period) {
                        "month" -> {
                            NumberField("Billing day (1–31)", day) { day = it }
                            Caption("Shorter months use the last day.")
                        }
                        "week" -> Pick("Reset day", day, weekStarts) { day = it }
                    }
                    Caption("Resets at midnight in your local time zone.")
                    Toggle("Enable budget", "Turn off to pause counting, warnings and blocking.", enabled) { enabled = it }
                }
                Section("Warnings and blocking")
                Panel {
                    Toggle("Warn before the limit", "Notify at the selected percentage and again at the limit.", warn) { warn = it }
                    if (warn) {
                        NumberField("Warning percentage (1–99)", threshold) { threshold = it }
                        AlertPermission(app, BUDGET_CHANNEL)
                    }
                    Toggle("Block at the limit", "Stop matching transfers and block new ones until the counter resets.", block) {
                        block = it
                    }
                    if (block && selection.text("route").isNotEmpty())
                        Caption("Other routes allowed by your rules can still carry traffic.")
                }
            }, second = {
                Section("Traffic to count")
                Panel {
                    if (filters != null) Line("Use Data usage filters", "Copy apps, network and route. Counting starts when enabled.",
                        onClick = { selection = filters; scope = filters.appScope() })
                    Pick("Count traffic from", scope, appScopes) { scope = it }
                    when (scope) {
                        "apps" -> SharedGroupFields(app, SharedGroup.APPS, selection) { selection = it }
                        "group" -> SharedGroupPicker(app, profile, SharedGroup.APPS, selection.text("appGroup")) {
                            selection = selection.change("appGroup" to it)
                        }
                    }
                    if (scope != "all") Caption("All selected apps share one limit.")
                    Pick("Network", selection.text("network"), budgetNetworks) { selection = selection.change("network" to it) }
                    if (selection.text("network") == "metered") Caption("Includes any network Android marks as metered.")
                    Pick("Route", selection.text("route"), routes, hint = "Counts the route that carries the transfer, including backups.") {
                        selection = selection.change("route" to it)
                    }
                }
                Caption("Counts uploads, downloads and upstream DNS while Luna runs, even when saving History is paused. VPN overhead and Luna tools are excluded. Your provider’s totals may differ.")
                if (original != null) {
                    Caption("Changing traffic filters keeps the current count. Changing the reset schedule clears it.")
                    if (uses.isEmpty()) TextButton({ remove = true }, enabled = !saving) {
                        Text("Delete budget", color = MaterialTheme.colorScheme.error)
                    } else {
                        Section("Rules using this budget")
                        Caption(uses.joinToString { it.name })
                        Caption("Remove the budget from these rules before deleting it.")
                    }
                }
            })
        }
    }
    if (reschedule) DecisionDialog("Change reset schedule?",
        "This clears the counter for “${initial.name}” and starts a new cycle now. History stays intact.", "Change and reset",
        { reschedule = false }) { reschedule = false; save(draft) }
    if (remove) DecisionDialog("Delete budget?", "Remove “${initial.name}” and its counter. History stays intact.", "Delete",
        { remove = false }) { remove = false; save(null) }
}
