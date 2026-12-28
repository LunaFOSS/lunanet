package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import java.time.ZoneId

// Draft choices and the visit belong to this Activity view, never to Android's saved state.
internal class ActivityFilterDraft(initial: HistoryQuery) {
    var query by mutableStateOf(initial)
    val visit = SheetVisit()
}

@Composable
internal fun ActivityFilterEditor(
    draft: ActivityFilterDraft, source: HistorySource, running: Boolean, labels: Map<String, String>,
    rows: List<HistoryEntry>, sessionStart: Long, trackers: ActivityTrackers, close: () -> Unit, apply: (HistoryQuery) -> Unit,
) {
    val query = draft.query
    val options = ActivityFilterOptions(source, running, query, availableDatabases())
    val validDates = query.period != HistoryPeriod.CUSTOM || query.window(System.currentTimeMillis(), ZoneId.systemDefault()) != null
    val valid = validDates && query.appGroup?.available != false
    val change: (HistoryQuery) -> Unit = { draft.query = it }
    // Count current events without sorting them or rebuilding the list under the sheet.
    val preview = query.copy(group = HistoryField.ROW, order = HistoryOrder.RECENT, compare = false)
    val result by activityResults(preview, source, rows, labels, sessionStart, trackers, countOnly = true)
    FilterSheet("All filters", close, draft.visit, actions = {
        TextButton(onClick = { change(source.defaultQuery) }, enabled = query != source.defaultQuery) { Text("Reset") }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            val count = result?.total?.count
            when {
                !validDates -> HistoryCaption("Check dates")
                !valid -> HistoryCaption("Check app group")
                count == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                count == 0 -> HistoryCaption("No matches")
                else -> HistoryCaption(requestCount(count))
            }
        }
        Button(onClick = { apply(query) }, enabled = valid) { Text("Apply") }
    }) {
        Page {
            PageColumns(first = {
                Field("Search activity", query.search,
                    placeholder = if (options.daily) "App, network or route" else "App, address, DNS or route",
                    trailingIcon = if (query.search.isBlank()) null else ({
                        IconButton({ change(query.copy(search = "")) }) { Icon(Icons.Outlined.Close, "Clear search") }
                    })) { change(query.copy(search = it)) }
                Panel {
                    FilterTargets(query, labels, options.daily, change)
                    HorizontalDivider()
                    FilterPeriod(query, options.periods, validDates, change = change)
                }
                ActivityFieldFilters(query, source, rows, labels, options.available, trackers, change)
                Panel {
                    ActivityPickers(first = {
                        Pick("Group by", query.group.name, options.groups.associate { it.name to it.groupTitle }) {
                            change(query.groupByField(HistoryField.valueOf(it)))
                        }
                    }, second = {
                        Pick("Sort by", query.order.name, options.orders.associate { it.name to it.title }) {
                            change(query.copy(order = HistoryOrder.valueOf(it)))
                        }
                    })
                }
                Section("Traffic")
                FilterChoices(query, listOf(HistoryTab.STATUS, HistoryTab.TYPE, HistoryTab.NETWORK, HistoryTab.PHASE),
                    options, change)
            }, second = {
                Section("Routing and data")
                FilterChoices(query, listOf(HistoryTab.ROUTE, HistoryTab.ADDRESS, HistoryTab.FAILOVER, HistoryTab.TRANSFER),
                    options, change)
                if (!options.daily) {
                    Section("Domains")
                    DisclosureGroup {
                        DnsResponseChoices(query, change)
                        val summary = if (query.trackingOnly) "Ads & tracking" else query.selectedCategories
                            .joinToString { HistoryField.CATEGORY.display(it, labels) }.ifBlank { "Any category" }
                        Disclosure("AdGuard category", summary) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CategoryChoices(query, labels, change)
                            }
                        }
                    }
                    FilterChoices(query, listOf(HistoryTab.DNS_PROTECTION, HistoryTab.DATABASE, HistoryTab.NAME), options, change)
                    Section("Technical details")
                    FilterChoices(query, listOf(HistoryTab.TRANSPORT, HistoryTab.IP_VERSION, HistoryTab.CAPTURE,
                        HistoryTab.PACKETS), options, change)
                }
            })
        }
    }
}

@Composable
internal fun ActivityPickers(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 310.dp * LocalDensity.current.fontScale) {
            Column {
                first()
                HorizontalDivider()
                second()
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) { first() }
                VerticalDivider(Modifier.height(32.dp))
                Column(Modifier.weight(1f)) { second() }
            }
        }
    }
}

@Composable
private fun FilterTargets(query: HistoryQuery, labels: Map<String, String>, daily: Boolean, change: (HistoryQuery) -> Unit) {
    var apps by rememberMenuState(false)
    var countries by rememberMenuState(false)
    val pkg = query.selectedApps.singleOrNull()
    Line("Apps", query.appSummary(labels), Icons.Outlined.Apps, { apps = true },
        leading = if (pkg == null) null else ({ AppIcon(pkg) }))
    if (!daily) {
        HorizontalDivider()
        val selected = query.selectedCountries
        val summary = when {
            selected.isEmpty() -> "Any country"
            selected.size > 3 -> "${selected.size} countries"
            else -> selected.joinToString(transform = ::countryLabel)
        }
        Line("Country", summary, Icons.Outlined.Public, { countries = true })
    }
    if (apps) ActivityAppPicker(query, labels, { apps = false }) {
        change(it)
        apps = false
    }
    if (countries) CountryPicker(query.selectedCountries, { countries = false }, history = true) {
        change(query.withCountries(it))
        countries = false
    }
}

@Composable
internal fun FilterPeriod(
    query: HistoryQuery, periods: List<HistoryPeriod>, valid: Boolean, comparisons: Boolean = true,
    change: (HistoryQuery) -> Unit,
) {
    Pick("Time period", query.period.name, periods.associate { it.name to it.title }, searchable = false) {
        change(query.withPeriod(HistoryPeriod.valueOf(it)))
    }
    if (query.period == HistoryPeriod.CUSTOM) {
        Field("From (YYYY-MM-DD)", query.from) { change(query.copy(from = it)) }
        Field("Through (YYYY-MM-DD)", query.through) { change(query.copy(through = it)) }
        if (!valid) RuleWarning("Enter valid dates in order.")
    }
    if (comparisons && query.period.supportsComparison)
        Toggle("Compare with previous period", "", query.compare) { change(query.copy(compare = it)) }
}

@Composable
internal fun CategoryChoices(query: HistoryQuery, labels: Map<String, String>, change: (HistoryQuery) -> Unit) {
    val selected = query.selectedCategories
    for (category in categoryTitles) {
        val active = category in selected
        FilterChip(active, {
            change(query.withCategories(if (active) selected - category else selected + category))
        }, label = { Text(HistoryField.CATEGORY.display(category, labels)) })
    }
}

@Composable
private fun FilterChoices(
    query: HistoryQuery, tabs: List<HistoryTab>, options: ActivityFilterOptions, change: (HistoryQuery) -> Unit,
) {
    Panel {
        for (tab in tabs) {
            val choices = options.filters[tab] ?: continue
            val title = if (tab == HistoryTab.DATABASE) "Listed in" else tab.title
            Text(title, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (filter in choices) FilterChip(filter in query.filters, { change(query.toggle(filter)) },
                    label = { Text(filter.title) })
            }
        }
    }
}
