package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal fun Doc.countryScope(): String {
    val codes = ruleItems(text("countries"))
    return when {
        codes.isEmpty() -> ""
        codes.size > 2 -> "${codes.size} countries"
        else -> codes.joinToString(" or ", transform = ::countryName)
    }
}

@Composable
internal fun RuleCountries(rule: Doc, set: (String, Any) -> Unit) {
    var open by rememberMenuState(false)
    Line("Destination countries", rule.countryScope().ifEmpty { "Any country" }, Icons.Outlined.Public, { open = true })
    if (open) CountryPicker(ruleItems(rule.text("countries")).toSet(), { open = false }) { codes ->
        set("countries", codes.sorted().joinToString(","))
        open = false
    }
}

@Composable
internal fun CountryPicker(
    initial: Set<String>, close: () -> Unit, history: Boolean = false, apply: (Set<String>) -> Unit,
) {
    var selected by remember { mutableStateOf(initial) }
    var query by remember { mutableStateOf("") }
    val labels = remember(LocalConfiguration.current.locales, history) {
        val extras = if (history) listOf(UNKNOWN_COUNTRY, NON_PUBLIC, DNS_ONLY, "") else listOf(UNKNOWN_COUNTRY)
        (extras + countryCodes.sortedBy(::countryName)).associateWith(::countryLabel)
    }
    val options = remember(query, labels) {
        val term = query.trim()
        labels.keys.filter { it.contains(term, true) || labels.getValue(it).contains(term, true) }
    }
    SheetFrame("Destination countries", close, titleAction = {
        TextButton(onClick = { apply(selected) }) { Text("Done") }
    }) {
        Column(Modifier.padding(horizontal = 18.dp)) {
            Field("Search by country or code", query) { query = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (selected.isEmpty()) "No restriction" else "${selected.size} selected", Modifier.weight(1f))
                TextButton(onClick = { selected = emptySet() }, enabled = selected.isNotEmpty()) { Text("Clear") }
            }
            if (!history) HistoryCaption("Matches public destination IPs. DNS lookups and private addresses are excluded.")
            if (options.isEmpty()) Caption("No matches")
        }
        key(query) {
            SheetList {
                items(options, key = { it }) { code ->
                    val checked = code in selected
                    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).toggleable(checked, role = Role.Checkbox) {
                        selected = if (checked) selected - code else selected + code
                    }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Checkbox(checked, null)
                        Text(labels.getValue(code), Modifier.weight(1f))
                        if (code in countryCodes) HistoryCaption(code)
                    }
                }
            }
        }
    }
}
