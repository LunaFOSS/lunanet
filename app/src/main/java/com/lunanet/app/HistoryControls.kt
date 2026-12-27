package com.lunanet.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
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

private fun HistoryQuery.groupSummary(multiline: Boolean = false): String {
    val title = when {
        opensServices -> "Ads & tracking by app"
        trackingOnly && group == HistoryField.SERVICE -> "Ads & tracking by service"
        group == HistoryField.ROW -> "Records"
        group == HistoryField.IP || group == HistoryField.SSID || group == HistoryField.DNS_RESPONSE -> "Grouped by " + group.title
        else -> "Grouped by " + group.title.lowercase()
    }
    return if (multiline) "$title\n${order.title}" else joinFields(title, order.title)
}

@Composable
internal fun HistoryControls(
    source: HistorySource,
    running: Boolean,
    view: HistoryView,
    labels: Map<String, String>,
    results: HistoryResult?,
    saved: List<SavedActivityView>,
    navigation: HistoryNavigation,
) {
    val query = view.query
    val matching = results?.matching.orEmpty()
    val change = view::change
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
    if (source == HistorySource.EVENTS || query.group == HistoryField.ROW) {
        if (query.group != HistoryField.ROW || query.order != HistoryOrder.RECENT) HistoryCaption(query.groupSummary())
        if (query.opensServices) HistoryCaption("A domain match alone can’t confirm tracking.")
        results?.prior?.let { ActivityTotals("Previous period  ·  " + requestCount(it.count), it, query.order) }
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
            trailingIcon = if (query.search.isEmpty()) null else ({
                CompactAction("Clear search", Icons.Outlined.Clear) {
                    view.searching = true
                    view.search("")
                    focus.requestFocus()
                }
            }),
            placeholder = { Text(if (source == HistorySource.DAILY) "App, network or route" else "App, address, DNS or route") },
            singleLine = true, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        )
        if (view.focusSearch) LaunchedEffect(Unit) {
            focus.requestFocus()
            view.focusSearch = false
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
internal fun ActivityToolbar(
    source: HistorySource, view: HistoryView, results: HistoryResult?, saved: List<SavedActivityView>,
    showSaved: () -> Unit, reveal: () -> Unit, more: @Composable () -> Unit,
) {
    val query = view.query
    val searching = view.searching || query.search.isNotEmpty()
    val groupedUsage = source == HistorySource.DAILY && query.group != HistoryField.ROW
    val summary = results?.takeUnless { groupedUsage }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 192.dp + 74.dp * LocalDensity.current.fontScale
        val compact = maxWidth < 192.dp + 176.dp * LocalDensity.current.fontScale
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    if (summary != null && !stacked) {
                        if (compact) HistoryCaption(requestCount(summary.total.count))
                        else ActivityTotals(requestCount(summary.total.count), summary.total, query.order)
                    } else if (groupedUsage && !compact) HistoryCaption(query.groupSummary(multiline = true))
                }
                CompactAction(if (searching) "Close search" else "Search activity",
                    if (searching) Icons.Outlined.Close else Icons.Outlined.Search) {
                    if (searching) view.search("") else reveal()
                    view.focusSearch = !searching
                    view.searching = !searching
                }
                CompactAction(if (view.filtering) "Close filters" else "Filters and sort", Icons.Outlined.Tune,
                    active = query.copy(search = "") != source.defaultQuery, toggled = view.filtering) {
                    if (!view.filtering) reveal()
                    view.toggleFilters()
                }
                CompactAction("Saved views", Icons.AutoMirrored.Outlined.ViewList,
                    active = saved.any { it.id == view.savedId && it.query == query }, onClick = showSaved)
                more()
            }
            if (groupedUsage && compact) HistoryCaption(query.groupSummary())
            if (summary != null && stacked) HistoryCaption(requestCount(summary.total.count))
            if (summary != null && compact) ActivityTotals(null, summary.total, query.order)
        }
    }
}

@Composable
internal fun ActivityActions(
    source: HistorySource,
    view: HistoryView,
    matching: List<HistoryEntry>,
    trackers: (() -> Unit)?,
    map: (() -> Unit)?,
    browseHttp: (() -> Unit)?,
    searchCapture: (() -> Unit)?,
    export: (() -> Unit)?,
    settings: () -> Unit,
    delete: ((Set<String>) -> Unit)?,
    bookmark: (() -> Unit)?,
    watch: () -> Unit,
    alerts: () -> Unit,
) {
    var open by rememberMenuState(false)
    CompactAction("Activity actions", Icons.Outlined.MoreVert) { open = true }
    if (!open) return
    fun run(action: () -> Unit) {
        open = false
        action()
    }
    val canDelete = delete != null && matching.any { it.status != "active" }
    Sheet("Activity actions", { open = false }) {
        PageColumns(first = {
            Section("View")
            Panel {
                Line("All filters", "Filter, group and sort", Icons.Outlined.Tune, {
                    run { view.editor = ActivityFilterDraft(view.query) }
                })
                if (view.query != source.defaultQuery) {
                    Line(if (view.query.search.isEmpty()) "Reset view" else "Clear search and filters",
                        icon = Icons.Outlined.FilterAltOff, onClick = { run { view.reset(source.defaultQuery) } })
                }
                if (trackers != null) Line("Ads & tracking by app", icon = Icons.Outlined.Insights, onClick = { run(trackers) })
                if (map != null) Line("Traffic by country", icon = Icons.Outlined.Public, onClick = { run(map) })
            }
            if (searchCapture != null || browseHttp != null) {
                Section("Captured data")
                Panel {
                    if (searchCapture != null) Line("Search captured data", icon = Icons.AutoMirrored.Outlined.ManageSearch,
                        onClick = { run(searchCapture) })
                    if (browseHttp != null) Line("Browse HTTP", icon = Icons.Outlined.Search, onClick = { run(browseHttp) })
                }
            }
        }, second = {
            if (bookmark != null || export != null || canDelete) {
                Section(if (matching.size == 1) "1 matching record" else "${matching.size} matching records")
                Panel {
                    if (bookmark != null) Line("Bookmark results", icon = Icons.Outlined.BookmarkAdd, onClick = { run(bookmark) })
                    if (export != null) Line("Export activity", icon = Icons.Outlined.FileDownload, onClick = { run(export) })
                    if (delete != null && canDelete) {
                        Line("Delete matching records", onClick = {
                            run { delete(matching.mapNotNullTo(mutableSetOf()) { if (it.status == "active") null else it.id }) }
                        }, leading = { Icon(Icons.Outlined.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) })
                    }
                }
            }
            Section("Alerts and recording")
            Panel {
                Line("Watch traffic", "Alert me about future matches", Icons.Outlined.AddAlert, { run(watch) })
                Line("Alert history", icon = Icons.Outlined.Notifications, onClick = { run(alerts) })
                Line("Activity settings", "Recording and cleanup", Icons.Outlined.Settings, { run(settings) })
            }
        })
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
    val current = view.filterTab.takeIf { it in tabs } ?: HistoryTab.APPS
    val select: (HistoryTab) -> Unit = { view.filterTab = it }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        SecondaryScrollableTabRow(selectedTabIndex = tabs.indexOf(current), modifier = Modifier.weight(1f),
            edgePadding = 0.dp, minTabWidth = 48.dp) {
            for (tab in tabs) {
                Tab(selected = current == tab, onClick = { select(tab) },
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(tab.title, Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        var open by rememberMenuState(false)
        CompactAction("All filter categories", Icons.Outlined.ExpandMore) { open = true }
        if (open) FilterCategories(current, options, close = { open = false }) {
            select(it)
            open = false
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

// Find the category by a choice such as TCP or NXDOMAIN, even if it is offscreen.
@Composable
private fun FilterCategories(
    current: HistoryTab, options: ActivityFilterOptions, close: () -> Unit, select: (HistoryTab) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val term = search.trim()
    val choices = options.tabs.mapNotNull { tab ->
        if (tab.title.contains(term, true)) return@mapNotNull tab to ""
        val names = when (tab) {
            HistoryTab.CATEGORY -> categoryTitles.filter { it.isNotBlank() } + "Ads & tracking"
            HistoryTab.DNS_RESPONSE -> DnsResponse.entries.map { it.description }
            HistoryTab.PERIOD -> options.periods.map { it.title }
            HistoryTab.GROUP -> options.groups.map { it.groupTitle }
            HistoryTab.SORT -> options.orders.map { it.title }
            else -> options.filters[tab].orEmpty().map { it.title }
        }
        val detail = names.filter { it.contains(term, true) }.joinToString().ifEmpty { return@mapNotNull null }
        tab to detail
    }
    SheetFrame("Filter categories", close) {
        Column(Modifier.padding(horizontal = 18.dp)) {
            SearchField("Search filters", search) { search = it }
            if (choices.isEmpty()) Caption("No matching filters")
        }
        SheetList {
            items(choices, key = { it.first }) { (tab, detail) ->
                Line(tab.title, description = detail, onClick = { select(tab) }) {
                    if (current == tab) Icon(Icons.Outlined.Check, "Selected", tint = MaterialTheme.colorScheme.primary)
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
