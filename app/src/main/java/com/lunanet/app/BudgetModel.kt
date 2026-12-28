package com.lunanet.app

import org.json.JSONArray

internal const val BUDGETS = "budgets"
internal val budgetNetworks = mapOf(
    "" to "All networks", "mobile" to "Mobile data", "wifi" to "Wi-Fi", "metered" to "Metered networks",
)
internal val budgetPeriods = mapOf("day" to "Daily", "week" to "Weekly", "month" to "Monthly")

internal fun Doc.budget(id: String) = if (id.isEmpty()) null else rows(BUDGETS).find { it.id == id }
internal fun Doc.budgetUses(id: String) = rows("rules").filter { it.text("budgetId") == id }
internal fun budgetPhrase(name: String) = "Budget exhausted · $name"

internal fun Doc.budgetFieldsProblem(groups: Set<String>): String? {
    for (key in keys()) {
        val value = get(key)
        val valid = when (key) {
            "id", "name", "apps", "appGroup", "network", "route", "period", "reset" -> value is String
            "day", "warn" -> value is Int
            "limit" -> value is Int || value is Long
            "block", "enabled" -> value is Boolean
            else -> false
        }
        if (!valid) return "Check the data budget settings."
    }
    val routeProblem = text("route").trafficRouteProblem()
    val group = text("appGroup")
    val day = optInt("day")
    return when {
        name.isBlank() || name != name.trim() -> "Enter a budget name."
        !id.trafficUuid() || has("reset") && !text("reset").trafficUuid() -> "Invalid data budget ID."
        !has("enabled") || !has("block") -> "Choose what happens at the limit."
        text("apps").isNotEmpty() && group.isNotEmpty() -> "Choose individual apps or one app group."
        text("apps").isNotEmpty() && packages().isEmpty() -> "Choose at least one app."
        group.isNotEmpty() && (!group.trafficUuid() || group !in groups) -> "Choose an available app group."
        text("network") !in budgetNetworks -> "Choose a network type."
        routeProblem != null -> routeProblem
        text("period") !in budgetPeriods -> "Choose a reset period."
        text("period") == "day" && has("day") && day != 1 -> "Check the daily reset."
        text("period") == "week" && day !in 1..7 -> "Choose a day of the week."
        text("period") == "month" && day !in 1..31 -> "Enter a day from 1 to 31."
        optLong("limit") < 1 -> "Enter a limit of at least one byte."
        optInt("warn", -1) !in 0..99 -> "Choose a warning from 1% to 99% or turn it off."
        else -> null
    }
}

internal fun Doc.budgetProblem(budget: Doc): String? {
    if (rows(BUDGETS).any { it.id != budget.id && it.name.equals(budget.name, true) })
        return "That budget name is taken."
    return budget.budgetFieldsProblem(rows("appGroups").mapTo(hashSetOf()) { it.id })
}

internal fun Doc.refreshBudgetName(before: Doc, after: Doc): Doc {
    if (text("budgetId") != before.id || !optBoolean("generatedName") || before.name == after.name) return this
    val token = budgetPhrase(before.name)
    val index = name.lastIndexOf(token)
    if (index < 0) return this
    return change("name" to name.replaceRange(index, index + token.length, budgetPhrase(after.name)))
}

internal fun Doc.changedBudgetPeriod(old: Doc?) = old != null &&
    (old.text("period") != text("period") || old.optInt("day", 1) != optInt("day", 1))

// Two schedules can start on the same date, for example billing days 30 and
// 31 in February. The counter needs an explicit reset even in that case.
private fun Doc.withBudgetReset(old: Doc?, restoring: Boolean): Doc {
    val reset = when {
        !restoring && has("reset") && text("reset") != old?.text("reset") -> text("reset")
        changedBudgetPeriod(old) -> newId()
        else -> old?.opt("reset")
    }
    return if (reset == opt("reset")) this else change("reset" to reset)
}

internal fun Doc.withBudget(budget: Doc): Doc {
    budgetProblem(budget)?.let { throw InvalidSettings(it) }
    val before = this.budget(budget.id)
    val updated = budget.withBudgetReset(before, restoring = false)
    val saved = replace(BUDGETS, updated)
    if (before == null || before.name == updated.name || !has("rules")) return saved
    return saved.change("rules" to JSONArray(rows("rules").map { it.refreshBudgetName(before, updated) }))
}

internal fun Doc.removeBudget(id: String): Doc {
    if (budgetUses(id).isNotEmpty()) throw InvalidSettings("Remove this budget from rules before deleting it.")
    val remaining = rows(BUDGETS).filterNot { it.id == id }
    return change(BUDGETS to remaining.takeIf { it.isNotEmpty() }?.let { JSONArray(it) })
}

// A manual reset belongs to this installation and profile. Restoring a
// definition must never undo a reset or trigger one on a different phone.
internal fun Doc.withLocalBudgetResets(local: Doc? = null): Doc {
    if (!has(BUDGETS)) return this
    val budgets = rows(BUDGETS)
    val previous = local?.rows(BUDGETS).orEmpty().associateBy { it.id }
    if (previous.isEmpty() && budgets.none { it.has("reset") }) return this
    return change(BUDGETS to JSONArray(budgets.map { it.withBudgetReset(previous[it.id], restoring = true) }))
}
