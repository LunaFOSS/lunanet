package com.lunanet.app

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal enum class HistorySource(val title: String, val defaultQuery: HistoryQuery) {
    EVENTS("History", HistoryQuery()),
    DAILY("Data usage", HistoryQuery(group = HistoryField.APP, order = HistoryOrder.BYTES)),
}

internal enum class HistoryPeriod(val title: String) {
    ALL("All time"), SESSION("This session"), RECENT("Active or just finished"),
    FIVE_MINUTES("Last 5 minutes"), HOUR("Last hour"),
    TODAY("Today"), WEEK("Last 7 days"), MONTH("This month"), DAYS_30("Last 30 days"), CUSTOM("Date range");

    val supportsComparison get() = this != ALL && this != SESSION && this != RECENT
    val requiresExactTime get() = this == SESSION || this == RECENT || this == FIVE_MINUTES || this == HOUR

    // A long transfer that just ended belongs in the recent view even if it started hours ago.
    fun timestamp(entry: HistoryEntry, now: Long): Long = when {
        this != RECENT -> entry.time
        entry.status == "active" && !entry.activeSnapshot -> now
        else -> (entry.time + entry.duration).coerceAtMost(now)
    }
}

private val trackingCategories = DomainCategory.entries.filter { it.tracking }.mapTo(mutableSetOf()) { it.title }

internal data class HistoryWindow(val start: Long, val end: Long, val prior: Long)

internal data class HistoryQuery(
    val period: HistoryPeriod = HistoryPeriod.ALL,
    val from: String = "",
    val through: String = "",
    val search: String = "",
    val filters: Set<HistoryFilter> = emptySet(),
    val exact: Map<HistoryField, String> = emptyMap(),
    val group: HistoryField = HistoryField.ROW,
    val order: HistoryOrder = HistoryOrder.RECENT,
    val compare: Boolean = false,
    val apps: Set<String> = emptySet(),
    val excludeApps: Boolean = false,
    val categories: Set<String> = emptySet(),
    val countries: Set<String> = emptySet(),
    val dnsResponses: Set<DnsResponse> = emptySet(),
    val appGroup: ActivityAppGroup? = null,
) {
    // Related activity can open a single app through the exact-field shortcut.
    // The empty package name is the Unknown app, distinct from an empty selection.
    val individualApps = exact[HistoryField.APP]?.let { setOf(it) } ?: apps
    val selectedApps = when {
        appGroup == null -> individualApps
        individualApps.isEmpty() -> appGroup.members
        else -> individualApps + appGroup.members
    }
    val excludingApps = excludeApps && (apps.isNotEmpty() || appGroup != null) && HistoryField.APP !in exact
    val selectedCategories = exact[HistoryField.CATEGORY]?.let { setOf(it) } ?: categories
    val selectedCountries = exact[HistoryField.COUNTRY]?.let { setOf(it) } ?: countries
    val usesCountries = group == HistoryField.COUNTRY || selectedCountries.isNotEmpty()
    val usesCatalog = group.usesCatalog || selectedCategories.isNotEmpty() || exact.keys.any { it.usesCatalog } ||
        HistoryFilter.ADGUARD in filters
    val usesDatabases = group.source != null || exact.keys.any { it.source != null } || filters.any { it.source != null }
    val trackingOnly get() = selectedCategories == trackingCategories
    val opensServices get() = group == HistoryField.APP && trackingOnly

    fun withApps(apps: Set<String>, exclude: Boolean = false, appGroup: ActivityAppGroup? = null) = copy(
        apps = apps.toSet(), appGroup = appGroup, excludeApps = exclude && (apps.isNotEmpty() || appGroup != null),
        exact = exact - HistoryField.APP,
    )

    fun withCategories(categories: Set<String>) = copy(
        categories = categories.toSet(), exact = exact - HistoryField.CATEGORY,
    )

    fun trackersByApp() = withCategories(trackingCategories).copy(group = HistoryField.APP, order = HistoryOrder.COUNT)

    fun withCountries(countries: Set<String>) = copy(countries = countries, exact = exact - HistoryField.COUNTRY)

    fun withResponses(responses: Set<DnsResponse>) = copy(
        dnsResponses = responses,
        filters = if (responses.isEmpty()) filters else filters - HistoryFilter.CONNECTIONS,
    )

    fun drillDown(value: String): HistoryQuery {
        val filtered = when (group) {
            HistoryField.APP -> withApps(setOf(value))
            HistoryField.CATEGORY -> withCategories(setOf(value))
            HistoryField.COUNTRY -> withCountries(setOf(value))
            HistoryField.DNS_RESPONSE -> if (value.isEmpty()) withKind(HistoryFilter.CONNECTIONS)
                else withResponses(setOf(DnsResponse.valueOf(value)))
            else -> copy(exact = exact + (group to value))
        }
        if (opensServices) return filtered.copy(group = HistoryField.SERVICE)
        return filtered.copy(group = HistoryField.ROW,
            order = if (trackingOnly && order == HistoryOrder.COUNT) HistoryOrder.RECENT else order)
    }

    fun withKind(type: HistoryFilter?) = copy(
        filters = (filters - HistoryFilter.DNS - HistoryFilter.CONNECTIONS).let { remaining ->
            if (type == HistoryFilter.CONNECTIONS) remaining.filterTo(mutableSetOf()) { it.category != HistoryTab.DNS_PROTECTION }
            else remaining
        } + listOfNotNull(type),
        dnsResponses = if (type == HistoryFilter.CONNECTIONS) emptySet() else dnsResponses,
    )

    fun window(now: Long, zone: ZoneId, sessionStart: Long = 0): HistoryWindow? {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        fun date(value: String): LocalDate? = try {
            LocalDate.parse(value).takeIf { it.year in 1..9999 }
        } catch (_: java.time.DateTimeException) {
            null
        }
        fun window(start: LocalDate, end: LocalDate = today.plusDays(1)): HistoryWindow? {
            val days = end.toEpochDay() - start.toEpochDay()
            if (days <= 0) return null
            val previous = if (period == HistoryPeriod.MONTH) start.minusMonths(1) else start.minusDays(days)
            fun at(day: LocalDate) = day.atStartOfDay(zone).toInstant().toEpochMilli()
            return HistoryWindow(at(start), at(end), at(previous))
        }
        return when (period) {
            HistoryPeriod.ALL -> HistoryWindow(Long.MIN_VALUE, Long.MAX_VALUE, Long.MIN_VALUE)
            HistoryPeriod.SESSION -> HistoryWindow(sessionStart.takeIf { it > 0 } ?: Long.MAX_VALUE,
                Long.MAX_VALUE, Long.MIN_VALUE)
            HistoryPeriod.RECENT, HistoryPeriod.FIVE_MINUTES -> HistoryWindow(now - 300_000, now + 1, now - 600_000)
            HistoryPeriod.HOUR -> HistoryWindow(now - 3_600_000, now + 1, now - 7_200_000)
            HistoryPeriod.TODAY -> window(today)
            HistoryPeriod.WEEK -> window(today.minusDays(6))
            HistoryPeriod.MONTH -> window(today.withDayOfMonth(1))
            HistoryPeriod.DAYS_30 -> window(today.minusDays(29))
            HistoryPeriod.CUSTOM -> window(date(from) ?: return null, (date(through) ?: return null).plusDays(1))
        }
    }

    fun run(rows: List<HistoryEntry>, now: Long, zone: ZoneId, labels: Map<String, String> = emptyMap(),
        sessionStart: Long = 0, catalog: DomainCatalog? = null, countries: HistoryCountries? = null,
        lookups: ActivityLookups? = null, countOnly: Boolean = false, searchCache: ActivitySearch? = null,
        checkActive: (() -> Unit)? = null): HistoryResult? {
        val window = window(now, zone, sessionStart) ?: return null
        val inputs = HistoryScan(now, zone, labels, countries, lookups, catalog)
        val comparing = !countOnly && compare && period.supportsComparison
        val candidates = searchCache?.prepare(this, rows, inputs, if (comparing) window.prior else window.start,
            window.end, checkActive)
        if (countOnly) {
            val total = TrafficSummary()
            scan(rows, inputs, window, false, checkActive, candidates) { row, _, _, _, _ -> total.count += row.count }
            candidates?.publish()
            return HistoryResult(emptyList(), emptyList(), total, null, false, now)
        }
        val matching = mutableListOf<HistoryEntry>()
        val stats = mutableMapOf<String, TrafficSummary>()
        val previous = mutableMapOf<String, TrafficSummary>()
        val total = TrafficSummary()
        val prior = TrafficSummary()
        // A Radar domain can appear under multiple samples or categories. Its traffic
        // still counts once in the overall total and each row opens its own matches.
        val groupData = if (group.source != null) inputs.data else null
        fun addGroup(
            target: MutableMap<String, TrafficSummary>, entry: HistoryEntry,
            match: DomainMatch?, country: String, radar: RadarValues?,
        ) {
            if (group.source == DatabaseSource.RADAR && radar != null) {
                for (key in radar[entry.domain]) target.getOrPut(key) { TrafficSummary() }.add(entry)
            } else {
                val value = exact[group] ?: group.value(entry, zone, match, country, groupData, inputs)
                target.getOrPut(value) { TrafficSummary() }.add(entry)
            }
        }
        var hasHttp = false
        var hasPayload = false
        scan(rows, inputs, window, comparing, checkActive, candidates) { entry, match, country, radar, current ->
            if (current) {
                matching.add(entry)
                if (!hasHttp) hasHttp = entry.canInspectHttp
                if (entry.hasPayload) hasPayload = true
                total.add(entry)
                if (group != HistoryField.ROW) addGroup(stats, entry, match, country, radar)
            } else {
                prior.add(entry)
                if (group != HistoryField.ROW) addGroup(previous, entry, match, country, radar)
            }
        }
        candidates?.publish()
        val groups = if (group == HistoryField.ROW) {
            matching.sortWith { a, b -> b.metric(order).compareTo(a.metric(order)) }
            emptyList()
        } else {
            val keys = if (previous.isEmpty()) stats.keys else stats.keys + previous.keys
            keys.mapTo(ArrayList(keys.size)) { key ->
                HistoryGroup(key, stats[key] ?: TrafficSummary(), if (comparing) previous[key] ?: TrafficSummary() else null)
            }.apply { sortWith { a, b -> b.summary.metric(order).compareTo(a.summary.metric(order)) } }
        }
        return HistoryResult(matching, groups, total, if (comparing) prior else null, hasHttp, now, hasPayload)
    }

    // Alerts, filter previews and report evidence need the same matches without
    // collecting, grouping and sorting the full Activity result.
    fun forEachMatch(
        rows: List<HistoryEntry>, inputs: HistoryScan, window: HistoryWindow, checkActive: (() -> Unit)? = null,
        accept: (HistoryEntry) -> Unit,
    ) {
        scan(rows, inputs, window, false, checkActive) { entry, _, _, _, _ -> accept(entry) }
    }

    private inline fun scan(
        rows: List<HistoryEntry>, inputs: HistoryScan, window: HistoryWindow,
        comparing: Boolean, noinline checkActive: (() -> Unit)?, candidates: ActivitySearch.Candidates? = null,
        accept: (HistoryEntry, DomainMatch?, String, RadarValues?, Boolean) -> Unit,
    ) {
        if (appGroup?.available == false) return
        val zone = inputs.zone
        val start = if (comparing) window.prior else window.start
        val terms = search.split(' ').filter(String::isNotEmpty)
        val grouped = filters.groupBy { it.category }
        val databaseFilters = grouped[HistoryTab.DATABASE]
        val conditions = (grouped - HistoryTab.DATABASE).values
        val data = if (usesDatabases) inputs.data else null
        val radarFields = exact.filterKeys { it.source == DatabaseSource.RADAR }
        val fields = exact - HistoryField.APP - HistoryField.CATEGORY - HistoryField.COUNTRY - radarFields.keys
        val radar = if (radarFields.isNotEmpty() || group.source == DatabaseSource.RADAR)
            RadarValues(data, group, radarFields) else null
        val locations = if (usesCountries) inputs.country else null
        val filterCategory = selectedCategories.isNotEmpty()
        val names = if (usesCatalog) inputs.names else null
        var cursor = 0
        var checked = 0
        while (cursor < rows.size) {
            val index = candidates?.next(cursor) ?: cursor
            if (index >= rows.size) break
            cursor = index + 1
            if (checked++ % 256 == 0) checkActive?.invoke()
            val entry = rows[index]
            val timestamp = period.timestamp(entry, inputs.now)
            if (timestamp >= window.end || timestamp < start) continue
            if (selectedApps.isNotEmpty() && (entry.app in selectedApps) == excludingApps) continue
            if (dnsResponses.isNotEmpty() && entry.dnsResponse !in dnsResponses) continue
            if (conditions.isNotEmpty() && conditions.any { group -> group.none { it.matches(entry) } }) continue
            if (terms.isNotEmpty() && candidates?.includesText(index) != true && !terms.all {
                inputs.labels[entry.app]?.contains(it, ignoreCase = true) == true || entry.containsTerm(it)
            }) continue
            val match = names?.lookup(entry.domain)
            if (filterCategory && HistoryField.CATEGORY.value(entry, zone, match) !in selectedCategories) continue
            if (databaseFilters != null && databaseFilters.none { it.matches(entry, match, data) }) continue
            if (fields.isNotEmpty() && fields.any { (field, value) ->
                val actual = if (field.source != null) data?.value(field, entry) else field.value(entry, zone, match, scan = inputs)
                actual != value
            }) continue
            if (radarFields.isNotEmpty() && radar?.get(entry.domain).isNullOrEmpty()) continue
            // A DNS response can list several countries without sending any
            // traffic to those servers. Count the lookup once in its own group.
            val country = when {
                !usesCountries -> ""
                entry.dns -> DNS_ONLY
                else -> locations?.invoke(entry.ip).orEmpty()
            }
            if (selectedCountries.isNotEmpty() && country !in selectedCountries) continue
            candidates?.accept(index)
            accept(entry, match, country, radar, timestamp >= window.start)
        }
    }
}

// An alert poll can evaluate several views. Resolve an IP or domain once per
// batch, and only open the data sources a view actually uses.
internal class HistoryScan(
    val now: Long,
    val zone: ZoneId,
    val labels: Map<String, String> = emptyMap(),
    countries: HistoryCountries? = null,
    lookups: ActivityLookups? = null,
    catalog: DomainCatalog? = null,
) {
    val country by lazy { countries?.snapshot() }
    val data by lazy { lookups?.snapshot() }
    val names by lazy { HistoryDomains(catalog ?: DomainCatalog.bundled) }
    val routes by lazy { RouteEvidence() }
}

// A live refresh usually changes byte counts on a handful of connections.
// Reuse lookups for addresses still in this query. The old table is released
// after the scan, and changing the file or leaving the view drops the cache.
internal class HistoryCountries(private val resolve: (String) -> String) {
    private var last: Map<String, String> = emptyMap()

    fun snapshot(): (String) -> String {
        val previous = last
        val next = HashMap<String, String>(previous.size * 4 / 3 + 1)
        last = next
        return { ip ->
            next[ip] ?: (previous[ip] ?: resolve(ip)).also {
                if (next.size < 65_536) next[ip] = it
            }
        }
    }
}

// Cache misses as well as matches, only for the lifetime of a single history snapshot.
internal class HistoryDomains(private val catalog: DomainCatalog) {
    private val matches = HashMap<String, DomainMatch?>()

    fun lookup(name: String): DomainMatch? {
        if (name.isBlank()) return null
        if (name in matches) return matches[name]
        return catalog.lookup(name).also { if (matches.size < 32_768) matches[name] = it }
    }
}

internal fun HistoryEntry.containsTerm(term: String): Boolean {
    fun hit(text: String) = text.contains(term, ignoreCase = true)
    return hit(app) || hit(network) || hit(ssid) || hit(ip) || hit(domain) || hit(protocol) || hit(tunnel) ||
        hit(applicationProtocol) || hit(nameSource) ||
        hit(route) || hit(provider) || hit(rule) || hit(list) || hit(reason) || hit(failure) || hit(status) ||
        hit(if (dns) HistoryFilter.DNS.title else HistoryFilter.CONNECTIONS.title) ||
        hit(dnsType) || hit(dnsCode) || dnsResponse?.let { hit(it.title) } == true || dnsAnswers.any(::hit) ||
        (details.isNotEmpty() && hit(details)) ||
        (term.all { it in '0'..'9' } &&
            (sourcePort > 0 && hit(sourcePort.toString()) || destPort > 0 && hit(destPort.toString())))
}

private fun HistoryEntry.metric(order: HistoryOrder): Long = when (order) {
    HistoryOrder.RECENT -> time
    HistoryOrder.BYTES -> bytes
    HistoryOrder.SENT -> up
    HistoryOrder.RECEIVED -> down
    HistoryOrder.COUNT -> count.toLong()
    HistoryOrder.BLOCKED -> blocked.toLong()
    HistoryOrder.FAILED -> failed.toLong()
    HistoryOrder.DURATION -> duration
}

internal data class HistoryResult(
    val matching: List<HistoryEntry>,
    val groups: List<HistoryGroup>,
    val total: TrafficSummary,
    val prior: TrafficSummary?,
    val hasHttp: Boolean,
    val now: Long = System.currentTimeMillis(),
    val hasPayload: Boolean = false,
)

internal data class HistoryGroup(val name: String, val summary: TrafficSummary, val previous: TrafficSummary?)

internal data class TrafficSummary(
    var up: Long = 0,
    var down: Long = 0,
    var count: Int = 0,
    var blocked: Int = 0,
    var failed: Int = 0,
    var duration: Long = 0,
    var newest: Long = 0,
    var lookups: Int = 0,
    var inferred: Int = 0,
) {
    fun add(entry: HistoryEntry) {
        up += entry.up
        down += entry.down
        count += entry.count
        if (entry.dns) lookups += entry.count
        if (entry.inferred) inferred += entry.count
        blocked += entry.blocked
        failed += entry.failed
        duration += entry.duration
        newest = maxOf(entry.time, newest)
    }

    fun metric(order: HistoryOrder): Long = when (order) {
        HistoryOrder.RECENT -> newest
        HistoryOrder.BYTES -> up + down
        HistoryOrder.SENT -> up
        HistoryOrder.RECEIVED -> down
        HistoryOrder.COUNT -> count.toLong()
        HistoryOrder.BLOCKED -> blocked.toLong()
        HistoryOrder.FAILED -> failed.toLong()
        HistoryOrder.DURATION -> duration
    }
}
