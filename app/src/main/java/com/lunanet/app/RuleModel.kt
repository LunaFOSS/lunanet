package com.lunanet.app

internal fun newRule() = doc("id" to newId(), "enabled" to true, "route" to "block")

internal class RuleDraft(val rule: Doc, val source: HistoryEntry? = null)

internal fun Doc.packages(): List<String> = ruleItems(text("apps"))

private val targetFields = listOf("apps", "domains", "ips", "destinationGroup")
internal val ruleTargetFields = targetFields + listOf("appGroup", "category", "company", "countries", "operators", "asns")
internal val ruleConditionFields = listOf("network", "ssid", "phase", "hours", "protocol", "ports",
    "serviceGroup", "networkGroup", "trustedNetwork", "schedule") + stateConditionFields
private val ruleFields = ruleTargetFields + ruleConditionFields
internal val connectionTasks = setOf("route", "targets")
internal val appTasks = setOf("app", "route")

internal fun Doc.targetCount() = targetFields.count { text(it).isNotBlank() || it == "apps" && text("appGroup").isNotEmpty() }
// Only new routing drafts lack an action. An explicit empty route means DNS only.
internal fun Doc.needsAction() = text("task") in connectionTasks && isNull("route")

internal fun Doc.hasRuleScope() = ruleFields.any { text(it).isNotBlank() }

internal fun Doc.ruleProblem(allTraffic: Boolean): String? = when {
    text("task") in appTasks && packages().isEmpty() && text("appGroup").isEmpty() -> "Choose at least one app."
    text("task") == "site" && text("domains").isBlank() -> "Enter a website name."
    text("task") == "ip" && text("ips").isBlank() -> "Enter an IP address, range or subnet."
    text("task") == "category" && !hasDomainScope() -> "Choose a domain category or company."
    text("task") == "country" && text("countries").isBlank() -> "Choose at least one country."
    text("task") == "targets" && ruleTargetFields.none { text(it).isNotBlank() } -> "Choose an app or destination."
    !validNetworkNumbers() -> "Enter a network number such as AS13335 or ? for unknown."
    needsAction() -> "Choose a connection."
    (hasOperatorScope() || text("countries").isNotBlank()) &&
        (text("route").isEmpty() || text("dns").isNotBlank() || text("resolver").isNotBlank()) -> {
        val type = if (hasOperatorScope()) "Network operator" else "Country"
        "$type rules apply to connections. Set DNS in a separate rule."
    }
    RuleList.entries.any { text(it.field).isNotBlank() && text(it.field).all { c -> c.isWhitespace() || c == ',' } } ->
        "Enter an item or clear the empty list."
    localAnswer -> localAnswerProblem()
    text("route").isEmpty() && text("dns").isEmpty() && text("resolver").isEmpty() -> "Choose how to handle DNS lookups."
    !hasRuleScope() && !allTraffic -> "Choose an app, website or condition, or select all traffic."
    else -> null
}

internal fun Doc.preparedRule(autoName: String): Doc {
    val saved = change(
        "task" to null,
        "name" to name.trim().ifBlank { autoName },
        "generatedName" to name.isBlank(),
        "countries" to text("countries").ifBlank { null },
        "destinationGroup" to text("destinationGroup").ifBlank { null },
        "operators" to operatorNames().joinToString("\n").ifEmpty { null },
        "asns" to networkNumbers().joinToString(",").ifEmpty { null },
        "description" to text("description").trim().ifEmpty { null },
        "exceptDomains" to ruleItems(text("exceptDomains")).joinToString(", ").takeIf {
            hasDomainScope() && it.isNotEmpty()
        },
        "stop" to text("stop").ifEmpty { null },
        "answer" to if (localAnswer) ruleItems(text("answer")).joinToString() else null,
        "dnsNoFallback" to true.takeIf { optBoolean("dnsNoFallback") && !localAnswer && text("dns") != "block" &&
            (text("dns").isNotBlank() || text("resolver").isNotBlank()) },
        "matchAnyTarget" to (targetCount() > 1 && optBoolean("matchAnyTarget")))
    for (kind in RuleList.entries) {
        if (!saved.has(kind.field)) continue
        val entries = ruleItems(saved.text(kind.field))
        val names = kind == RuleList.SITES && text("task") == LOCAL_ANSWER
        saved.put(kind.field, if (names) entries.map(::exactAnswerName).distinct().joinToString() else entries.joinToString())
    }
    return saved
}
