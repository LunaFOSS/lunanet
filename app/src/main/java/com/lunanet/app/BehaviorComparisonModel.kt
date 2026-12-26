package com.lunanet.app

import java.time.ZoneId
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

internal data class RecordedVersion(val name: String, val build: Long?) {
    val title get() = joinFields(name, build?.let { "Build $it" }.orEmpty())
}

internal class AppVersions(val versions: List<RecordedVersion>, val updates: Map<Long, RecordedVersion>)

internal suspend fun recordedVersions(rows: List<HistoryEntry>): Map<String, AppVersions> {
    class Versions {
        val latest = mutableMapOf<RecordedVersion, Long>()
        val updates = sortedMapOf<Long, RecordedVersion>(reverseOrder())
    }
    val apps = sortedMapOf<String, Versions>()
    for ((i, row) in rows.withIndex()) {
        if (i % 256 == 0) coroutineContext.ensureActive()
        if (row.app.isBlank() || row.appVersion.isBlank() && row.appBuild == null) continue
        val record = apps.getOrPut(row.app) { Versions() }
        val version = RecordedVersion(row.appVersion, row.appBuild)
        record.latest[version] = maxOf(record.latest[version] ?: Long.MIN_VALUE, row.time)
        row.appUpdated?.takeIf { it in 1..row.time }?.let { record.updates[it] = version }
    }
    return apps.mapValues { (_, history) ->
        AppVersions(history.latest.keys.sortedByDescending { history.latest[it] }, history.updates)
    }
}

internal data class BehaviorRange(
    val times: LongRange,
    val app: String? = null,
    val version: RecordedVersion? = null,
) {
    operator fun contains(row: HistoryEntry) = row.time in times && (app == null || row.app == app) &&
        (version == null || (row.appVersion == version.name && row.appBuild == version.build))
}

internal data class BehaviorPeriods(val before: BehaviorRange, val after: BehaviorRange) {
    companion object {
        fun dates(
            current: HistoryQuery, earlier: HistoryQuery?, now: Long, zone: ZoneId, sessionStart: Long,
        ): BehaviorPeriods? {
            val right = current.window(now, zone, sessionStart) ?: return null
            val left = if (earlier == null) {
                val start = when (current.period) {
                    HistoryPeriod.SESSION -> if (sessionStart in 1..now) sessionStart - (now + 1 - sessionStart) else return null
                    HistoryPeriod.ALL -> return null
                    else -> right.prior
                }
                start until right.start
            } else {
                val window = earlier.window(now, zone, sessionStart) ?: return null
                window.start until window.end
            }
            if (left.isEmpty() || left.last >= right.start || right.start > now) return null
            return BehaviorPeriods(BehaviorRange(left), BehaviorRange(right.start..minOf(right.end - 1, now)))
        }

        fun update(app: String, time: Long, length: Long, now: Long) = BehaviorPeriods(
            BehaviorRange((time - length) until time, app),
            BehaviorRange(time..minOf(time + length - 1, now), app),
        )

        fun versions(app: String, before: RecordedVersion, after: RecordedVersion) = BehaviorPeriods(
            BehaviorRange(Long.MIN_VALUE..Long.MAX_VALUE, app, before),
            BehaviorRange(Long.MIN_VALUE..Long.MAX_VALUE, app, after),
        )
    }
}

internal class BehaviorSample {
    val events = mutableListOf<HistoryEntry>()
    val totals = TrafficSummary()
    val segments = mutableSetOf<String>()
    var first: HistoryEntry? = null
    var last: HistoryEntry? = null
    var background = 0
    var unknownActivity = 0
    var unknownSegment = 0
    var direct = 0

    fun add(row: HistoryEntry, publicDirect: Boolean) {
        events.add(row)
        totals.add(row)
        if (row.time < (first?.time ?: Long.MAX_VALUE)) first = row
        if (row.time > (last?.time ?: Long.MIN_VALUE)) last = row
        if (row.recordingSegment.isBlank()) unknownSegment += row.count else segments += row.recordingSegment
        if (publicDirect) direct += row.count
        when (row.background) {
            true -> background += row.count
            null -> unknownActivity += row.count
            false -> Unit
        }
    }
}

internal enum class BehaviorKind(val title: String) {
    DIRECT("New direct routes to public IPs"),
    BACKGROUND("More background activity"),
    UPLOAD("Increased uploads"),
    TRACKING("New ad and tracker destinations"),
    DESTINATION("New destinations"),
    CONTACT("Newly allowed connections"),
    COMPANY("New companies"),
    OPERATOR("New network operators"),
    APP("New apps"),
    REDUCED("Reduced uploads"),
}

internal class BehaviorFinding(
    val kind: BehaviorKind,
    val value: String,
    val field: HistoryField,
    val before: Long,
    val after: Long,
    val stats: TrafficSummary,
    val seenEarlier: Boolean = false,
) {
    val query: HistoryQuery get() {
        val filter = when (kind) {
            BehaviorKind.DIRECT -> HistoryFilter.DIRECT_PUBLIC
            BehaviorKind.BACKGROUND -> HistoryFilter.BACKGROUND
            BehaviorKind.UPLOAD, BehaviorKind.REDUCED -> HistoryFilter.UPLOAD
            else -> null
        }
        val filters = if (kind == BehaviorKind.CONTACT) setOf(HistoryFilter.CONNECTIONS, HistoryFilter.ALLOWED)
            else setOfNotNull(filter)
        return HistoryQuery(exact = mapOf(this.field to value), filters = filters)
    }
}

internal class BehaviorComparisonResult(
    val before: BehaviorSample, val after: BehaviorSample,
    val findings: Map<BehaviorKind, List<BehaviorFinding>>,
    val incomplete: Boolean,
    val missingVersions: Int,
) {
    val comparable get() = before.events.isNotEmpty() && after.events.isNotEmpty()
    val changedSegment get() = (before.segments + after.segments).size > 1
    val boundaryChanged get() = before.last?.recordingSegment.orEmpty().let {
        it.isNotEmpty() && after.first?.recordingSegment.orEmpty().isNotEmpty() && it != after.first?.recordingSegment
    }
}

// Track each destination separately. A DNS question or an unsuccessful attempt
// is evidence of the name, but cannot establish a successful connection.
private class DestinationActivity {
    val stats = TrafficSummary()
    var first = Long.MAX_VALUE
    var firstDirect = Long.MAX_VALUE
    var direct = 0L
    var connections = 0L
    var activityKnown = false
    var background = 0L
    var tracking = false
    var seenEarlier = false
    var directEarlier = false

    fun add(row: HistoryEntry, publicDirect: Boolean, match: DomainMatch?) {
        stats.add(row)
        first = minOf(first, row.time)
        if (publicDirect) {
            direct += row.count
            firstDirect = minOf(firstDirect, row.time)
        }
        if (!row.dns && HistoryFilter.ALLOWED.matches(row)) connections += row.count
        if (row.background != null) activityKnown = true
        if (row.background == true) background += row.count
        if (match?.category?.tracking == true) tracking = true
    }
}

private class BehaviorIndex {
    val sample = BehaviorSample()
    val destinations = mutableMapOf<String, DestinationActivity>()
    val owners = mutableMapOf<HistoryField, MutableMap<String, TrafficSummary>>()

    fun group(field: HistoryField, value: String?, row: HistoryEntry) {
        if (!value.isNullOrBlank()) owners.getOrPut(field) { mutableMapOf() }.getOrPut(value) { TrafficSummary() }.add(row)
    }
}

internal suspend fun BehaviorPeriods.compare(
    events: List<HistoryEntry>, catalog: DomainCatalog, data: ActivityValues?, incompleteSegments: Set<String> = emptySet(),
    subjectField: HistoryField? = null,
): BehaviorComparisonResult {
    val previous = BehaviorIndex()
    val current = BehaviorIndex()
    val names = HistoryDomains(catalog)
    // A domain can have different owners in different samples. A second owner
    // would replace the report's owner when the finding becomes a watch.
    val radar = if (subjectField == HistoryField.RADAR_OWNER) null else RadarValues(data, HistoryField.RADAR_OWNER, emptyMap())
    var missingVersions = 0
    for ((index, row) in events.withIndex()) {
        if (index % 256 == 0) coroutineContext.ensureActive()
        val side = when (row) {
            in before -> previous
            in after -> current
            else -> {
                if (after.version != null && row.app == after.app && row.appBuild == null && row.appVersion.isBlank())
                    missingVersions += row.count
                continue
            }
        }
        val direct = HistoryFilter.DIRECT_PUBLIC.matches(row)
        side.sample.add(row, direct)
        val match = names.lookup(row.domain)
        if (row.destination.isNotBlank()) {
            side.destinations.getOrPut(row.destination) { DestinationActivity() }.add(row, direct, match)
        }
        if (subjectField != HistoryField.APP) side.group(HistoryField.APP, row.app, row)
        if (subjectField != HistoryField.COMPANY) side.group(HistoryField.COMPANY, match?.company, row)
        if (!row.dns && subjectField != HistoryField.OPERATOR)
            side.group(HistoryField.OPERATOR, data?.value(HistoryField.OPERATOR, row), row)
        if (row.domain.isNotEmpty()) {
            if (subjectField != HistoryField.GHOSTERY_OWNER)
                side.group(HistoryField.GHOSTERY_OWNER, data?.value(HistoryField.GHOSTERY_OWNER, row), row)
            if (radar != null) for (owner in radar[row.domain]) side.group(HistoryField.RADAR_OWNER, owner, row)
        }
    }
    val changes = mutableMapOf<BehaviorKind, MutableList<BehaviorFinding>>()
    fun result() = BehaviorComparisonResult(previous.sample, current.sample, changes,
        listOf(previous, current).any { it.sample.segments.any(incompleteSegments::contains) }, missingVersions)
    if (previous.sample.events.isEmpty() || current.sample.events.isEmpty()) return result()

    // A destination absent in the baseline may still be familiar in older
    // retained records, including versions outside the selected pair.
    for ((index, row) in events.withIndex()) {
        if (index % 256 == 0) coroutineContext.ensureActive()
        if (after.app != null && row.app != after.app) continue
        val activity = current.destinations[row.destination] ?: continue
        if (row.time < activity.first) activity.seenEarlier = true
        if (row.time < activity.firstDirect && activity.direct > 0 && HistoryFilter.DIRECT_PUBLIC.matches(row))
            activity.directEarlier = true
    }
    fun add(finding: BehaviorFinding) {
        changes.getOrPut(finding.kind) { mutableListOf() }.add(finding)
    }
    val knownBackground = previous.sample.totals.count > previous.sample.unknownActivity
    for ((index, entry) in current.destinations.entries.withIndex()) {
        if (index % 256 == 0) coroutineContext.ensureActive()
        val (key, next) = entry
        val prior = previous.destinations[key]
        fun finding(kind: BehaviorKind, after: Long, before: Long = 0, earlier: Boolean = false) {
            add(BehaviorFinding(kind, key, HistoryField.DESTINATION, before, after, next.stats, earlier))
        }
        if (prior == null) {
            finding(BehaviorKind.DESTINATION, next.stats.count.toLong(), earlier = next.seenEarlier)
            if (next.tracking) finding(BehaviorKind.TRACKING, next.stats.count.toLong(), earlier = next.seenEarlier)
        } else if (prior.connections == 0L && next.connections > 0) {
            finding(BehaviorKind.CONTACT, next.connections)
        }
        if (next.direct > 0 && (prior?.direct ?: 0L) == 0L)
            finding(BehaviorKind.DIRECT, next.direct, earlier = next.directEarlier)
        val background = prior?.background ?: 0L
        if (knownBackground && prior?.activityKnown != false && next.background > 0 && (background == 0L ||
                (next.background >= 2 * background && next.background - background >= 3)))
            finding(BehaviorKind.BACKGROUND, next.background, background)
        val uploaded = prior?.stats?.up ?: 0L
        if (next.stats.up != uploaded)
            finding(if (next.stats.up > uploaded) BehaviorKind.UPLOAD else BehaviorKind.REDUCED, next.stats.up, uploaded)
    }
    for ((key, prior) in previous.destinations) {
        if (key !in current.destinations && prior.stats.up > 0)
            add(BehaviorFinding(BehaviorKind.REDUCED, key, HistoryField.DESTINATION, prior.stats.up, 0, prior.stats))
    }
    for ((field, values) in current.owners) {
        coroutineContext.ensureActive()
        val kind = when (field) {
            HistoryField.OPERATOR -> BehaviorKind.OPERATOR
            HistoryField.APP -> BehaviorKind.APP
            else -> BehaviorKind.COMPANY
        }
        for ((name, stats) in values) if (previous.owners[field]?.containsKey(name) != true)
            add(BehaviorFinding(kind, name, field, 0, stats.count.toLong(), stats))
    }
    for (group in changes.values) {
        coroutineContext.ensureActive()
        group.sortByDescending { kotlin.math.abs(it.after - it.before) }
    }
    return result()
}
