package com.lunanet.app

import androidx.compose.runtime.*

internal val trafficConditionFields = listOf("trafficMetric", "trafficWindow", "trafficNetwork", "trafficLimit")

private val metrics = mapOf("" to "No threshold", "upload" to "Upload", "download" to "Download",
    "bytes" to "Total data", "connections" to "Connections")
private val windows = mapOf("minute" to "Last minute", "hour" to "Last hour", "day" to "Last 24 hours", "today" to "Today")

private fun String.counter() = takeIf { all { c -> c in '0'..'9' } }?.toLongOrNull()

internal fun Doc.trafficConditionProblem(): String? {
    val metric = text("trafficMetric")
    return when {
        keys().asSequence().any {
            it.startsWith("traffic", true) && it != "trafficPriority" && (it !in trafficConditionFields || opt(it) !is String)
        } ->
            "Invalid app traffic condition."
        metric.isEmpty() && trafficConditionFields.all { text(it).isEmpty() } -> null
        metric.isEmpty() || metric !in metrics -> "Choose which app traffic to count."
        text("trafficWindow") !in windows -> "Choose a time period for app traffic."
        text("trafficNetwork") !in budgetNetworks -> "Choose which networks to count."
        (text("trafficLimit").counter() ?: 0L) <= 0L -> "Enter a positive traffic threshold within range."
        else -> null
    }
}

internal fun Doc.withTrafficMetric(metric: String): Doc {
    if (metric.isEmpty()) return change("trafficMetric" to null, "trafficLimit" to null,
        "trafficWindow" to null, "trafficNetwork" to null)
    val count = metric == "connections"
    val sameUnit = count == (text("trafficMetric") == "connections")
    return change("trafficMetric" to metric, "trafficLimit" to opt("trafficLimit").takeIf { sameUnit },
        "trafficWindow" to text("trafficWindow").ifEmpty { if (count) "minute" else "hour" })
}

private fun String.amountLabel(value: Long) = if (this == "connections") value.toString() else byteAmountLabel(value)

internal fun Doc.trafficSummary(): String {
    val metric = text("trafficMetric")
    if (metric.isEmpty()) return ""
    val limit = text("trafficLimit").counter()?.let { " ≥ ${metric.amountLabel(it)}" }.orEmpty()
    val network = text("trafficNetwork").takeIf { it.isNotEmpty() }?.let { budgetNetworks[it] }
    return listOfNotNull((metrics[metric] ?: metric) + limit, windows[text("trafficWindow")], network?.let { "Counted on $it" })
        .joinToString(" · ")
}

internal fun Doc.usageConditionSummary(profile: Doc) = buildList {
    trafficSummary().takeIf(String::isNotEmpty)?.let(::add)
    val id = text("budgetId")
    if (id.isNotEmpty()) add(profile.budget(id)?.let { budgetPhrase(it.name) } ?: "Missing budget")
}.joinToString(" · ")

@Composable
internal fun TrafficConditions(
    app: NetApplication, cfg: Doc, profile: Doc, draft: Doc, amount: TrafficAmount, update: (Doc) -> Unit,
) {
    Disclosure("App traffic and budgets", draft.usageConditionSummary(profile).ifEmpty {
        "Data transferred, connections opened or a budget exhausted"
    }) {
        val metric = draft.text("trafficMetric")
        Pick("Count per app", metric, metrics) {
            if (it.isEmpty() || it == "connections") amount.clear()
            update(draft.withTrafficMetric(it))
        }
        if (metric.isNotEmpty()) {
            if (metric == "connections") NumberField("Minimum connections", draft.text("trafficLimit")) {
                update(draft.change("trafficLimit" to it))
            } else amount.Fields("At least") { update(draft.change("trafficLimit" to it)) }
            Pick("Time period", draft.text("trafficWindow"), windows) { update(draft.change("trafficWindow" to it)) }
            Pick("Count traffic on", draft.text("trafficNetwork"), budgetNetworks) {
                update(draft.change("trafficNetwork" to it.ifEmpty { null }))
            }
            Line("How Luna counts", "For each identified app while this profile is active, even with History off.") {
                HelpButton("How app traffic works") {
                    Line("When the rule applies", "Luna checks new requests after the app reaches the threshold. Existing transfers can continue.")
                    Line("What counts", "Counting starts when Luna monitors this app and period. Connections include opened TCP and UDP flows, excluding DNS lookups. Uploads and downloads include forwarded data and upstream DNS traffic.")
                    Line("Time periods", "Today starts at local midnight. Rolling totals use one-second intervals for the last minute, one-minute intervals for the last hour and 15-minute intervals for the last 24 hours.")
                    Line("Networks", "“Count traffic on” filters the usage total. Use Network above to limit where the rule applies.")
                    Line("Unknown app", "If Luna can’t identify the app, it blocks matching traffic.")
                }
            }
        }
        BudgetCondition(app, cfg, profile, draft.text("budgetId")) {
            update(draft.change("budgetId" to it.ifEmpty { null }))
        }
    }
}

@Composable
private fun BudgetCondition(app: NetApplication, cfg: Doc, profile: Doc, id: String, choose: (String) -> Unit) {
    var creating by rememberMenuState<Doc?>(null, profile.id)
    val options = remember(profile) {
        buildMap {
            put("", "No budget condition")
            put("new", "New budget")
            for (budget in profile.rows(BUDGETS)) put(budget.id, budget.name)
        }
    }
    Pick("Budget exhausted", id, options, hint = "Manage budgets in Activity → Data usage → Data budgets.") {
        if (it == "new") creating = doc("id" to newId()) else choose(it)
    }
    profile.budget(id)?.let { budget ->
        if (!budget.optBoolean("enabled")) RuleWarning("This budget is off. The condition can’t match until you turn it on.")
        else {
            Caption("Uses the whole budget, even if the rule targets other apps.")
            if (budget.optBoolean("block")) Caption("This budget also blocks traffic within its scope at the limit.")
        }
    }
    creating?.let { original ->
        key(original) {
            BudgetEditor(app, cfg, profile, original, onSaved = { if (creating === original) choose(original.id) }) {
                if (creating === original) creating = null
            }
        }
    }
}

@Composable
internal fun TrafficTestFields(profile: Doc, packet: Doc, amount: TrafficAmount, update: (Doc) -> Unit) {
    val active = remember(profile) { profile.rows("rules").filter { it.optBoolean("enabled") }.map { it.text("trafficMetric") }.toSet() }
    val data = active.any { it.isNotEmpty() && it != "connections" } || packet.has("trafficValue") || amount.invalid
    val count = "connections" in active || packet.has("trafficConnections")
    val budget = profile.rows(BUDGETS).any { it.optBoolean("enabled") } || packet.has("budgetSpent")
    if (!data && !count && !budget) return
    Disclosure("App traffic and budgets", "Use current totals or enter test values") {
        if (data || count) {
            if (data) amount.Fields("Data per app") { update(packet.change("trafficValue" to it)) }
            if (count) NumberField("Connections opened", packet.text("trafficConnections")) {
                update(packet.change("trafficConnections" to it.ifEmpty { null }))
            }
            Caption("Leave blank for current totals. Each value applies to every time period and network." +
                if (data) " Upload, download and total data rules all use the same test amount." else "")
        }
        if (budget) Pick("All enabled budgets", packet.text("budgetSpent"), mapOf(
            "" to "Current status", "true" to "Exhausted", "false" to "Below limit"
        )) { update(packet.change("budgetSpent" to it.toBooleanStrictOrNull())) }
        Caption("When this profile is off, Luna uses its latest saved totals. Enter test values for missing readings.")
    }
}

internal fun Doc?.budgetBlockExplanation(): String {
    val name = this?.text("budgetName").orEmpty()
    val budget = if (name.isEmpty()) "a data budget" else "the data budget “$name”"
    if (this?.optBoolean("budgetBlocked") == true && !optBoolean("budgetSpent", true))
        return "There wasn’t enough data left in $budget for this transfer."
    return if (name.isEmpty()) "A data budget reached its limit." else "The data budget “$name” reached its limit."
}

internal fun Doc.usageDetails(): List<Pair<String, String>> = buildList {
    val metric = text("trafficMetric")
    if (metric.isNotEmpty() && has("trafficValue")) {
        add("App traffic rule" to joinFields(text("trafficRule"), trafficSummary()))
        add("At rule check" to metric.amountLabel(optLong("trafficValue")))
    }
    val budget = text("budgetName")
    if (budget.isNotEmpty()) {
        val value = if (has("budgetUsed") && optLong("budgetLimit") > 0)
            byteAmountLabel(optLong("budgetUsed")) + " of " + byteAmountLabel(optLong("budgetLimit")) else ""
        val status = when {
            optBoolean("budgetBlocked") && !optBoolean("budgetSpent", true) -> "Insufficient allowance"
            optBoolean("budgetBlocked") -> "Blocked at limit"
            optBoolean("budgetSpent") -> "Exhausted"
            else -> ""
        }
        add("Data budget" to joinFields(budget, value, status))
    }
}
