package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun NetApplication.saveBudget(
    profileId: String, original: Doc?, next: Doc?, saved: () -> Unit, error: (String) -> Unit,
) {
    val id = next?.id ?: requireNotNull(original).id
    save(onSaved = saved, onError = error) { cfg ->
        val profile = cfg.profiles.singleOrNull { it.id == profileId }
        if (profile == null || profile.budget(id) !== original)
            throw InvalidSettings("The profile or budget changed. Reopen Data budgets and try again.")
        if (next != null && next.text("route") != original?.text("route") && next.text("route") !in cfg.trafficRoutes())
            throw InvalidSettings("That route is no longer available. Choose another route.")
        cfg.withProfile(if (next == null) profile.removeBudget(id) else profile.withBudget(next))
    }
}

// History records the profile and server names at the time of a connection.
// It has no folder or metering evidence, and date filters include complete local days.
internal fun Doc.budgetHistory(cfg: Doc, profile: Doc, since: Long, now: Long): HistoryQuery {
    val zone = ZoneId.systemDefault()
    fun date(at: Long) = Instant.ofEpochMilli(at).atZone(zone).toLocalDate().toString()
    val route = text("route")
    val filters = buildSet {
        when (text("network")) {
            "mobile" -> add(HistoryFilter.MOBILE)
            "wifi" -> add(HistoryFilter.WIFI)
        }
        if (route == "direct") add(HistoryFilter.DIRECT)
    }
    val exact = buildMap {
        put(HistoryField.PROFILE, profile.name)
        if (route.startsWith("provider:")) put(HistoryField.PROVIDER, route.substringAfter(':'))
        else cfg.connection(route)?.let { put(HistoryField.TUNNEL, it.name) }
    }
    return HistoryQuery(period = HistoryPeriod.CUSTOM, from = date(since), through = date(now),
        exact = exact, filters = filters, apps = packages().mapTo(linkedSetOf()) { if (it == "?") "" else it },
        appGroup = cfg.activityGroup(profile.id, text("appGroup")))
}

@Composable
internal fun BudgetScreen(
    app: NetApplication, cfg: Doc, active: Doc, query: HistoryQuery, close: () -> Unit, activity: (HistoryQuery) -> Unit,
) {
    var selected by retain(active.id) { mutableStateOf(active.id) }
    val profiles = remember(cfg) { cfg.profiles }
    val profile = profiles.firstOrNull { it.id == selected } ?: profiles.firstOrNull { it.id == active.id } ?: return
    val budgets = remember(profile) { profile.rows(BUDGETS) }
    val routes = remember(cfg) { cfg.trafficRoutes() }
    val usage by app.budgetUsage.collectAsStateWithLifecycle()
    val tick by produceState(System.currentTimeMillis()) {
        while (isActive) {
            delay(30_000)
            value = System.currentTimeMillis()
        }
    }
    val now = remember(tick, usage) { System.currentTimeMillis() }
    var edit by rememberMenuState<Doc?>(null, profile.id)
    var reset by rememberMenuState<Doc?>(null, profile.id)
    var resetting by remember(profile.id) { mutableStateOf(false) }
    var error by remember(profile.id) { mutableStateOf("") }
    SheetFrame("Data budgets", close) {
        key(profile.id) {
            SheetList {
                item {
                    if (profiles.size > 1) Pick("Profile", profile.id, profiles.associate { it.id to it.name }) {
                        selected = it
                    } else Section(profile.name)
                    Caption("Luna counts uploads and downloads while this profile is active. Counters are saved on this device even when saving History is paused.")
                    Spacer(Modifier.height(10.dp))
                    MainButton("New budget", icon = Icons.Outlined.Add) { edit = doc("id" to newId()) }
                    if (budgets.isEmpty()) Line("No budgets yet", "Set a limit for one app, several apps or all traffic. Choose a warning or block traffic at the limit.")
                    else {
                        if (budgets.any { it.optBoolean("enabled") && it.optInt("warn") > 0 }) AlertPermission(app, BUDGET_CHANNEL)
                        Spacer(Modifier.height(8.dp))
                        Caption("View activity shows retained events for whole days using current names and app selections. Totals can differ.")
                    }
                }
                items(budgets, key = { it.id }) { budget ->
                    val record = usage[budgetKey(profile.id, budget.id)]
                    BudgetCard(budget, profile, routes, record, now,
                        edit = { edit = budget }, reset = { error = ""; reset = budget },
                        activity = { since -> activity(budget.budgetHistory(cfg, profile, since, now)) })
                }
            }
        }
    }
    edit?.let { original ->
        key(original) {
            BudgetEditor(app, cfg, profile, original, query, routes) { if (edit === original) edit = null }
        }
    }
    reset?.let { original ->
        val dismiss = { reset = null }
        DecisionDialog("Reset counter?", error.ifEmpty {
            "Clear usage for “${original.name}” now. Its normal reset date stays the same. Any block from this budget will lift. History stays intact."
        }, "Reset", dismiss, enabled = !resetting) {
            resetting = true
            app.saveBudget(profile.id, original, original.change("reset" to newId()), saved = {
                resetting = false
                if (reset === original) dismiss()
            }, error = { resetting = false; error = it })
        }
    }
}

private val budgetDate = DateTimeFormatter.ofPattern("MMM d, HH:mm")

private fun budgetVolume(bytes: Long, unit: String): String {
    if (unit != "GB" && unit != "MB") return trafficBytes(bytes)
    if (bytes < 1_000) return "$bytes B"
    return when {
        bytes < 1_000_000 -> "%.1f kB".format(bytes / 1_000.0)
        bytes < 1_000_000_000 -> "%.1f MB".format(bytes / 1_000_000.0)
        else -> "%.2f GB".format(bytes / 1_000_000_000.0)
    }
}

@Composable
private fun BudgetCard(
    budget: Doc, profile: Doc, routes: Map<String, String>, record: Doc?, now: Long,
    edit: () -> Unit, reset: () -> Unit, activity: (Long) -> Unit,
) {
    val (start, end) = budget.budgetCycle(now)
    val current = record?.takeIf {
        // A saved count can predate a time zone change. Match the engine’s tolerance on restart.
        val drift = 12 * 3_600_000L
        it.text("reset") == budget.text("reset") && it.optLong("end") > now &&
            it.optLong("start") in (start - drift)..(start + drift)
    }
    val since = (current?.optLong("since") ?: start).coerceIn(start, now)
    val used = current?.optLong("used") ?: 0L
    val limit = budget.getLong("limit")
    val unit = byteAmountUnit(limit)
    fun volume(amount: Long) = budgetVolume(amount, unit)
    val enabled = budget.optBoolean("enabled")
    val warning = budget.optInt("warn")
    val blocks = budget.optBoolean("block")
    val fraction = used.toDouble() / limit
    val percent = if (used >= limit) 100 else (used * 100.0 / limit).toInt().coerceAtMost(99)
    val apps = budget.groupLabel(SharedGroup.APPS, profile).ifBlank { budget.appLabels().ifEmpty { "All apps" } }
    val route = budget.text("route")
    val network = budget.text("network")
    val detail = joinFields(apps, budgetNetworks.getValue(network), routes[route] ?: "Unavailable route")
    fun time(at: Long) = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(budgetDate)
    val colors = MaterialTheme.colorScheme
    val tint = when {
        !enabled -> colors.outline
        used >= limit -> colors.error
        budget.budgetStage(used) > 0 -> colors.tertiary
        else -> colors.primary
    }
    Panel {
        Line(budget.name, detail, onClick = edit) { CompactAction("Edit ${budget.name}", Icons.Outlined.Edit, onClick = edit) }
        Text("${volume(used)} of ${byteAmountLabel(limit)}", style = MaterialTheme.typography.titleLarge)
        LinearProgressIndicator(progress = { fraction.toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), color = tint)
        val remaining = if (used > limit) "${volume(used - limit)} over" else "${volume(limit - used)} left"
        Text(joinFields("$percent% used", remaining), style = MaterialTheme.typography.titleSmall, color = tint)
        val status = when {
            !enabled -> "Disabled"
            used >= limit && blocks -> "Limit reached · Blocks matching traffic when active"
            used >= limit -> "Limit reached"
            else -> joinFields(if (warning > 0) "Warn at $warning%" else "", if (blocks) "Block at limit" else "No automatic block")
        }
        Caption(status)
        Caption("${budgetPeriods.getValue(budget.text("period"))} · Resets ${time(end)}")
        if (since > start) Caption("Counting from ${time(since)}")
        if (enabled && used > 0) {
            val elapsed = now - since
            if (elapsed >= 60_000L) {
                val projection = (used.toDouble() * (end - since) / elapsed).toLong()
                Caption("Projected at reset · ${volume(projection)}")
            } else Caption("Projection available after one minute.")
        }
        if (network == "metered" || route.startsWith("group:")) {
            Caption("History can’t filter by metering or VPN folder.")
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { activity(since) }) { Text("View activity") }
            TextButton(onClick = reset) { Text("Reset counter") }
        }
    }
}
