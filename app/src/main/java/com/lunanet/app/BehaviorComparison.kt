package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private enum class ComparisonMode(val title: String) {
    DATES("Time periods"), UPDATE("Before and after an update"), VERSIONS("App versions")
}

private val durations = linkedMapOf(
    "1" to "1 hour", "24" to "24 hours", "168" to "7 days", "720" to "30 days",
)

@Composable
internal fun BehaviorComparison(
    app: NetApplication, subject: ReportSubject, events: List<HistoryEntry>, query: HistoryQuery,
    now: Long, sessionStart: Long, open: (ReportEvidence) -> Unit, close: () -> Unit,
    incompleteSegments: Set<String> = emptySet(), snapshot: ReportSnapshot? = null, title: String? = null,
) {
    val zone = remember(snapshot) { snapshot?.zone ?: ZoneId.systemDefault() }
    val generation = remember(events) { Any() }
    val versions by produceState<Map<String, AppVersions>?>(null, events) {
        value = withContext(Dispatchers.Default) { recordedVersions(events) }
    }
    Sheet("Compare activity", close, titleAction = { ComparisonHelp() }) {
        var mode by remember { mutableStateOf(ComparisonMode.DATES) }
        var current by remember { mutableStateOf(when (query.period) {
            HistoryPeriod.ALL -> HistoryQuery(period = HistoryPeriod.TODAY)
            HistoryPeriod.RECENT -> HistoryQuery(period = HistoryPeriod.FIVE_MINUTES)
            else -> query
        }) }
        var earlier by remember { mutableStateOf<HistoryQuery?>(null) }
        var selectedApp by remember { mutableStateOf<String?>(null) }
        val packages = versions.orEmpty()
        val eligible = remember(versions, mode) {
            packages.filterValues {
                when (mode) {
                    ComparisonMode.UPDATE -> it.updates.isNotEmpty()
                    ComparisonMode.VERSIONS -> it.versions.size > 1
                    ComparisonMode.DATES -> false
                }
            }
        }
        val packageName = selectedApp?.takeIf { it in eligible } ?: eligible.keys.firstOrNull()
        val appVersions = packages[packageName]
        val builds = appVersions?.versions.orEmpty()
        val updates = appVersions?.updates.orEmpty()
        var update by remember(packageName) { mutableStateOf<Long?>(null) }
        val boundary = update?.takeIf { it in updates } ?: updates.keys.firstOrNull()
        var hours by remember { mutableStateOf("24") }
        var first by remember(packageName) { mutableStateOf<RecordedVersion?>(null) }
        var second by remember(packageName) { mutableStateOf<RecordedVersion?>(null) }
        val before = first?.takeIf { it in builds } ?: builds.getOrNull(1)
        val after = second?.takeIf { it in builds } ?: builds.firstOrNull()
        val periods = when (mode) {
            ComparisonMode.DATES -> BehaviorPeriods.dates(current, earlier, now, zone, sessionStart)
            ComparisonMode.UPDATE -> if (boundary == null || packageName == null) null
                else BehaviorPeriods.update(packageName, boundary, hours.toLong() * 3_600_000L, now)
            ComparisonMode.VERSIONS -> if (packageName == null || before == null || after == null || before == after) null
                else BehaviorPeriods.versions(packageName, before, after)
        }
        PageColumns(first = {
            Panel {
                if (subject.app) {
                    Line(title ?: appDisplayName(subject.value), leading = { AppIcon(subject.value) })
                } else {
                    Line(title ?: subject.value, subject.field.title)
                }
                HorizontalDivider()
                Pick("Compare", mode.name, ComparisonMode.entries.associate { it.name to it.title }) {
                    mode = ComparisonMode.valueOf(it)
                }
                if (mode == ComparisonMode.DATES) {
                    val choices = HistoryPeriod.entries.filter { it.supportsComparison ||
                        (it == HistoryPeriod.SESSION && sessionStart > 0) }
                    Pick("After", current.period.name, choices.associate { it.name to it.title }) {
                        current = current.withPeriod(HistoryPeriod.valueOf(it))
                    }
                    if (current.period == HistoryPeriod.CUSTOM) DateFields(current) { current = it }
                    Pick("Before", earlier?.period?.name.orEmpty(),
                        mapOf("" to "Previous period", HistoryPeriod.CUSTOM.name to "Date range")) {
                        earlier = if (it.isEmpty()) null else earlier ?: previousDates(current, now, zone, sessionStart)
                    }
                    earlier?.let { DateFields(it) { next -> earlier = next } }
                } else if (versions != null) {
                    if (!subject.app && packageName != null) {
                        val labels = rememberAppNames(eligible.keys)
                        Pick("App", packageName, eligible.keys.associateWith { joinFields(labels[it].orEmpty(), it) }) {
                            selectedApp = it
                        }
                    }
                    if (mode == ComparisonMode.UPDATE && boundary != null) {
                        Pick("Update", boundary.toString(), updates.entries.associate { (time, version) ->
                            time.toString() to joinFields(timestamp(time), version.title)
                        }) { update = it.toLong() }
                        Pick("Time on each side", hours, durations) { hours = it }
                        if (now - boundary < hours.toLong() * 3_600_000L)
                            Caption("The period after this update is still in progress.")
                    }
                    if (mode == ComparisonMode.VERSIONS && builds.size >= 2) {
                        val options = builds.indices.associate { it.toString() to builds[it].title }
                        Pick("Before", builds.indexOf(before).toString(), options) { first = builds[it.toInt()] }
                        Pick("After", builds.indexOf(after).toString(), options) { second = builds[it.toInt()] }
                    }
                }
            }
            if (periods == null) when {
                mode == ComparisonMode.DATES -> Caption("Choose valid dates. The earlier period must end before the other begins.")
                versions == null -> DelayedProgress()
                mode == ComparisonMode.UPDATE -> Caption("No app update was recorded in this history.")
                builds.size < 2 -> Caption("Luna needs activity from two recorded versions of this app.")
                else -> Caption("Choose two different versions.")
            }
        }, second = {
            if (periods != null) key(generation, periods, subject) {
                ComparisonResults(app, subject.field, periods, events, incompleteSegments, now, zone, snapshot, open)
            }
        })
    }
}

private fun previousDates(current: HistoryQuery, now: Long, zone: ZoneId, sessionStart: Long): HistoryQuery {
    val previous = BehaviorPeriods.dates(current, null, now, zone, sessionStart)?.before?.times
    fun date(value: Long) = Instant.ofEpochMilli(value).atZone(zone).toLocalDate().toString()
    return HistoryQuery(period = HistoryPeriod.CUSTOM, from = date(previous?.first ?: now), through = date(previous?.last ?: now))
}

@Composable
private fun DateFields(period: HistoryQuery, edit: (HistoryQuery) -> Unit) {
    Field("From (YYYY-MM-DD)", period.from) { edit(period.copy(from = it)) }
    Field("Through (YYYY-MM-DD)", period.through) { edit(period.copy(through = it)) }
}

@Composable
private fun ComparisonHelp() {
    HelpButton("How comparisons work") {
        Caption("Luna compares retained events by start time. Updates use the time Android reported for the app. Versions include every event recorded with that version and build.")
        Section("New activity")
        Caption("New means absent in the earlier selection. DNS lookups, blocked attempts and failed connections count as observations. ≈ marks names inferred from DNS.")
        Caption("Direct routes count only allowed traffic to public IPs. New allowed connections show where Luna previously saw only lookups or unsuccessful attempts.")
        Section("Changes in volume")
        Caption("Background activity stands out when it appears for the first time or at least doubles with three more events. Uploads compare totals, including small changes.")
        Caption("A longer period or more time using an app can raise both totals. Ads and trackers use the local AdGuard categories. Company names are grouped separately by source.")
    }
}

private class ComparisonAnalysis(val result: BehaviorComparisonResult, val lookups: ActivityLookups)

@Composable
private fun ComparisonResults(
    app: NetApplication, subjectField: HistoryField, periods: BehaviorPeriods, events: List<HistoryEntry>,
    incomplete: Set<String>, now: Long, zone: ZoneId, snapshot: ReportSnapshot?, open: (ReportEvidence) -> Unit,
) {
    val analysis by produceState<ComparisonAnalysis?>(null, incomplete, snapshot) {
        value = withContext(Dispatchers.Default) {
            val lookups = snapshot?.lookups() ?: ActivityLookups(app.ipDatabases.value, ActivityTrackers { app.noBackupFilesDir })
            val result = periods.compare(events, DomainCatalog.bundled, lookups.snapshot(), incomplete, subjectField)
            ComparisonAnalysis(result, lookups)
        }
    }
    val loaded = analysis
    if (loaded == null) {
        DelayedProgress()
        return
    }
    val result = loaded.result
    var selected by rememberMenuState<BehaviorKind?>(null)
    val appFilter = periods.after.app?.let { HistoryQuery(exact = mapOf(HistoryField.APP to it)) } ?: HistoryQuery()
    Panel {
        SampleLine("Before", result.before, periods.before, zone) { open(ReportEvidence("Before", result.before.events, appFilter)) }
        HorizontalDivider()
        SampleLine("After", result.after, periods.after, zone) { open(ReportEvidence("After", result.after.events, appFilter)) }
        if (result.comparable) {
            HorizontalDivider()
            DetailField("Uploaded", "${trafficBytes(result.before.totals.up)} → ${trafficBytes(result.after.totals.up)}")
            DetailField("Direct to public IPs", "${result.before.direct} → ${result.after.direct}")
            fun activity(group: BehaviorSample) = if (group.unknownActivity == group.totals.count) "Unknown"
                else "${group.background} of ${group.totals.count - group.unknownActivity}"
            DetailField("Background", "${activity(result.before)} → ${activity(result.after)}")
        }
    }
    Coverage(result)
    if (!result.comparable) {
        Caption("Luna needs events on both sides to identify changes.")
    } else if (result.findings.isEmpty()) {
        Caption("No changes found in the behaviors checked.")
    } else {
        Section("Changes since the earlier selection")
        Panel {
            for (kind in BehaviorKind.entries) {
                val findings = result.findings[kind] ?: continue
                val first = findings.first()
                val name = if (kind == BehaviorKind.APP) appDisplayName(first.value) else first.label
                Line("${kind.title} (${findings.size})", joinFields(name, first.change()), onClick = { selected = kind })
            }
        }
    }
    selected?.let { kind ->
        val findings = result.findings[kind] ?: return@let
        FindingsList(kind, findings, { selected = null }) { finding, earlier ->
            val sample = if (earlier) result.before else result.after
            val query = finding.query.let { it.copy(exact = it.exact + appFilter.exact) }
            val rows = withContext(Dispatchers.Default) {
                val window = requireNotNull(query.window(now, zone))
                val inputs = HistoryScan(now, zone, lookups = loaded.lookups)
                buildList {
                    query.forEachMatch(sample.events, inputs, window, checkActive = { ensureActive() }) { add(it) }
                }
            }
            open(ReportEvidence(joinFields(finding.label, if (earlier) "Before" else "After"), rows, query))
        }
    }
}

@Composable
private fun SampleLine(title: String, sample: BehaviorSample, range: BehaviorRange, zone: ZoneId, open: () -> Unit) {
    val detail = range.version?.title ?: remember(range, zone) {
        val start = Instant.ofEpochMilli(range.times.first).atZone(zone)
        val end = Instant.ofEpochMilli(range.times.last).atZone(zone)
        val format = DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm")
        val through = if (start.toLocalDate() == end.toLocalDate()) DateTimeFormatter.ofPattern("HH:mm") else format
        "${start.format(format)} – ${end.format(through)}"
    }
    Line(joinFields(title, requestCount(sample.totals.count)), detail,
        description = sample.totals.domainStats(HistoryOrder.COUNT), onClick = if (sample.events.isEmpty()) null else open)
}

@Composable
private fun Coverage(result: BehaviorComparisonResult) {
    val warning = when {
        result.boundaryChanged -> "Recording changed between these periods. Some activity may be missing."
        result.changedSegment -> "These events span separate recordings. There may be gaps."
        result.incomplete -> "Some events are missing from the retained recordings."
        result.missingVersions > 0 -> "Excluded ${requestCount(result.missingVersions)} with unknown versions."
        result.before.unknownSegment + result.after.unknownSegment > 0 -> "Some events lack recording details."
        else -> ""
    }
    Panel {
        Disclosure("History coverage", warning, initiallyOpen = result.boundaryChanged) {
            if (warning.isNotEmpty()) Caption(warning)
            for ((label, sample) in listOf("Before" to result.before, "After" to result.after)) {
                if (sample.events.isEmpty()) continue
                Section(label)
                DetailField("First event", sample.first?.dateText().orEmpty())
                DetailField("Last event", sample.last?.dateText().orEmpty())
                if (sample.unknownActivity > 0) DetailField("App state unknown", requestCount(sample.unknownActivity))
                if (sample.unknownSegment > 0) DetailField("Recording unknown", requestCount(sample.unknownSegment))
                if (sample.totals.inferred > 0) DetailField("Inferred names", requestCount(sample.totals.inferred))
            }
            if (result.missingVersions > 0) DetailField("Version unknown", "${result.missingVersions} excluded")
            if (result.incomplete && result.changedSegment) Caption("Some records in these sessions are missing.")
            Caption("Only retained events are compared. A gap can hide earlier use.")
        }
    }
}

private val BehaviorFinding.label get() =
    if (stats.inferred > 0 && kind != BehaviorKind.APP && kind != BehaviorKind.OPERATOR) "≈ $value" else value

private fun BehaviorFinding.change() = when (kind) {
    BehaviorKind.UPLOAD, BehaviorKind.REDUCED -> "${trafficBytes(before)} → ${trafficBytes(after)}"
    BehaviorKind.BACKGROUND, BehaviorKind.DIRECT, BehaviorKind.CONTACT -> "$before → ${requestCount(after.toInt())}"
    BehaviorKind.COMPANY -> field.title
    else -> ""
}

@Composable
private fun FindingsList(
    kind: BehaviorKind, findings: List<BehaviorFinding>, close: () -> Unit,
    inspect: suspend (BehaviorFinding, Boolean) -> Unit,
) {
    var loading by remember { mutableStateOf<Pair<BehaviorFinding, Boolean>?>(null) }
    loading?.let { (finding, earlier) ->
        LaunchedEffect(finding, earlier) {
            inspect(finding, earlier)
            loading = null
        }
    }
    SheetFrame(kind.title, close) {
        if (loading != null) LinearProgressIndicator(Modifier.fillMaxWidth())
        var search by remember { mutableStateOf("") }
        val term = search.trim()
        val apps = remember(findings) { if (kind == BehaviorKind.APP) findings.mapTo(mutableSetOf()) { it.value } else emptySet() }
        val labels = rememberAppNames(apps)
        val filtered by produceState(findings, term, labels) {
            value = if (term.isEmpty()) findings else withContext(Dispatchers.Default) {
                findings.filterIndexed { index, finding ->
                    if (index % 256 == 0) coroutineContext.ensureActive()
                    finding.value.contains(term, true) || labels[finding.value]?.contains(term, true) == true
                }
            }
        }
        if (findings.size > 8) Column(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
            Field("Search", search) { search = it }
            if (filtered.isEmpty()) Caption("No matches")
        }
        key(term) {
            SheetList {
                items(filtered) { finding ->
                    val app = kind == BehaviorKind.APP
                    val label = if (app) labels[finding.value] ?: finding.value else finding.label
                    val counts = if (kind == BehaviorKind.DESTINATION || kind == BehaviorKind.TRACKING ||
                        kind == BehaviorKind.APP || kind == BehaviorKind.OPERATOR || kind == BehaviorKind.COMPANY)
                        finding.stats.domainStats(HistoryOrder.RECENT) else ""
                    Line(label, joinFields(finding.change(), counts),
                        description = when {
                            finding.seenEarlier -> "Seen earlier in retained history"
                            app -> finding.value
                            else -> ""
                        },
                        leading = if (app) ({ AppIcon(finding.value) }) else null,
                        onClick = { loading = finding to (finding.after == 0L) })
                    if (finding.before > 0 && finding.after > 0) {
                        TextButton(onClick = { loading = finding to true }) { Text("View earlier events") }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
