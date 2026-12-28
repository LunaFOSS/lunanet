package com.lunanet.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun HistoryScreen(
    history: History,
    running: Boolean,
    navigation: HistoryNavigation,
    onHome: () -> Unit,
    profile: Doc? = null,
    onRule: (RuleDraft) -> Unit,
) {
    val state by history.state.collectAsStateWithLifecycle()
    val library by history.investigations.library.collectAsStateWithLifecycle()
    val deletion by history.deletion.collectAsStateWithLifecycle()
    val busy = deletion?.running == true || !state.ready
    val source = navigation.source
    val destination = navigation.destination
    if (destination != null) SideEffect { navigation.opened(destination) }
    var settings by rememberMenuState(false)
    var investigating by rememberMenuState(false, initial = destination == ActivityDestination.BOOKMARKS)
    var bookmarking by remember { mutableStateOf<List<HistoryEntry>?>(null) }
    var exporting by remember { mutableStateOf<List<HistoryEntry>?>(null) }
    var searching by remember { mutableStateOf<List<HistoryEntry>?>(null) }
    var browsing by remember { mutableStateOf<List<HistoryEntry>?>(null) }
    val daily = source == HistorySource.DAILY
    val path = navigation.path
    val view = path.last()
    val app = LocalContext.current.applicationContext as NetApplication
    val settingsSnapshot by app.settings.collectAsStateWithLifecycle()
    val cfg = settingsSnapshot
    val query = remember(view.query, cfg) { cfg?.let { view.query.resolveGroup(it) } ?: view.query }
    LaunchedEffect(view, cfg, query.appGroup) { if (cfg != null) view.refreshGroups(cfg) }
    val canCloseView = path.size > 1 || view.savedId != null
    BackHandler(enabled = view.filtering || view.searching || view.canUndo || canCloseView || daily) {
        when {
            view.editor != null -> view.editor = null
            view.filtering || view.searching || view.canUndo -> view.back()
            canCloseView -> navigation.closeView()
            daily -> navigation.source = HistorySource.EVENTS
        }
    }
    if (settings) {
        Sheet("Activity settings", { settings = false }) { HistorySettings(history) }
    }
    val rows = if (daily) state.daily else state.events
    exporting?.let { selected ->
        val selection by retainedSelection(selected, rows)
        Sheet("Export activity", { exporting = null }) {
            if (selection.isEmpty()) {
                Caption("These records are no longer available.")
                return@Sheet
            }
            Section(if (selection.size == 1) "1 matching record" else "${selection.size} matching records")
            ExportOptions(selection, history)
        }
    }

    val details = view.details
    var deleting by remember { mutableStateOf<Pair<HistorySource, Set<String>>?>(null) }
    val sessionStart = state.sessionStart
    val labels = historyLabels(rows)
    val saved = rememberSavedActivityViews(app)
    var showSaved by rememberMenuState(false, view, destination == ActivityDestination.SAVED_VIEWS)
    var showAlerts by rememberMenuState(false, view, destination == ActivityDestination.ALERT_HISTORY)
    var showBudgets by rememberMenuState(false, view)
    var budgetDraft by rememberMenuState<Doc?>(null, profile?.id)
    if (destination == ActivityDestination.BUDGETS) SideEffect { showBudgets = true }
    var reports by rememberMenuState<ReportRequest?>(null, view,
        if (destination == ActivityDestination.REPORTS) ReportRequest(null, query.reportPeriod(daily), labels) else null)
    val openReport: (ReportSubject) -> Unit = { reports = ReportRequest(it, query.reportPeriod(daily), labels) }
    val openSaved = { showSaved = true }
    var watch by rememberMenuState<Pair<SavedActivityView, Boolean>?>(null, view)
    val watchTraffic = {
        val active = saved.firstOrNull { it.id == view.savedId && it.query == query }
        watch = (active ?: SavedActivityView(newId(), "", source, query)) to (active == null)
    }
    val revision by app.databases.revision.collectAsStateWithLifecycle()
    val trackers = remember(revision) { ActivityTrackers { app.noBackupFilesDir } }
    view.editor?.let { draft ->
        ActivityFilterEditor(draft, source, running, labels, rows, sessionStart, trackers, close = { view.editor = null }) {
            view.commit(it)
            if (view.filtering) view.toggleFilters()
            view.searching = false
            view.editor = null
        }
    }
    searching?.let { selected ->
        val records by retainedSelection(selected, state.events)
        CaptureSearch(records, history) { searching = null }
    }
    browsing?.let { selected ->
        val records by retainedSelection(selected, rows, httpOnly = true)
        if (records.isEmpty()) Sheet("HTTP requests", { browsing = null }) {
            Caption("Captured data is no longer available.")
        } else HttpHistory(records, history, labels) { browsing = null }
    }
    val result by activityResults(query, source, rows, labels, sessionStart, trackers)

    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        ActivityTabs(source, state.events.isNotEmpty(), select = { navigation.source = it }, investigations = { investigating = true }) {
            reports = ReportRequest(null, query.reportPeriod(daily), labels)
        }
        if (!settings) deletion?.let { result ->
            Box(Modifier.widthIn(max = pageWidth()).padding(horizontal = 18.dp)) {
                HistoryDeletionStatus(history, result, running)
            }
        }
        key(view) {
            HistoryList(view, result != null) { stacked, scroll, pinToolbar ->
                val shown = result
                val noRecords = rows.isEmpty()
                val controls = !noRecords || running || view.filtering || view.searching || query != source.defaultQuery
                val saving = if (state.options.persistent) "Saving history" else "Session only"
                val openSettings = { settings = true }
                val export: (() -> Unit)? = if (state.ready && shown != null && shown.matching.isNotEmpty())
                    ({ exporting = shown.matching }) else null
                item("activity-header") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (!daily) RecordingStatus(app.captureFiles)
                        if (!daily && running && state.recordingReady) SessionTotals(history, view, saving, openSettings)
                        if (state.unsupportedVersion) {
                            Line("Activity settings", icon = Icons.Outlined.Settings, onClick = openSettings)
                        } else if (!state.ready) {
                            if (state.error == null) HistoryProgress(state)
                        } else if (noRecords && !running) {
                            Panel {
                                val title = if (daily) "No data usage yet" else "No activity yet"
                                val hint = if (state.options.persistent) "Start Luna Net to monitor traffic."
                                    else "Session-only activity clears when Luna Net stops. Turn on Save new activity to keep it."
                                if (stacked) {
                                    Line(title, hint)
                                    FilledTonalButton(onClick = onHome, modifier = Modifier.fillMaxWidth()) { Text("Go to Home") }
                                } else Line(title, hint) {
                                    FilledTonalButton(onClick = onHome) { Text("Go to Home") }
                                }
                            }
                        }
                        if (state.ready && !controls) {
                            Line("Saved views", icon = Icons.AutoMirrored.Outlined.ViewList, onClick = openSaved)
                            PinnedViews(saved, view, navigation)
                            Line("Activity settings", saving, Icons.Outlined.Settings, onClick = openSettings)
                        }
                        if (state.ready && noRecords && running && query == source.defaultQuery) {
                            Caption("Waiting for network activity…")
                        }
                        if (!noRecords && daily) UsageSummary(shown, query, view)
                        if (daily && profile != null && cfg != null) {
                            Line("Data budgets", icon = Icons.Outlined.DataUsage, onClick = { showBudgets = true })
                        }
                    }
                }
                if (controls && !state.unsupportedVersion) {
                    val matching = shown?.matching.orEmpty()
                    val browse: (() -> Unit)? = if (!daily && shown?.hasHttp == true)
                        ({ browsing = matching.filter { it.canInspectHttp } }) else null
                    val searchCapture: (() -> Unit)? = if (!daily && state.ready && shown?.hasPayload == true)
                        ({ searching = matching.filter { it.hasPayload } }) else null
                    val results = shown?.takeIf { it.matching.isNotEmpty() || it.groups.isNotEmpty() }
                    val trackers: (() -> Unit)? = if (daily || query.opensServices) null else ({
                        path.add(HistoryView(query.trackersByApp()))
                    })
                    val map: (() -> Unit)? = if (daily || query.group == HistoryField.COUNTRY) null else ({
                        path.add(HistoryView(query.copy(group = HistoryField.COUNTRY, order = HistoryOrder.BYTES)))
                    })
                    val toolbar: @Composable () -> Unit = {
                        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.background) {
                            ActivityToolbar(source, view, results, saved, openSaved, reveal = {
                                if (scroll.firstVisibleItemIndex > 0) scroll.requestScrollToItem(1)
                            }) {
                                ActivityActions(source, view, matching, trackers, map, browse, searchCapture,
                                    export, openSettings, delete = if (busy) null else ({ ids -> deleting = source to ids }),
                                    bookmark = if (daily || busy || matching.isEmpty()) null else ({ bookmarking = matching }),
                                    watch = watchTraffic, alerts = { showAlerts = true })
                            }
                        }
                    }
                    if (pinToolbar) stickyHeader("activity-toolbar") { toolbar() }
                    else item("activity-toolbar") { toolbar() }
                    item("activity-controls") {
                        HistoryControls(source, running, view, labels, results, saved, navigation)
                        if (!noRecords && daily && !view.filtering) UsageNetworks(query, view::change)
                        if (state.ready && shown != null && results == null && (!noRecords || query != source.defaultQuery)) {
                            Text(if (sessionStart == 0L && query.period == HistoryPeriod.SESSION) "No current session"
                            else if (query.appGroup?.available == false) "Choose an available app group"
                            else if (HistoryFilter.ACTIVE in query.filters && query.filters.size == 1 &&
                                query.exact.isEmpty() && query.selectedApps.isEmpty() && query.selectedCategories.isEmpty() && query.selectedCountries.isEmpty() &&
                                query.dnsResponses.isEmpty() && query.search.isEmpty()) "No active connections" else "No matches",
                                style = MaterialTheme.typography.titleMedium)
                            TextButton(onClick = { view.reset(source.defaultQuery) }) { Text("Clear filters") }
                        }
                    }
                }
                if (shown != null && query.group == HistoryField.ROW) {
                    items(shown.matching, key = { it.id }) { entry ->
                        HistoryRow(entry, source, HistoryField.APP.display(entry.app, labels), stacked, openReport,
                            bookmarked = !daily && entry.id in library.bookmarks) {
                            details.add(HistoryVisit(entry.id, source))
                        }
                    }
                } else if (shown != null) {
                    val metric = if (query.order == HistoryOrder.RECENT) HistoryOrder.BYTES else query.order
                    val max = shown.groups.maxOfOrNull { it.summary.metric(metric) }?.coerceAtLeast(1) ?: 1L
                    if (query.group == HistoryField.COUNTRY && shown.groups.isNotEmpty()) item("world") {
                        CountryTraffic(view, shown, metric) { code -> path.add(HistoryView(query.drillDown(code))) }
                    }
                    items(shown.groups, key = { "group:" + it.name }) { group ->
                        GroupRow(group, query.group.display(group.name, labels), query,
                            metric, max, stacked, openReport) {
                            path.add(HistoryView(query.drillDown(group.name)))
                        }
                    }
                }
            }
        }
    }

    watch?.let { (target, creating) ->
        ActivityAlertEditor(app, target, labels, creating = creating) { watch = null }
    }
    if (showSaved) SavedViews(app, saved, view, navigation, state, running, labels, trackers) { showSaved = false }

    if (showAlerts) ActivityAlertHistory(app, close = { showAlerts = false }, open = navigation::openEvent)
    details.lastOrNull()?.let { visit ->
        val id = visit.id
        fun close() {
            if (details.lastOrNull() === visit) {
                details.removeAt(details.lastIndex)
            }
        }
        // An alert always links to an event, including from a Data usage view.
        val detailRows = if (visit.source == HistorySource.EVENTS) state.events else state.daily
        val row = detailRows.firstOrNull { it.id == id }
        if (row == null) {
            // Automatic cleanup may have removed a previously opened event.
            if (state.ready || state.error != null) LaunchedEffect(visit) { close() }
        } else key(visit) {
            HistoryDetail(
                entry = row, source = visit.source, history = history, visit = visit.sheet, close = ::close, profile = profile,
                report = openReport,
                openLibrary = { investigating = true },
                inspect = { details.add(HistoryVisit(it, visit.source)) },
                related = { field, value ->
                    navigation.openQuery(visit.source, HistoryQuery(exact = mapOf(field to value)))
                },
                delete = if (busy) null else ({ deleting = visit.source to setOf(id) }),
                createBudget = if (visit.source == HistorySource.DAILY && cfg != null && profile != null) ({
                    budgetDraft = doc("id" to newId(), "apps" to row.app.ifEmpty { "?" },
                        "network" to row.network.takeIf { it in budgetNetworks })
                }) else null,
                onRule = { rule -> onRule(RuleDraft(rule, if (visit.source == HistorySource.DAILY) null else row.id)) },
            )
        }
    }
    reports?.let { request ->
        NetworkReports(app, request, state, profile, trackers, onRule,
            { deleting = HistorySource.EVENTS to setOf(it) }) { reports = null }
    }
    if (investigating) InvestigationsSheet(history, profile, onRule) { investigating = false }
    if (showBudgets && cfg != null && profile != null) {
        BudgetScreen(app, cfg, profile, query, close = { showBudgets = false }) {
            showBudgets = false
            navigation.openQuery(HistorySource.EVENTS, it)
        }
    }
    if (cfg != null && profile != null) budgetDraft?.let { draft ->
        BudgetEditor(app, cfg, profile, draft) { if (budgetDraft === draft) budgetDraft = null }
    }
    bookmarking?.let { selection ->
        val records by retainedSelection(selection, state.events)
        SaveToInvestigation(records, history) { bookmarking = null }
    }
    deleting?.let { (deletionSource, ids) ->
        val title = when {
            deletionSource == HistorySource.DAILY && ids.size == 1 -> "Delete this daily total?"
            ids.size == 1 -> "Delete this event and its captured data?"
            deletionSource == HistorySource.DAILY -> "Delete ${ids.size} matching daily totals?"
            else -> "Delete ${ids.size} matching events and their captured data? Active connections stay."
        }
        HistoryConfirm(title, "Delete", { deleting = null }) {
            history.delete(ids)
            details.removeAll { it.id in ids }
            deleting = null
        }
    }
}

@Composable
internal fun HistoryProgress(state: HistoryState) {
    val (read, total, finishing) = state.progress
    when {
        !state.restoring -> DelayedProgress()
        finishing -> {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Caption("Checking unfinished captures and applying cleanup limits…")
        }
        total != null && total > 0 -> {
            LinearProgressIndicator(progress = { (read.toFloat() / total).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth())
            Caption("Loading older activity · %,d of %,d records".format(read, total))
        }
        else -> {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Caption("Loading older activity…")
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun ActivityTabs(source: HistorySource, hasEvents: Boolean, select: (HistorySource) -> Unit,
    investigations: () -> Unit, reports: () -> Unit) {
    BoxWithConstraints(Modifier.widthIn(max = pageWidth()).fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale
        val compact = maxWidth < 348.dp * scale + 48.dp
        val showBookmarkLabel = maxWidth >= 524.dp * scale
        Row(verticalAlignment = Alignment.CenterVertically) {
            SecondaryTabRow(selectedTabIndex = source.ordinal, modifier = Modifier.weight(1f)) {
                for (page in HistorySource.entries) {
                    Tab(selected = page == source, onClick = { select(page) }, text = { Text(page.title) })
                }
            }
            VerticalDivider(Modifier.height(24.dp))
            if (showBookmarkLabel) {
                TextButton(onClick = investigations) {
                    Icon(Icons.Outlined.Bookmarks, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Bookmarks")
                }
            } else CompactAction("Bookmarks", Icons.Outlined.Bookmarks, onClick = investigations)
            if (hasEvents) {
                if (compact) CompactAction("Network reports", Icons.Outlined.Assessment, onClick = reports)
                else TextButton(onClick = reports, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Icon(Icons.Outlined.Assessment, "Network reports", Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Reports")
                }
            }
        }
    }
}

@Composable
private fun HistoryList(
    view: HistoryView, ready: Boolean,
    content: LazyListScope.(stacked: Boolean, scroll: LazyListState, pinToolbar: Boolean) -> Unit,
) {
    // A header-only first layout would clamp the restored position to the top.
    var restoring by remember { mutableStateOf(view.index > 0 || view.offset > 0) }
    if (restoring && !ready) return
    val scroll = remember { LazyListState(view.index, view.offset) }
    DisposableEffect(view) {
        restoring = false
        onDispose {
            view.index = scroll.firstVisibleItemIndex
            view.offset = scroll.firstVisibleItemScrollOffset
        }
    }
    BoxWithConstraints(Modifier.widthIn(max = pageWidth()).fillMaxSize()) {
        // Keep app names and destinations readable when the side column would squeeze them.
        val stacked = maxWidth - 78.dp < 240.dp * LocalDensity.current.fontScale
        val heights = if (view.query.group == HistoryField.COUNTRY) view.countryHeights else null
        ScrollList(Modifier.fillMaxSize(), state = scroll, heights = heights,
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp)) {
            content(stacked, scroll, maxHeight >= 320.dp)
        }
    }
}

@Composable
private fun UsageNetworks(query: HistoryQuery, update: (HistoryQuery) -> Unit) {
    val networks = setOf(HistoryFilter.WIFI, HistoryFilter.MOBILE, HistoryFilter.ETHERNET)
    val selected = query.filters.intersect(networks)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (type in listOf(null, HistoryFilter.WIFI, HistoryFilter.MOBILE)) {
            val checked = if (type == null) selected.isEmpty() else selected == setOf(type)
            FilterChip(checked, { update(query.copy(filters = query.filters - networks + listOfNotNull(type))) },
                label = { Text(type?.title ?: "All networks") })
        }
    }
}

@Composable
private fun SessionTotals(history: History, view: HistoryView, saving: String, settings: () -> Unit) {
    val totals by history.totals.collectAsStateWithLifecycle()
    Panel {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                stateDescription = if (view.totalsExpanded) "Expanded" else "Collapsed"
            }.clickable(role = Role.Button) {
                view.totalsExpanded = !view.totalsExpanded
            }, verticalAlignment = Alignment.CenterVertically) {
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("↓ ${trafficBytes(totals.downSpeed)}/s", style = MaterialTheme.typography.titleSmall)
                    Text("↑ ${trafficBytes(totals.upSpeed)}/s", style = MaterialTheme.typography.titleSmall)
                }
                Icon(if (view.totalsExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, "Session totals")
            }
            TextButton(onClick = settings) {
                Icon(Icons.Outlined.Settings, "Activity settings", Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(saving)
            }
        }
        if (view.totalsExpanded) {
            HorizontalDivider()
            HistoryCaption("Session total  ·  ↓ ${trafficBytes(totals.down)}  ↑ ${trafficBytes(totals.up)}", Modifier.padding(top = 8.dp))
            HistoryCaption("${totals.active} active  ·  ${totals.blocked} blocked  ·  ${totals.failed} failed",
                Modifier.padding(vertical = 4.dp))
        }
    }
}

@Composable
private fun UsageSummary(shown: HistoryResult?, query: HistoryQuery, view: HistoryView) {
    val period = if (query.period == HistoryPeriod.CUSTOM) "${query.from} – ${query.through}" else query.period.title
    val expanded = view.filtering && view.filterTab == HistoryTab.PERIOD
    val total = shown?.total
    Panel {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
            .clickable(role = Role.Button, onClickLabel = "Change usage period") {
                if (!view.filtering || expanded) view.toggleFilters()
                view.filterTab = HistoryTab.PERIOD
            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(period, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                    Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        "Usage period", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                }
                Text(if (total == null) "…" else trafficBytes(total.up + total.down),
                    style = MaterialTheme.typography.headlineSmall)
            }
            if (total != null) Column(Modifier.weight(1f, fill = false)) {
                Caption("${trafficBytes(total.down)} received")
                Caption("${trafficBytes(total.up)} sent")
            }
        }
        shown?.prior?.let { Caption("Previous period  ·  " + trafficBytes(it.up + it.down)) }
    }
}
