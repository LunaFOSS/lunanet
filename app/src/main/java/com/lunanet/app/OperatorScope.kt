package com.lunanet.app

import androidx.compose.runtime.Composable

internal fun Doc.hasOperatorScope() = text("operators").isNotBlank() || text("asns").isNotBlank()

internal fun Doc.needsOperators() = rows("rules").any { it.optBoolean("enabled") && it.hasOperatorScope() } ||
    interactive.let { it.text("mode") in setOf("ask", "block") || it.rows("watches").isNotEmpty() }

internal fun Doc.operatorNames() = text("operators").lineSequence().map(String::trim).filter(String::isNotEmpty)
    .distinctBy { it.lowercase() }.toList()

internal fun Doc.networkNumbers() = ruleItems(text("asns")).map {
    val value = it.uppercase().removePrefix("AS")
    if (value.all { c -> c in '0'..'9' }) value.toUIntOrNull()?.toString() ?: it else it
}.distinct()

internal fun Doc.validNetworkNumbers() = text("asns").isBlank() || networkNumbers().let { values ->
    values.isNotEmpty() && values.all { it == "?" || it.all { c -> c in '0'..'9' } && it.toUIntOrNull()?.let { id -> id > 0u } == true }
}

private fun operatorLabel(value: String) = if (value == "?") "Unknown operator" else value
private fun asnLabel(value: String) = when (value) {
    "" -> ""
    "?" -> "Unknown AS number"
    else -> "AS$value"
}

internal fun Doc.ruleOperatorLabel() = joinFields(operatorLabel(text("operator")), asnLabel(text("asn")))

internal fun Doc.operatorScope(): String {
    val names = operatorNames()
    val numbers = networkNumbers()
    return joinFields(
        if (names.size > 1) "${names.size} operators" else operatorLabel(names.firstOrNull().orEmpty()),
        if (numbers.size > 1) "${numbers.size} AS numbers" else asnLabel(numbers.firstOrNull().orEmpty()),
    )
}

@Composable
internal fun OperatorScopeFields(draft: Doc, onChange: (Doc) -> Unit) {
    Disclosure("Destination network operator", draft.operatorScope().ifBlank { "Name or AS number" }) {
        Field("Operator names", draft.text("operators"), 4, placeholder = "e.g. Cloudflare, Inc.") {
            onChange(draft.change("operators" to it))
        }
        Caption("One exact name per line. Capitalization doesn’t matter.")
        Field("AS numbers", draft.text("asns"), 3, placeholder = "e.g. AS13335, 15169") {
            onChange(draft.change("asns" to it))
        }
        Caption("Use ? for unknown. If both lists have entries, both must match. Applies to public IPs, excluding DNS lookups.")
    }
}
