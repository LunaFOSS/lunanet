package com.lunanet.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.ZoneId

internal val reportBreakdowns = mapOf(
    HistoryField.APP to "Apps", HistoryField.DESTINATION to "Destinations", HistoryField.DOMAIN to "Domains",
    HistoryField.IP to "IP addresses", HistoryField.COUNTRY to "Countries", HistoryField.COMPANY to "Companies",
    HistoryField.SERVICE to "Services", HistoryField.CATEGORY to "Categories",
    HistoryField.DEVICE to "Saved devices", HistoryField.DEVICE_SERVICE to "Saved services",
    HistoryField.DEVICE_PATH to "Device paths", HistoryField.DEVICE_IP to "Device IPs", HistoryField.VIRTUAL_IP to "Virtual IPs",
    HistoryField.DEVICE_RESULT to "Device responses",
    HistoryField.OPERATOR to "Network operators", HistoryField.ASN to "Autonomous systems",
    HistoryField.TUNNEL to "Routes", HistoryField.PROVIDER to "VPN providers",
    HistoryField.NETWORK to "Networks", HistoryField.PHASE to "App activity", HistoryField.DNS_RESPONSE to "DNS responses",
    HistoryField.GHOSTERY_OWNER to "Ghostery companies", HistoryField.RADAR_OWNER to "Tracker Radar companies",
    HistoryField.GHOSTERY_CATEGORY to "Ghostery categories", HistoryField.RADAR_CATEGORY to "Tracker Radar categories",
    HistoryField.PROTECTION to "Global protections", HistoryField.LIST to "Blocklists",
    HistoryField.PROTOCOL to "Transports", HistoryField.PORT to "Ports",
)

// Only these breakdowns open a subject report, in the order shown in the index.
internal val reportFields = listOf(
    HistoryField.APP, HistoryField.DEVICE, HistoryField.DEVICE_SERVICE, HistoryField.DEVICE_PATH,
    HistoryField.COMPANY, HistoryField.OPERATOR, HistoryField.ASN, HistoryField.GHOSTERY_OWNER, HistoryField.RADAR_OWNER,
).associateWith { reportBreakdowns.getValue(it) }

internal data class ReportSubject(val field: HistoryField, val value: String) {
    val query get() = HistoryQuery(exact = mapOf(this.field to value))
    val app get() = this.field == HistoryField.APP

    // Filters follow the finding. The dates and sampled IDs belong to its evidence only.
    fun scope(finding: HistoryQuery): HistoryQuery {
        val combined = if (app) finding.withApps(setOf(value))
            else finding.copy(exact = finding.exact + (field to value))
        return combined.withPeriod(HistoryPeriod.ALL).copy(compare = false, group = HistoryField.ROW,
            order = HistoryOrder.RECENT)
    }
}

internal fun HistoryField.reportSubject(value: String): ReportSubject? {
    if (this !in reportFields || value.isBlank() || this == HistoryField.COMPANY && value == UNCLASSIFIED) return null
    return ReportSubject(this, value)
}

// Most fields have one value per event. Tracker Radar can assign a different
// owner and category to the same name in each regional sample.
internal fun HistoryQuery.forReportRows(subject: ReportSubject?): HistoryQuery {
    if (subject?.field != HistoryField.RADAR_OWNER || group.source != DatabaseSource.RADAR &&
        exact.keys.none { it.source == DatabaseSource.RADAR }) return this
    return copy(exact = exact + (subject.field to subject.value))
}

internal class ReportEvidence(
    val title: String,
    val events: List<HistoryEntry>,
    val query: HistoryQuery? = null,
    val summary: TrafficSummary? = null,
    val showRoute: Boolean = false,
)

// A stable, metadata-only view keeps the two sides of a comparison and its drilldowns in sync.
internal class ReportSnapshot(
    val rows: List<HistoryEntry>,
    val now: Long,
    val sessionStart: Long,
    val incomplete: Set<String>,
    val zone: ZoneId,
    private val databases: IpDatabases,
    private val trackers: ActivityTrackers,
    val partial: Boolean,
) {
    fun lookups() = ActivityLookups(databases, trackers)

    suspend fun select(query: HistoryQuery, events: List<HistoryEntry> = rows): HistoryResult {
        val context = currentCoroutineContext()
        val countries = if (query.usesCountries) HistoryCountries(databases::country) else null
        val lookups = if (query.usesDatabases) lookups() else null
        return requireNotNull(query.run(events, now, zone, sessionStart = sessionStart,
            countries = countries, lookups = lookups, checkActive = context::ensureActive))
    }
}

internal suspend fun reportSnapshot(
    state: HistoryState, databases: IpDatabases, trackers: ActivityTrackers, now: Long = System.currentTimeMillis(),
): ReportSnapshot {
    class Segment(var highest: Long = 0, var count: Long = 0)
    val context = currentCoroutineContext()
    val segments = mutableMapOf<String, Segment>()
    val rows = state.events.mapIndexed { i, event ->
        if (i % 256 == 0) context.ensureActive()
        if (!state.restoring && event.recordingSegment.isNotEmpty() && event.recordingIndex > 0) {
            val segment = segments.getOrPut(event.recordingSegment) { Segment() }
            segment.highest = maxOf(segment.highest, event.recordingIndex)
            segment.count++
        }
        event.metadataOnly()
    }
    return ReportSnapshot(rows, now, state.sessionStart, segments.filterValues { it.highest > it.count }.keys,
        ZoneId.systemDefault(), databases, trackers, partial = state.restoring)
}

internal class NetworkReportData(
    val result: HistoryResult,
    val statistics: ActivityStatistics,
)

internal suspend fun HistoryResult.reportData(query: HistoryQuery, zone: ZoneId, sessionStart: Long): NetworkReportData {
    val context = currentCoroutineContext()
    val stats = statistics(query, HistorySource.EVENTS, HistoryOrder.BYTES, zone, sessionStart, context::ensureActive)
    return NetworkReportData(this, stats)
}

internal class ReportFindings(
    val highlights: Map<String, ReportEvidence>,
    val rules: List<ReportEvidence>,
    val decisions: List<ReportEvidence>,
)

internal suspend fun HistoryResult.reportFindings(catalog: DomainCatalog = DomainCatalog.bundled): ReportFindings {
    val context = currentCoroutineContext()
    val rules = mutableMapOf<String, MutableList<HistoryEntry>>()
    val decisions = mutableMapOf<String, MutableList<HistoryEntry>>()
    val groups = linkedMapOf(
        "Background" to HistoryQuery(filters = setOf(HistoryFilter.BACKGROUND)),
        "Direct internet" to HistoryQuery(filters = setOf(HistoryFilter.DIRECT_PUBLIC)),
        "Ads and tracking" to HistoryQuery().trackersByApp().copy(group = HistoryField.ROW),
        "DNS lookups" to HistoryQuery(filters = setOf(HistoryFilter.DNS)),
        "Blocked" to HistoryQuery(filters = setOf(HistoryFilter.BLOCKED)),
        "Failed" to HistoryQuery(filters = setOf(HistoryFilter.FAILED)),
    )
    val entries = groups.mapValues { mutableListOf<HistoryEntry>() }
    val totals = groups.mapValues { TrafficSummary() }
    val names = HistoryDomains(catalog)
    for ((index, event) in matching.withIndex()) {
        if (index % 256 == 0) context.ensureActive()
        for ((title, selector) in groups) {
            val matches = if (selector.trackingOnly) names.lookup(event.domain)?.category?.tracking == true
                else selector.filters.first().matches(event)
            if (matches) {
                entries.getValue(title).add(event)
                totals.getValue(title).add(event)
            }
        }
        val details = event.diagnostics
        val metadata = if (details.contains("\"matches\"") || details.contains("\"interactive\""))
            event.detailFields() else null
        // The deciding rule can be outside a long, truncated list of matches.
        if (event.rule.isNotEmpty()) rules.getOrPut(event.rule) { mutableListOf() }.add(event)
        for (name in metadata?.values("matches")?.distinct().orEmpty()) if (name.isNotEmpty() && name != event.rule)
            rules.getOrPut(name) { mutableListOf() }.add(event)
        val decision = metadata?.text("interactive").orEmpty()
        if (decision.isNotEmpty()) {
            val action = if (event.status == "blocked" && !event.refusedAnswer && event.reason != "Data budget") "Blocked" else "Approved"
            val label = when (decision) {
                "once" -> "$action once"
                "temporary" -> "$action temporarily"
                "saved" -> "$action by saved decision"
                "timeout" -> "$action after timeout"
                "dns" -> "$action for DNS"
                else -> "$action · $decision"
            }
            decisions.getOrPut(label) { mutableListOf() }.add(event)
        }
    }
    fun Map<String, List<HistoryEntry>>.rank() = map { ReportEvidence(it.key, it.value) }
        .sortedByDescending { it.events.size }
    return ReportFindings(entries.mapValues { (title, events) ->
        ReportEvidence(title, events, groups.getValue(title), totals.getValue(title))
    }, rules.rank(), decisions.rank())
}

internal fun HistoryQuery.reportScope(labels: Map<String, String>) = buildList {
    if (appGroup != null || individualApps.isNotEmpty()) {
        val names = listOfNotNull(appGroup?.label) + individualApps.map { HistoryField.APP.display(it, labels) }
        add((if (excludingApps) "Hide " else "") + names.joinToString())
    }
    for ((field, value) in exact) if (field != HistoryField.APP) add("${field.title} · ${field.display(value, labels)}")
    if (categories.isNotEmpty()) add(if (trackingOnly) "Ads and tracking" else categories.joinToString())
    if (countries.isNotEmpty()) add(countries.joinToString { countryLabel(it) })
    for (response in dnsResponses) add(response.title)
    for (filter in filters) add(filter.title)
}.joinToString("  ·  ")
