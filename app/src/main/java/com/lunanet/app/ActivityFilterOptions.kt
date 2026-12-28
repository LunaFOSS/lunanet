package com.lunanet.app

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Both editors use the same choices. Keep an unavailable selection visible so
// removing a database or stopping the VPN cannot silently broaden the search.
@Composable
internal fun availableDatabases(): Set<DatabaseSource> {
    val app = LocalContext.current.applicationContext as NetApplication
    val revision by app.databases.revision.collectAsStateWithLifecycle()
    val available by produceState(emptySet<DatabaseSource>(), revision) {
        value = withContext(Dispatchers.IO) {
            DatabaseSource.entries.filterTo(mutableSetOf()) { it.included || it.file(app.noBackupFilesDir).isFile }
        }
    }
    return available
}

internal class ActivityFilterOptions(
    source: HistorySource, running: Boolean, query: HistoryQuery, val available: Set<DatabaseSource>,
) {
    val daily = source == HistorySource.DAILY
    val filters = HistoryFilter.entries.filter {
        (!daily || !it.detailed) && (it in query.filters ||
            (it != HistoryFilter.ACTIVE || running) && (it.source == null || it.source in available))
    }.groupBy { it.category }
    val periods = HistoryPeriod.entries.filter { (!daily || !it.requiresExactTime) &&
        (it != HistoryPeriod.SESSION || running || query.period == it) }
    val groups = HistoryField.entries.filter { (!daily || !it.detailed) &&
        (it.source == null || it.source in available || it == query.group) }
    val orders = HistoryOrder.entries.filter { !daily || it != HistoryOrder.DURATION }
    val tabs = HistoryTab.entries.filter { tab ->
        when (tab) {
            HistoryTab.APPS, HistoryTab.PERIOD, HistoryTab.GROUP, HistoryTab.SORT -> true
            HistoryTab.CATEGORY, HistoryTab.COUNTRY, HistoryTab.DNS_RESPONSE -> !daily
            else -> tab in filters
        }
    }
}

internal fun HistoryQuery.toggle(filter: HistoryFilter): HistoryQuery {
    val active = filter in filters
    return when (filter) {
        HistoryFilter.DNS, HistoryFilter.CONNECTIONS -> withKind(if (active) null else filter)
        HistoryFilter.DNS_WARNING, HistoryFilter.DNS_REFUSAL, HistoryFilter.DNS_EXCEPTION ->
            copy(filters = if (active) filters - filter else filters - HistoryFilter.CONNECTIONS + filter)
        HistoryFilter.DIRECT, HistoryFilter.DIRECT_PUBLIC -> copy(filters = filters - HistoryFilter.DIRECT -
            HistoryFilter.DIRECT_PUBLIC + listOfNotNull(filter.takeUnless { active }))
        else -> copy(filters = if (active) filters - filter else filters + filter)
    }
}

internal fun HistoryQuery.groupByField(field: HistoryField) = if (field == group) this else
    copy(group = field, order = when (field) {
        HistoryField.ROW -> HistoryOrder.RECENT
        HistoryField.DNS_RESPONSE -> HistoryOrder.COUNT
        else -> HistoryOrder.BYTES
    })

internal val HistoryField.groupTitle get() = if (this == HistoryField.ROW) "Individual records" else title

internal fun HistoryQuery.withPeriod(next: HistoryPeriod): HistoryQuery {
    val custom = next == HistoryPeriod.CUSTOM
    val today = if (custom) LocalDate.now().toString() else ""
    return copy(period = next, compare = next.supportsComparison && compare,
        from = if (custom) from.ifEmpty { today } else "",
        through = if (custom) through.ifEmpty { today } else "")
}

internal val categoryTitles = DomainCategory.entries.map { it.title } + listOf(UNCLASSIFIED, "")

// Removing a chip also removes that choice from earlier steps. Replacement
// selections and mutually exclusive choices keep their previous value for Back.
internal fun HistoryQuery.removalsTo(next: HistoryQuery): ((HistoryQuery) -> HistoryQuery)? {
    val flags = filters - next.filters
    val packages = individualApps - next.individualApps
    val removedGroup = appGroup?.takeIf { next.appGroup == null }
    val types = selectedCategories - next.selectedCategories
    val places = selectedCountries - next.selectedCountries
    val responses = dnsResponses - next.dnsResponses
    val keys = exact.keys - next.exact.keys - HistoryField.APP - HistoryField.CATEGORY - HistoryField.COUNTRY
    val clearPeriod = period != HistoryPeriod.ALL && next.period == HistoryPeriod.ALL
    val clearCompare = compare && !next.compare
    fun remove(q: HistoryQuery): HistoryQuery {
        var clean = q
        if (flags.isNotEmpty()) clean = clean.copy(filters = clean.filters - flags)
        if (keys.isNotEmpty()) clean = clean.copy(exact = clean.exact - keys)
        if (packages.isNotEmpty() || removedGroup != null && clean.appGroup == removedGroup)
            clean = clean.withApps(clean.individualApps - packages, clean.excludingApps,
                clean.appGroup?.takeUnless { it == removedGroup })
        if (types.isNotEmpty()) clean = clean.withCategories(clean.selectedCategories - types)
        if (places.isNotEmpty()) clean = clean.withCountries(clean.selectedCountries - places)
        if (responses.isNotEmpty()) clean = clean.copy(dnsResponses = clean.dnsResponses - responses)
        if (clearPeriod) clean = clean.withPeriod(HistoryPeriod.ALL)
        if (clearCompare) clean = clean.copy(compare = false)
        return clean
    }
    return if (remove(this) == next) ::remove else null
}
