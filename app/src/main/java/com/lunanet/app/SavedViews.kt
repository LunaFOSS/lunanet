package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

@Composable
internal fun rememberSavedActivityViews(app: NetApplication): List<SavedActivityView> {
    val cfg by app.settings.collectAsStateWithLifecycle()
    val snapshot = cfg
    val inputs = remember(snapshot) { snapshot?.activityViewInputs() }
    val saved by produceState<List<SavedActivityView>>(emptyList(), inputs) {
        value = withContext(Dispatchers.Default) { snapshot?.activityViews().orEmpty() }
    }
    return saved
}

private fun HistoryQuery.automaticIcon() = selectedApps.firstOrNull()
    ?.takeUnless { excludingApps || it.isEmpty() }?.let { RuleIcon.App(it) }

@Composable
internal fun SavedViewIcon(view: SavedActivityView, size: Dp = 28.dp) {
    val icon = view.icon.customIcon() ?: view.query.automaticIcon()
    if (icon != null) RuleIconImage(icon, size)
    else Icon(if (view.source == HistorySource.EVENTS) Icons.AutoMirrored.Outlined.ViewList else Icons.Outlined.BarChart,
        null, Modifier.size(size), tint = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun PinnedViews(saved: List<SavedActivityView>, view: HistoryView, navigation: HistoryNavigation) {
    val active = view.savedId
    val shown = remember(saved, active, view.filtering) {
        saved.filter { it.id == active || it.pinned && !view.filtering }.sortedByDescending { it.id == active }
    }
    if (shown.isEmpty()) return
    key(active) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val chipWidth = maxWidth
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(shown, key = { it.id }) { item ->
                    val current = item.id == active
                    FilterChip(selected = current, modifier = Modifier.widthIn(max = chipWidth),
                        onClick = { if (current) navigation.exitSaved() else navigation.openSaved(item) },
                        leadingIcon = { SavedViewIcon(item, 18.dp) },
                        trailingIcon = if (current) ({
                            Icon(Icons.Outlined.Close, "Exit saved view", Modifier.size(18.dp))
                        }) else null,
                        label = {
                            Row {
                                Text(item.name, Modifier.weight(1f, fill = false).widthIn(max = 180.dp),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (current && item.query != view.query) Text(" · Edited")
                            }
                        })
                }
            }
        }
    }
}

private data class EditView(val expected: SavedActivityView?, val initial: SavedActivityView)

internal fun HistoryQuery.viewFilters(labels: Map<String, String>): String {
    val summary = if (individualApps.size > 3) {
        val apps = joinFields(appGroup?.label.orEmpty(), "${individualApps.size} apps")
        joinFields(if (excludingApps) "Hide $apps" else apps, withApps(emptySet()).reportScope(labels))
    } else reportScope(labels)
    return joinFields(search.takeIf { it.isNotBlank() }?.let { "“$it”" }.orEmpty(), summary)
}

private fun ActivityAlert.label(): String {
    if (!enabled) return "Alert off"
    val amount = when {
        kind.isBytes -> trafficBytes(threshold)
        kind.isThreshold -> threshold.toString()
        else -> ""
    }
    return joinFields(kind.title, amount, if (perApp) "Per app" else "")
}

@Composable
internal fun SavedViews(
    app: NetApplication, saved: List<SavedActivityView>, view: HistoryView, navigation: HistoryNavigation,
    state: HistoryState, running: Boolean, labels: Map<String, String>, trackers: ActivityTrackers, close: () -> Unit,
) {
    var editing by rememberMenuState<EditView?>(null)
    var deleting by rememberMenuState<SavedActivityView?>(null)
    var statistics by rememberMenuState<SavedActivityView?>(null)
    var alerts by rememberMenuState<SavedActivityView?>(null)
    var history by rememberMenuState(false)
    var search by remember { mutableStateOf("") }
    val current = saved.firstOrNull { it.id == view.savedId }
    val source = navigation.source
    val matching = remember(saved, search) {
        saved.filter { it.name.contains(search.trim(), ignoreCase = true) }.sortedByDescending { it.pinned }
    }
    val firstUnpinned = matching.indexOfFirst { !it.pinned }
    SheetFrame("Saved views", close) {
        SheetList {
            item {
                Panel {
                    if (current != null) {
                        Line("Exit saved view", "Return to the default ${source.title} view", Icons.Outlined.Close, {
                            close()
                            navigation.exitSaved()
                        })
                    }
                    Line("Save current view", joinFields(source.title, view.query.period.title), Icons.Outlined.Save, {
                        editing = EditView(null, SavedActivityView(newId(), "", source, view.query))
                    }, description = view.query.viewFilters(labels))
                    if (current != null && current.query != view.query) {
                        Line("Update ${current.name}", "Use current filters and sorting", Icons.Outlined.Edit, {
                            editing = EditView(current, current.copy(query = view.query))
                        })
                    }
                    Line("Alert history", icon = Icons.Outlined.Notifications, onClick = { history = true })
                }
                if (saved.isEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Caption("Save a view to reuse its filters, see statistics or set up alerts.")
                }
                if (saved.size > 8 || search.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    SearchField("Search saved views", search) { search = it }
                    if (matching.isEmpty()) Caption("No matching views")
                }
            }
            items(matching, key = { it.id }) { item ->
                if (item.pinned && matching.first() == item) Section("Pinned")
                if (firstUnpinned > 0 && matching[firstUnpinned] == item) Section("Other views")
                SavedViewRow(item, labels, open = {
                    close()
                    if (current != item || view.query != item.query) navigation.openSaved(item)
                }, stats = { statistics = item }, alerts = { alerts = item }) {
                    ViewMenu(item, edit = { editing = EditView(item, item) }, pin = {
                        app.save { it.updateActivityView(item, item.copy(pinned = !item.pinned)) }
                    }, replace = if (item.source != source || item.query == view.query) null else ({
                        editing = EditView(item, item.copy(query = view.query))
                    }), delete = { deleting = item })
                }
                HorizontalDivider()
            }
        }
    }
    editing?.let { edit ->
        key(edit) {
            SavedViewEditor(app, edit, saved, source, state, running, labels, trackers, close = { editing = null }) { next ->
                if (edit.expected != edit.initial || view.savedId == next.id && view.query == edit.initial.query) {
                    view.reset(next.query, next.id)
                }
                editing = null
            }
        }
    }
    deleting?.let { item ->
        HistoryConfirm("Delete ${item.name}?", "Delete", { deleting = null }, extra = {
            Text("This removes the view and its alerts. Activity records are kept.")
        }) {
            deleting = null
            app.save(onSaved = { navigation.forgetSaved(item.id) }) { it.updateActivityView(item, null) }
        }
    }
    statistics?.let { item ->
        ActivityViewStats(app, item, close = { statistics = null }) { query ->
            close()
            navigation.openQuery(item.source, query)
        }
    }
    alerts?.let { item -> ActivityAlertEditor(app, item, labels) { alerts = null } }
    if (history) ActivityAlertHistory(app, close = { history = false }, open = navigation::openEvent)
}

@Composable
private fun SavedViewRow(
    item: SavedActivityView, labels: Map<String, String>, open: () -> Unit, stats: () -> Unit, alerts: () -> Unit,
    menu: @Composable () -> Unit,
) {
    val alert = item.alert
    val filters = remember(item.query, labels) { item.query.viewFilters(labels) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 192.dp + 128.dp * LocalDensity.current.fontScale
        val actions: @Composable () -> Unit = {
            Row(horizontalArrangement = Arrangement.End) {
                CompactAction("Statistics for ${item.name}", Icons.Outlined.BarChart, onClick = stats)
                val alertIcon = when (alert?.enabled) {
                    true -> Icons.Outlined.NotificationsActive
                    false -> Icons.Outlined.NotificationsOff
                    null -> Icons.Outlined.AddAlert
                }
                CompactAction("Alerts for ${item.name}", alertIcon, active = alert?.enabled == true, onClick = alerts)
                menu()
            }
        }
        Column {
            Line(item.name, joinFields(item.source.title, item.query.period.title), leading = { SavedViewIcon(item) },
                description = joinFields(alert?.label().orEmpty(), filters),
                onClick = open, action = if (stacked) null else actions)
            if (stacked) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { actions() }
        }
    }
}

@Composable
private fun ViewMenu(
    item: SavedActivityView, edit: () -> Unit, pin: () -> Unit, replace: (() -> Unit)?, delete: () -> Unit,
) {
    var open by rememberMenuState(false)
    Box {
        CompactAction("Options for ${item.name}", Icons.Outlined.MoreVert) { open = true }
        if (open) DialogBack { open = false }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem({ Text("Edit view") }, { open = false; edit() }, leadingIcon = { Icon(Icons.Outlined.Edit, null) })
            DropdownMenuItem({ Text(if (item.pinned) "Unpin from Activity" else "Pin to Activity") },
                { open = false; pin() }, leadingIcon = { Icon(Icons.Outlined.PushPin, null) })
            if (replace != null) DropdownMenuItem({ Text("Use current filters and sorting") },
                { open = false; replace() }, leadingIcon = { Icon(Icons.Outlined.Tune, null) })
            DropdownMenuItem({ Text("Delete view") }, { open = false; delete() }, leadingIcon = { Icon(Icons.Outlined.Delete, null) })
        }
    }
}

@Composable
private fun SavedViewEditor(
    app: NetApplication, edit: EditView, saved: List<SavedActivityView>, source: HistorySource, state: HistoryState,
    running: Boolean, labels: Map<String, String>, trackers: ActivityTrackers, close: () -> Unit,
    done: (SavedActivityView) -> Unit,
) {
    var draft by remember(edit) { mutableStateOf(edit.initial) }
    var filters by rememberMenuState<ActivityFilterDraft?>(null)
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val query = draft.query
    Sheet(if (edit.expected == null) "New view" else "Edit view", close) {
        Field("View name", draft.name) { draft = draft.copy(name = it) }
        IconField(app, draft.id, "View icon", "Choose a view icon", draft.icon.customIcon(), query.automaticIcon()) {
            draft = draft.copy(icon = it?.key.orEmpty())
        }
        Panel {
            Line("Filters and sorting", joinFields(draft.source.title, query.period.title, query.group.groupTitle, query.order.title),
                Icons.Outlined.Tune, { filters = ActivityFilterDraft(query) }, description = query.viewFilters(labels))
            Toggle("Pin to Activity", "Show a shortcut above the results", draft.pinned) { draft = draft.copy(pinned = it) }
        }
        val problem = draft.problem(saved)
        if (problem != null && draft.name.isNotBlank()) RuleWarning(problem)
        error?.let { RuleWarning(it) }
        MainButton(if (saving) "Saving…" else "Save view", enabled = !saving && problem == null) {
            val next = draft.copy(name = draft.name.trim())
            if (next == edit.expected) return@MainButton done(next)
            saving = true
            error = null
            app.save(onSaved = { if (scope.isActive) done(next) }, onError = {
                if (scope.isActive) {
                    error = it
                    saving = false
                }
            }) { it.updateActivityView(edit.expected, next) }
        }
    }
    filters?.let { draftFilters ->
        val rows = if (draft.source == HistorySource.EVENTS) state.events else state.daily
        val names = if (draft.source == source) labels else historyLabels(rows)
        ActivityFilterEditor(draftFilters, draft.source, running, names, rows, state.sessionStart, trackers,
            close = { filters = null }) {
            draft = draft.copy(query = it)
            filters = null
        }
    }
}
