package com.lunanet.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun RuleAppPicker(
    app: NetApplication, initial: List<String>, close: () -> Unit, includeLuna: Boolean = false, choose: (List<String>) -> Unit,
) {
    val installed = rememberInstalledApps(app, includeLuna)
    val original = remember(initial) { initial.toSet() }
    var selected by remember(original) { mutableStateOf(original) }
    var selectedOnly by remember { mutableStateOf(false) }
    var showPackages by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }

    // Keep the list stable while selecting. Manually entered packages can be absent from Android's list.
    val choices = remember(installed, original) {
        val byPackage = installed.orEmpty().associateBy { it.pkg }
        original.map { pkg ->
            byPackage[pkg] ?: AppChoice(if (pkg == "?") "Unknown apps" else pkg, pkg, false)
        } + byPackage.values.filterNot { it.pkg in original }
    }
    val duplicates = remember(choices) { choices.groupingBy { it.label }.eachCount().filterValues { it > 1 }.keys }
    val term = search.trim()
    val matches = remember(choices, term) {
        if (term.isEmpty()) choices else choices.filter { it.label.contains(term, true) || it.pkg.contains(term, true) }
    }
    val visible = if (selectedOnly) matches.filter { it.pkg in selected } else matches
    FilterSheet("Choose apps", close, actions = {
        FlowRow(Modifier.weight(1f)) {
            if (!selectedOnly) TextButton(
                enabled = installed != null && matches.any { it.pkg !in selected },
                onClick = { selected = selected + matches.map { it.pkg } },
            ) { Text(if (term.isEmpty()) "Select all" else "Select matches") }
            TextButton(
                enabled = matches.any { it.pkg in selected },
                onClick = { selected = selected - matches.map { it.pkg }.toSet() },
            ) { Text(if (term.isEmpty()) "Clear" else "Clear matches") }
        }
        Button(onClick = { choose(selected.toList()) }) { Text("Done") }
    }) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.padding(horizontal = 18.dp)) {
                AppSearch(search) { search = it }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selectedOnly, { selectedOnly = !selectedOnly },
                        label = { Text("Selected (${selected.size})") })
                    FilterChip(showPackages, { showPackages = !showPackages }, label = { Text("Show package names") })
                }
                if (installed == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (visible.isEmpty()) Caption(when {
                    !selectedOnly -> "No matching apps"
                    selected.isEmpty() -> "No apps selected"
                    else -> "No selected apps match"
                })
            }
            key(term, selectedOnly) {
                SheetList {
                    items(visible, key = { it.pkg }) { item ->
                        val checked = item.pkg in selected
                        Row(Modifier.fillMaxWidth().heightIn(min = 58.dp)
                            .toggleable(checked, role = Role.Checkbox) { on ->
                                selected = if (on) selected + item.pkg else selected - item.pkg
                            }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            AppIcon(item.pkg)
                            Column(Modifier.weight(1f)) {
                                Text(item.label, style = MaterialTheme.typography.bodyLarge)
                                if (item.pkg != item.label && (showPackages || item.label in duplicates ||
                                        !item.label.contains(term, true))) Caption(item.pkg)
                            }
                            Checkbox(checked, onCheckedChange = null)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AppPicker(app: NetApplication, close: () -> Unit, choose: (String) -> Unit) {
    val apps = rememberInstalledApps(app)
    SheetFrame("Choose an app", close) {
        var query by remember { mutableStateOf("") }
        var details by remember { mutableStateOf(false) }
        val duplicates = remember(apps) { apps.orEmpty().groupingBy { it.label }.eachCount().filterValues { it > 1 }.keys }
        val matches = remember(apps, query) {
            apps?.filter { it.label.contains(query, true) || it.pkg.contains(query, true) }
        }
        Column(Modifier.padding(horizontal = 18.dp)) {
            AppSearch(query) { query = it }
            FilterChip(selected = details, onClick = { details = !details }, label = { Text("Show package names") })
            if (matches == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (matches.isEmpty()) Caption("No matching apps")
        }
        if (matches != null) key(query) {
            SheetList {
                items(matches, key = { it.pkg }) { item ->
                    val showPackage = details || item.label in duplicates || !item.label.contains(query, true)
                    Row(Modifier.fillMaxWidth().clickable { choose(item.pkg) }.heightIn(min = 58.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AppIcon(item.pkg)
                        Column(Modifier.weight(1f)) {
                            Text(item.label, style = MaterialTheme.typography.bodyLarge)
                            if (showPackage) Caption(item.pkg)
                        }
                    }
                }
            }
        }
    }
}
