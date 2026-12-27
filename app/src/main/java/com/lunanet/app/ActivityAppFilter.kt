package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Keep the actions reachable even when the app list or filter form is long.
@Composable
internal fun FilterSheet(
    title: String, close: () -> Unit, visit: SheetVisit? = null, actions: @Composable RowScope.() -> Unit, content: @Composable () -> Unit,
) {
    SheetFrame(title, close, visit) { FilterSheetContent(actions, content) }
}

@Composable
internal fun ColumnScope.FilterSheetContent(actions: @Composable RowScope.() -> Unit, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().weight(1f)) { content() }
    HorizontalDivider()
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = actions)
}

@Composable
internal fun HistoryQuery.appSummary(labels: Map<String, String>): String {
    if (appGroup != null) {
        val group = appGroup.label
        val extra = individualApps.size
        return (if (excludingApps) "Hide " else "Only ") + group +
            when (extra) {
                0 -> ""
                1 -> " + 1 app"
                else -> " + $extra apps"
            }
    }
    if (selectedApps.isEmpty()) return "All apps"
    val names = if (selectedApps.size > 3) "${selectedApps.size} apps" else {
        val titles = mutableListOf<String>()
        for (pkg in selectedApps) titles += labels[pkg] ?: appDisplayName(pkg)
        titles.joinToString()
    }
    return if (excludingApps) "Hide $names" else "Only $names"
}

@Composable
internal fun ActivityGroupPicker(
    selected: ActivityAppGroup?, close: () -> Unit, choose: (ActivityAppGroup?) -> Unit,
) {
    val app = LocalContext.current.applicationContext as NetApplication
    val cfg by app.settings.collectAsStateWithLifecycle()
    val snapshot = cfg
    val only = snapshot?.profiles?.singleOrNull()
    if (only != null) {
        SharedGroupList(app, only, SharedGroup.APPS, close,
            selected?.takeIf { it.profileId == only.id }?.groupId.orEmpty()) { id ->
            if (id.isEmpty()) choose(null)
            else app.settings.value?.activityGroup(only.id, id)?.let(choose)
        }
        return
    }
    val available by key(snapshot) {
        produceState<List<ActivityAppGroup>?>(null) {
            if (snapshot != null) value = withContext(Dispatchers.Default) {
                snapshot.profiles.flatMap { p -> p.rows("appGroups").map { p.activityGroup(it) } }
                    .filter { it.available }.sortedBy { it.name.lowercase() }
            }
        }
    }
    var search by remember { mutableStateOf("") }
    val matches = remember(available, search) {
        val term = search.trim()
        available.orEmpty().filter { it.label.contains(term, true) || it.members.any { pkg -> pkg.contains(term, true) } }
    }
    SheetFrame("App groups", close) {
        SheetList {
            if (selected != null) item { Line("No group", onClick = { choose(null) }) }
            item {
                when {
                    available == null -> DelayedProgress()
                    available.isNullOrEmpty() -> Caption("Create an app group in Rules → Lists & groups → App groups.")
                    else -> {
                        if (available.orEmpty().size > 5 || search.isNotBlank()) {
                            Field("Search groups, profiles or packages", search) { search = it }
                        }
                        if (matches.isEmpty()) Caption("No matches")
                    }
                }
            }
            items(matches) { group ->
                val size = group.members.size
                Line(group.name, joinFields(group.profileName, if (size == 1) "1 app" else "$size apps"),
                    onClick = { choose(group) }, leading = { AppIcon(group.members.first()) }) {
                    RadioButton(group == selected, onClick = null)
                }
            }
        }
    }
}

@Composable
internal fun AppSearch(search: String, update: (String) -> Unit) {
    OutlinedTextField(search, update, Modifier.fillMaxWidth(), singleLine = true,
        label = { Text("Search apps") }, placeholder = { Text("Name or package") },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        trailingIcon = if (search.isEmpty()) null else ({
            IconButton(onClick = { update("") }) { Icon(Icons.Outlined.Close, "Clear app search") }
        }))
}

@Composable
internal fun ActivityAppPicker(
    query: HistoryQuery, labels: Map<String, String>, close: () -> Unit, done: (HistoryQuery) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    var checked by remember { mutableStateOf(query.individualApps) }
    var group by remember { mutableStateOf(query.appGroup) }
    var chooseGroup by rememberMenuState(false)
    var hide by remember { mutableStateOf(query.excludingApps) }
    val installed = rememberInstalledApps()
    val selected = remember(checked, group) { checked + group?.members.orEmpty() }
    // Use all recorded packages, even when other filters have hidden their rows.
    // Keep the order stable as checkboxes are toggled.
    val choices = remember(installed, labels, query.individualApps, group) {
        val initial = query.individualApps + group?.members.orEmpty()
        val recorded = labels.mapNotNull { (pkg, label) -> if (isDeviceLabel(pkg)) null else AppChoice(label, pkg, false) }
            .sortedWith(compareBy({ it.pkg !in initial }, { it.pkg.isEmpty() }, { it.label.lowercase() }, { it.pkg }))
        val others = installed.orEmpty().filterNot { it.pkg in labels }.sortedBy { it.pkg !in initial }
        val missing = initial - labels.keys - others.map { it.pkg }.toSet()
        listOf("In activity" to recorded, "Other apps" to
            (missing.map { AppChoice(HistoryField.APP.display(it, labels), it, false) } + others))
    }
    val term = search.trim()
    val groups = remember(choices, term) {
        choices.map { (title, apps) ->
            title to apps.filter { it.label.contains(term, true) || it.pkg.contains(term, true) }
        }.filter { it.second.isNotEmpty() }
    }
    FilterSheet("Filter by app", close, actions = {
        TextButton(onClick = { checked = emptySet(); group = null }, enabled = checked.isNotEmpty() || group != null) { Text("Clear") }
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            if (selected.isNotEmpty()) HistoryCaption("${selected.size} selected")
        }
        Button(onClick = { done(query.withApps(checked, hide, group)) }, enabled = group?.available != false) { Text("Done") }
    }) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.padding(horizontal = 18.dp)) {
                AppSearch(search) { search = it }
                Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!hide, { hide = false }, label = { Text("Show only") })
                    FilterChip(hide, { hide = true }, label = { Text("Hide") })
                }
                if (installed == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (groups.isEmpty()) Caption("No matching apps")
            }
            key(term) {
                SheetList {
                    item {
                        Line("App group", group?.label ?: "None", Icons.Outlined.Apps, { chooseGroup = true })
                    }
                    for ((title, choices) in groups) {
                        if (groups.size > 1) item { Section(title) }
                        items(choices, key = { it.pkg }) { app ->
                            val included = app.pkg in group?.members.orEmpty() && app.pkg !in checked
                            val active = app.pkg in selected
                            Row(Modifier.fillMaxWidth().heightIn(min = 58.dp)
                                .toggleable(active, enabled = !included, role = Role.Checkbox) { on ->
                                    checked = if (on) checked + app.pkg else checked - app.pkg
                                }.padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                AppIcon(app.pkg)
                                Column(Modifier.weight(1f)) {
                                    Text(app.label, style = MaterialTheme.typography.bodyLarge)
                                    if (included) HistoryCaption("In ${group?.name}")
                                    if (app.pkg.isNotEmpty() && app.pkg != app.label) HistoryCaption(app.pkg)
                                }
                                Checkbox(active, onCheckedChange = null, enabled = !included)
                            }
                        }
                    }
                }
            }
        }
    }
    if (chooseGroup) ActivityGroupPicker(group, close = { chooseGroup = false }) {
        group = it
        chooseGroup = false
    }
}
