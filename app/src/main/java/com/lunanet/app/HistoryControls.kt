package com.lunanet.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.ZoneId

// The shortcuts change time and status, leaving search, apps, networks and grouping intact.
private enum class HistoryScope(val title: String) {
    ALL(HistoryPeriod.ALL.title), SESSION(HistoryPeriod.SESSION.title), ACTIVE(HistoryFilter.ACTIVE.title)
}

private val HistoryQuery.scope: HistoryScope? get() = when {
    period == HistoryPeriod.SESSION -> HistoryScope.SESSION
    period != HistoryPeriod.ALL -> null
    HistoryFilter.ACTIVE in filters && filters.none { it != HistoryFilter.ACTIVE && it.category == HistoryTab.STATUS } ->
        HistoryScope.ACTIVE
    else -> HistoryScope.ALL
}

private fun HistoryQuery.withScope(next: HistoryScope) = copy(
    period = if (next == HistoryScope.SESSION) HistoryPeriod.SESSION else HistoryPeriod.ALL,
    compare = false, from = "", through = "",
    filters = when {
        next == HistoryScope.ACTIVE -> filters.filterNot { it.category == HistoryTab.STATUS }.toSet() + HistoryFilter.ACTIVE
        scope == HistoryScope.ACTIVE -> filters - HistoryFilter.ACTIVE
        else -> filters
    },
)

@Composable
internal fun HistoryControls(
    source: HistorySource,
    running: Boolean,
    view: HistoryView,
    labels: Map<String, String>,
    results: HistoryResult?,
    trackers: (() -> Unit)?,
    map: (() -> Unit)?,
    browseHttp: (() -> Unit)?,
    searchCapture: (() -> Unit)?,
    export: (() -> Unit)?,
    settings: (() -> Unit)?,
    delete: ((Set<String>) -> Unit)?,
    saved: List<SavedActivityView>,
    showSaved: () -> Unit,
    navigation: HistoryNavigation,
    alerts: (() -> Unit)?,
    bookmark: (() -> Unit)?,
) {
    val query = view.query
    val matching = results?.matching.orEmpty()
    val summary = results?.takeIf { source == HistorySource.EVENTS || query.group == HistoryField.ROW }
    val change = view::change
    var focusSearch by remember { mutableStateOf(false) }
    val filtering = view.filtering
    val standard = source.defaultQuery
    val shortcuts = running && source == HistorySource.EVENTS && !filtering
    val current = if (shortcuts) query.scope else null
    val hidden = when (source) {
        HistorySource.DAILY -> if (filtering) emptySet() else setOf(HistoryFilter.MOBILE, HistoryFilter.WIFI).intersect(query.filters)
            .takeIf { query.filters.count { f -> f.category == HistoryTab.NETWORK } == 1 }.orEmpty()
        HistorySource.EVENTS -> if (current == HistoryScope.ACTIVE) setOf(HistoryFilter.ACTIVE) else emptySet()
    }
    val period = if (current == HistoryScope.SESSION) HistoryPeriod.ALL else query.period
    val filtered = query.copy(search = "", filters = query.filters - hidden, period = period) != standard
    val search = view.searching || query.search.isNotEmpty()
    val reset = { view.reset(standard.copy(search = query.search)) }
    val showReset = filtering && filtered
    ActivityToolbar(query, summary, showReset) { resetInMenu ->
        if (showReset && !resetInMenu) CompactAction("Reset view", Icons.Outlined.FilterAltOff, onClick = reset)
        CompactAction(
            if (search) "Close search" else "Search activity",
            if (search) Icons.Outlined.Close else Icons.Outlined.Search,
        ) {
            if (search) view.search("")
            view.searching = !search
            focusSearch = !search
        }
        CompactAction(if (filtering) "Close filters" else "Filters and sort", Icons.Outlined.Tune,
            active = filtered, toggled = filtering, onClick = view::toggleFilters)
        CompactAction("Saved views", Icons.AutoMirrored.Outlined.ViewList,
            active = saved.any { it.id == view.savedId && it.query == query }, onClick = showSaved)
        ActivityMenu(matching, trackers, browseHttp, searchCapture, export, settings, delete, map, alerts, bookmark,
            reset.takeIf { resetInMenu })
    }
    if (!filtering || view.savedId != null) PinnedViews(saved, view, navigation)
    // Expand in place below the toolbar so the same tap closes the filters.
    if (shortcuts) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (scope in HistoryScope.entries) {
                FilterChip(scope == current, { change(query.withScope(scope)) }, label = { Text(scope.title) })
            }
        }
    }
    if (!running && source == HistorySource.EVENTS && !filtering &&
        (query.period == HistoryPeriod.SESSION || query.scope == HistoryScope.ACTIVE)) {
        TextButton({ change(query.withScope(HistoryScope.ALL).copy(filters = query.filters - HistoryFilter.ACTIVE)) }) {
            Text("Show saved history")
        }
    }
    if (search) {
        val focus = remember { FocusRequester() }
        OutlinedTextField(
            query.search, view::search, Modifier.fillMaxWidth().focusRequester(focus),
            label = { Text("Search activity") },
            placeholder = { Text(if (source == HistorySource.DAILY) "App, network or route" else "App, address, DNS or route") },
            singleLine = true, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        )
        if (focusSearch) LaunchedEffect(Unit) {
            focus.requestFocus()
            focusSearch = false
        }
    }
    val tab = view.filterTab.takeIf { filtering }
    // Freeze shortcuts while the user is tapping. A new arrival should never move the target.
    val shortcutsForApps = if (tab == HistoryTab.APPS) remember(labels.isEmpty(), query.appGroup) {
        (query.individualApps + labels.keys.asSequence().filterNot {
            isDeviceLabel(it) || it in query.appGroup?.members.orEmpty()
        }.take(10)).take(10)
    } else emptyList()
    if (filtering) ActivityFilters(source, running, view, labels, shortcutsForApps, matching, change)

    // Keep choices from other categories visible, without repeating the chips above them.
    val apps = query.individualApps - shortcutsForApps.toSet()
    val selectedGroup = query.appGroup.takeUnless { tab == HistoryTab.APPS }
    val categories = if (tab == HistoryTab.CATEGORY) emptySet() else query.selectedCategories
    val responses = if (tab == HistoryTab.DNS_RESPONSE) emptySet() else query.dnsResponses
    val countries = if (tab == HistoryTab.COUNTRY) emptySet() else query.selectedCountries
    val exact = query.exact - HistoryField.APP - HistoryField.CATEGORY - HistoryField.COUNTRY
    val filters = (query.filters - hidden).filterNot { it.category == tab }
    val showPeriod = source == HistorySource.EVENTS && period != HistoryPeriod.ALL && tab != HistoryTab.PERIOD
    if (filtered && (!filtering || selectedGroup != null || apps.isNotEmpty() || countries.isNotEmpty() || categories.isNotEmpty() || exact.isNotEmpty() ||
        filters.isNotEmpty() || responses.isNotEmpty() || showPeriod)) FilterStrip {
        if (!filtering) TextButton(onClick = reset) { Text("Reset view") }
        for (response in responses) {
            AppliedFilter("DNS  ·  ${response.title}") { change(query.withResponses(responses - response)) }
        }
        if (countries.size > 3) {
            AppliedFilter("${countries.size} countries") { change(query.withCountries(emptySet())) }
        } else for (country in countries) {
            AppliedFilter(countryLabel(country)) { change(query.withCountries(countries - country)) }
        }
        if (selectedGroup != null) {
            AppliedFilter(if (query.excludingApps) "Hide · ${selectedGroup.label}" else selectedGroup.label) {
                change(query.withApps(query.individualApps, query.excludingApps))
            }
        }
        if (apps.size > 3) {
            AppliedFilter(query.copy(appGroup = null).appSummary(labels)) {
                change(query.withApps(emptySet(), query.excludingApps, query.appGroup))
            }
        } else for (pkg in apps) {
            val name = labels[pkg] ?: appDisplayName(pkg)
            AppliedFilter(if (query.excludingApps) "Hide  ·  $name" else name, pkg) {
                change(query.withApps(query.individualApps - pkg, query.excludingApps, query.appGroup))
            }
        }
        if (categories.isNotEmpty() && query.trackingOnly) {
            AppliedFilter("Ads & tracking") { change(query.withCategories(emptySet())) }
        } else for (category in categories) {
            AppliedFilter(HistoryField.CATEGORY.display(category, labels)) {
                change(query.withCategories(categories - category))
            }
        }
        for ((field, value) in exact) {
            AppliedFilter("${field.title}  ·  ${field.display(value, labels)}") {
                change(query.copy(exact = query.exact - field))
            }
        }
        for (filter in filters) {
            AppliedFilter(filter.title) { change(query.copy(filters = query.filters - filter)) }
        }
        val periodTitle = if (period == HistoryPeriod.CUSTOM) "${query.from} – ${query.through}" else period.title
        if (showPeriod) AppliedFilter(periodTitle) {
            change(query.copy(period = HistoryPeriod.ALL, from = "", through = "", compare = false))
        }
    }
}

@Composable
private fun ActivityToolbar(query: HistoryQuery, summary: HistoryResult?, showReset: Boolean, actions: @Composable (Boolean) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val resetInMenu = showReset && maxWidth < 240.dp
        val buttons = if (showReset && !resetInMenu) 240.dp else 192.dp
        val compact = maxWidth < buttons + 176.dp * LocalDensity.current.fontScale
        val stacked = maxWidth < buttons + 74.dp * LocalDensity.current.fontScale
        Column {
            if (stacked) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { actions(resetInMenu) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (query.group != HistoryField.ROW || query.order != HistoryOrder.RECENT) {
                        val display = when {
                            query.opensServices -> "Ads & tracking by app"
                            query.trackingOnly && query.group == HistoryField.SERVICE -> "Ads & tracking by service"
                            query.group == HistoryField.ROW -> "Records"
                            query.group == HistoryField.IP || query.group == HistoryField.SSID ||
                                query.group == HistoryField.DNS_RESPONSE -> "Grouped by " + query.group.title
                            else -> "Grouped by " + query.group.title.lowercase()
                        }
                        HistoryCaption(joinFields(display, query.order.title))
                    }
                    if (summary != null) {
                        if (compact) HistoryCaption(requestCount(summary.total.count))
                        else ActivityTotals(requestCount(summary.total.count), summary.total, query.order)
                    }
                }
                if (!stacked) actions(resetInMenu)
            }
            if (summary != null && compact) ActivityTotals(null, summary.total, query.order)
            if (query.opensServices) HistoryCaption("A domain match alone can’t confirm tracking.")
            summary?.prior?.let { ActivityTotals("Previous period  ·  " + requestCount(it.count), it, query.order) }
        }
    }
}

@Composable
private fun ActivityMenu(
    matching: List<HistoryEntry>,
    trackers: (() -> Unit)?,
    browseHttp: (() -> Unit)?,
    searchCapture: (() -> Unit)?,
    export: (() -> Unit)?,
    settings: (() -> Unit)?,
    delete: ((Set<String>) -> Unit)?,
    map: (() -> Unit)?,
    alerts: (() -> Unit)?,
    bookmark: (() -> Unit)?,
    reset: (() -> Unit)?,
) {
    val hasTools = searchCapture != null || trackers != null || map != null || browseHttp != null || alerts != null || bookmark != null
    if (!hasTools && settings == null && reset == null && export == null) return
    Box {
        var open by remember { mutableStateOf(false) }
        CompactAction("Activity actions", Icons.Outlined.MoreVert) { open = true }
        if (open) DialogBack { open = false }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (reset != null) DropdownMenuItem(
                text = { Text("Reset view") }, leadingIcon = { Icon(Icons.Outlined.FilterAltOff, null) },
                onClick = { open = false; reset() },
            )
            if (alerts != null) DropdownMenuItem(
                text = { Text("Alert history") }, leadingIcon = { Icon(Icons.Outlined.Notifications, null) },
                onClick = { open = false; alerts() },
            )
            if (trackers != null) DropdownMenuItem(
                text = { Text("Ads & tracking by app") }, leadingIcon = { Icon(Icons.Outlined.Insights, null) },
                onClick = { open = false; trackers() },
            )
            if (map != null) DropdownMenuItem(
                text = { Text("Traffic by country") }, leadingIcon = { Icon(Icons.Outlined.Public, null) },
                onClick = { open = false; map() },
            )
            if (searchCapture != null) DropdownMenuItem(
                text = { Text("Search captured data") }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.ManageSearch, null) },
                onClick = { open = false; searchCapture() },
            )
            if (bookmark != null) DropdownMenuItem(
                text = { Text("Bookmark results") }, leadingIcon = { Icon(Icons.Outlined.BookmarkAdd, null) },
                onClick = { open = false; bookmark() },
            )
            if (browseHttp != null) DropdownMenuItem(
                text = { Text("Browse HTTP") }, leadingIcon = { Icon(Icons.Outlined.Search, null) },
                onClick = { open = false; browseHttp() },
            )
            if (hasTools && (settings != null || export != null)) HorizontalDivider()
            if (settings != null) DropdownMenuItem(
                text = { Text("Activity settings") }, leadingIcon = { Icon(Icons.Outlined.Settings, null) },
                onClick = { open = false; settings() },
            )
            if (export != null) DropdownMenuItem(
                text = { Text("Export activity") }, leadingIcon = { Icon(Icons.Outlined.FileDownload, null) },
                onClick = { open = false; export() },
            )
            if (delete != null && matching.any { it.status != "active" }) DropdownMenuItem(
                text = { Text("Delete matching records", color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) },
                onClick = {
                    open = false
                    delete(matching.mapNotNullTo(mutableSetOf()) { if (it.status == "active") null else it.id })
                },
            )
        }
    }
}

// Each value wraps as a unit, so a lone arrow or number never ends a line.
@Composable
private fun ActivityTotals(title: String?, row: TrafficSummary, order: HistoryOrder) {
    FlowRow(Modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (title != null) HistoryCaption(title)
        if (row.up + row.down > 0) {
            HistoryCaption("↓ ${trafficBytes(row.down)}")
            HistoryCaption("↑ ${trafficBytes(row.up)}")
        }
        if (row.blocked > 0 || order == HistoryOrder.BLOCKED) HistoryCaption("${row.blocked} blocked")
        if (row.failed > 0 || order == HistoryOrder.FAILED) HistoryCaption("${row.failed} failed")
        if (order == HistoryOrder.DURATION) HistoryCaption(historyDuration(row.duration))
    }
}

@Composable
private fun AppliedFilter(label: String, app: String? = null, remove: () -> Unit) {
    InputChip(true, remove, label = { Text(label, Modifier.widthIn(max = 180.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = if (app == null) null else ({ AppIcon(app, 18.dp) }),
        trailingIcon = { Icon(Icons.Outlined.Close, "Remove filter", Modifier.size(16.dp)) })
}

@Composable
private fun FilterStrip(content: @Composable RowScope.() -> Unit) {
    val scroll = rememberScrollState()
    Row(Modifier.fillMaxWidth().scrollbar(scroll, horizontal = true).horizontalScroll(scroll)
        .padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp), content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActivityFilters(
    source: HistorySource, running: Boolean, view: HistoryView, labels: Map<String, String>,
    apps: List<String>, matching: List<HistoryEntry>, change: (HistoryQuery) -> Unit,
) {
    val query = view.query
    val options = ActivityFilterOptions(source, running, query, availableDatabases())
    val tabs = options.tabs
    val current = view.filterTab
    val select: (HistoryTab) -> Unit = { view.filterTab = it }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        SecondaryScrollableTabRow(selectedTabIndex = tabs.indexOf(current), modifier = Modifier.weight(1f),
            edgePadding = 0.dp, minTabWidth = 48.dp) {
            for (tab in tabs) {
                Tab(selected = current == tab, onClick = { select(tab) },
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(tab.title, Modifier.padding(horizontal = 10.dp), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        Box {
            var open by remember { mutableStateOf(false) }
            CompactAction("All filter categories", Icons.Outlined.ExpandMore) { open = true }
            if (open) DialogBack { open = false }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (tab in tabs) {
                    DropdownMenuItem(text = { Text(tab.title) },
                        trailingIcon = if (current == tab) ({ Icon(Icons.Outlined.Check, null) }) else null,
                        onClick = { open = false; select(tab) })
                }
            }
        }
        TextButton(onClick = { view.editor = ActivityFilterDraft(query) }) {
            Text("All filters")
        }
    }
    // Each tab keeps a short strip above the live list, including on narrow displays.
    key(current) {
        when (current) {
            HistoryTab.APPS -> InlineApps(query, labels, apps, change)
            HistoryTab.DNS_RESPONSE -> FilterStrip { DnsResponseChips(query, change) }
            HistoryTab.COUNTRY -> {
                var open by rememberMenuState(false)
                val selected = query.selectedCountries
                val databases = ipDatabases()
                val rows by rememberUpdatedState(matching)
                val shortcuts by produceState(selected, databases) {
                    val sample = snapshotFlow { rows }.first { it.isNotEmpty() }
                    value = selected + withContext(Dispatchers.IO) {
                        sample.asSequence().take(500).distinctBy { if (it.dns) DNS_ONLY else it.ip }
                            .map { if (it.dns) DNS_ONLY else databases.country(it.ip) }.distinct().take(10).toList()
                    }
                }
                FilterStrip {
                    AssistChip({ open = true }, label = { Text("All countries") },
                        leadingIcon = { Icon(Icons.Outlined.Search, null, Modifier.size(18.dp)) })
                    for (code in shortcuts + selected) {
                        val active = code in selected
                        FilterChip(active, {
                            change(query.withCountries(if (active) selected - code else selected + code))
                        }, label = { Text(countryLabel(code)) })
                    }
                }
                if (open) CountryPicker(selected, { open = false }, history = true) {
                    change(query.withCountries(it))
                    open = false
                }
            }
            HistoryTab.CATEGORY -> FilterStrip { CategoryChoices(query, labels, change) }
            HistoryTab.PERIOD -> InlinePeriod(query, options.periods, change)
            HistoryTab.GROUP -> FilterStrip {
                for (field in options.groups) {
                    FilterChip(field == query.group, { change(query.groupByField(field)) },
                        label = { Text(field.groupTitle) })
                }
            }
            HistoryTab.SORT -> FilterStrip {
                for (order in options.orders) {
                    FilterChip(order == query.order, { change(query.copy(order = order)) }, label = { Text(order.title) })
                }
            }
            else -> FilterStrip {
                for (filter in options.filters.getValue(current)) {
                    FilterChip(filter in query.filters, { change(query.toggle(filter)) }, label = { Text(filter.title) })
                }
            }
        }
    }
}

@Composable
private fun InlineApps(query: HistoryQuery, labels: Map<String, String>, apps: List<String>, change: (HistoryQuery) -> Unit) {
    var choosing by rememberMenuState(false)
    var groups by rememberMenuState(false)
    val selected = query.individualApps
    val group = query.appGroup
    FilterStrip {
        AssistChip(onClick = { choosing = true }, label = { Text("All apps") },
            leadingIcon = { Icon(Icons.Outlined.Search, null, Modifier.size(18.dp)) })
        if (group == null) AssistChip(onClick = { groups = true }, label = { Text("App groups") })
        else AppliedFilter(if (query.excludingApps) "Hide · ${group.label}" else group.label) {
            change(query.withApps(selected, query.excludingApps))
        }
        for (pkg in apps) {
            val active = pkg in selected
            val label = labels[pkg] ?: appDisplayName(pkg)
            FilterChip(active, {
                change(query.withApps(if (active) selected - pkg else selected + pkg, query.excludingApps, group))
            }, label = {
                Text(if (query.excludingApps) "Hide · $label" else label, Modifier.widthIn(max = 180.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }, leadingIcon = { AppIcon(pkg, 18.dp) })
        }
    }
    if (choosing) ActivityAppPicker(query, labels, close = { choosing = false }) { next ->
        change(next)
        choosing = false
    }
    if (groups) ActivityGroupPicker(group, close = { groups = false }) { next ->
        change(query.withApps(selected, query.excludingApps, next))
        groups = false
    }
}

@Composable
private fun InlinePeriod(query: HistoryQuery, periods: List<HistoryPeriod>, change: (HistoryQuery) -> Unit) {
    FilterStrip {
        for (period in periods) {
            FilterChip(period == query.period, { change(query.withPeriod(period)) }, label = { Text(period.title) })
        }
    }
    if (query.period == HistoryPeriod.CUSTOM) {
        // Incomplete dates leave the last valid range and its results on screen.
        var from by remember(query.from) { mutableStateOf(query.from) }
        var through by remember(query.through) { mutableStateOf(query.through) }
        fun accept() {
            val next = query.copy(from = from, through = through)
            if (next.window(System.currentTimeMillis(), ZoneId.systemDefault()) != null) change(next)
        }
        Field("From (YYYY-MM-DD)", from) { from = it; accept() }
        Field("Through (YYYY-MM-DD)", through) { through = it; accept() }
        if (query.from != from || query.through != through)
            Text("Enter valid dates in order.", color = MaterialTheme.colorScheme.error)
    }
    if (query.period.supportsComparison) {
        Toggle("Compare with previous period", "", query.compare) { change(query.copy(compare = it)) }
    } else if (query.period == HistoryPeriod.RECENT) {
        Caption("Open now or finished in the last 5 minutes.")
    }
}
