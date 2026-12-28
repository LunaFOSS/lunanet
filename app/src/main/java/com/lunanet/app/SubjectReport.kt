package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.format.DateTimeFormatter

@Composable
internal fun SubjectReport(
    context: ReportContext, subject: ReportSubject, period: HistoryQuery, change: (HistoryQuery) -> Unit,
    close: () -> Unit, refresh: (() -> Unit)? = null,
) {
    val snapshot = context.snapshot
    val device = subject.field.deviceSubject
    val valid = context.valid(period)
    var comparison by rememberTransientMenuState(false, snapshot)
    var policies by rememberMenuState(false, context.visit)
    val subjectResult by key(snapshot, subject) {
        produceState<HistoryResult?>(null) {
            if (snapshot != null) value = withContext(Dispatchers.Default) { snapshot.select(subject.query) }
        }
    }
    val all = subjectResult
    val rows = all?.matching
    val title = when {
        subject.app -> context.labels[subject.value] ?: appDisplayName(subject.value)
        device -> context.labels[deviceLabelKey(subject.value)] ?:
            subject.field.display(subject.value, buildMap { rows?.firstOrNull()?.device?.addLabels(this) })
        else -> subject.value
    }
    val query = period.copy(group = if (subject.app) HistoryField.ROW else HistoryField.APP)
    val data by key(snapshot, query, rows != null) {
        produceState<NetworkReportData?>(null) {
            if (valid && snapshot != null && all != null) value = withContext(Dispatchers.Default) {
                val result = if (query == HistoryQuery()) all else snapshot.select(query, all.matching)
                result.reportData(query, snapshot.zone, snapshot.sessionStart)
            }
        }
    }
    val report = data
    val events = report?.result?.matching.orEmpty()
    // Show totals and the interactive chart before loading the domain catalog
    // and parsing individual rule decisions.
    val findings by key(report) {
        produceState<ReportFindings?>(null) {
            if (report != null && events.isNotEmpty()) value = withContext(Dispatchers.Default) {
                report.result.reportFindings()
            }
        }
    }
    var evidence by rememberTransientMenuState<ReportEvidence?>(null, snapshot)
    val open: (ReportEvidence) -> Unit = { evidence = it }
    var selection by rememberTransientMenuState<ReportSelection?>(null, snapshot)
    var breakdown by rememberMenuState<HistoryField?>(null, context.visit)
    var recurring by rememberTransientMenuState(false, snapshot)
    var page by rememberMenuState<ProtectionPage?>(null)
    var matches by rememberTransientMenuState<List<ReportEvidence>?>(null, snapshot)
    val patterns by key(report) {
        produceState<List<RecurringTraffic>?>(null) {
            if (snapshot?.partial == false && events.isNotEmpty())
                value = withContext(Dispatchers.Default) { recurringTraffic(events) }
        }
    }
    Sheet(if (subject.app) "App report" else if (device) "${subject.field.title} report" else "Organization report", close, titleAction = {
        if (refresh != null) CompactAction("Refresh report", Icons.Outlined.Refresh, onClick = refresh)
    }) {
        PageColumns(first = {
            Panel {
                val inferred = report?.result?.total?.inferred ?: 0
                val byName = subject.field == HistoryField.COMPANY || subject.field == HistoryField.RADAR_OWNER ||
                    subject.field == HistoryField.GHOSTERY_OWNER
                Line(title, if (subject.app) subject.value else joinFields(subject.field.title,
                    if (byName && inferred > 0) "≈ $inferred inferred" else ""),
                    icon = if (device) Icons.Outlined.Devices else Icons.Outlined.Business,
                    leading = if (subject.app) ({ AppIcon(subject.value, 36.dp) }) else null)
                context.Progress()
                FilterPeriod(period, context.periods(period.period), valid, comparisons = false, change = change)
                if (valid && report == null) DelayedProgress()
                if (report != null && events.isEmpty()) Caption(if (snapshot?.partial == true)
                    "No matches in the events loaded so far." else "No matching history in this period.")
                if (snapshot != null && report != null && events.isNotEmpty()) key(report) {
                    ReportChart(report, snapshot, open) { selection = it }
                }
            }
            if (report != null || !valid) Panel {
                if (snapshot?.partial == false && valid && rows != null && rows.isNotEmpty()) {
                    Line("Compare activity", if (subject.app) "Time periods and app updates" else "Time periods and app versions",
                        Icons.AutoMirrored.Outlined.CompareArrows, { comparison = true })
                }
                if (events.isNotEmpty() && snapshot?.partial == false) {
                    val detail = when (val size = patterns?.size) {
                        null -> "Checking…"
                        0 -> "No patterns found"
                        1 -> "1 pattern"
                        else -> "$size patterns"
                    }
                    Line("Recurring traffic", detail, Icons.Outlined.Repeat, { recurring = true })
                }
                if (events.isNotEmpty()) ReportLinks(includeTimeline = false) { page = it }
                if (subject.app && context.profile != null) Line("Rules and approvals",
                    context.profile.name, Icons.Outlined.Shield, { policies = true })
            }
        }, second = {
            if (report != null && events.isNotEmpty()) {
                val details = findings
                if (details == null) DelayedProgress()
                else ReportSections(context, subject, report.statistics, details, open,
                    select = { selection = it }, group = { breakdown = it }, matches = { matches = it })
            }
        })
    }
    page?.let { ProtectionReport(context, it, rows, period, subject, refresh) { page = null } }
    if (snapshot == null) return
    if (policies && context.profile != null)
        AppPolicies(context.app, context.profile, subject.value, context.edit) { policies = false }
    if (comparison && rows != null)
        BehaviorComparison(context.app, subject, rows, period, snapshot.now, snapshot.sessionStart, open,
            { comparison = false }, snapshot.incomplete, snapshot, title)
    if (recurring) RecurringReport(patterns, open, context.labels) { recurring = false }
    matches?.let { evidenceGroups ->
        context.visit.HoldEvidence()
        SheetFrame("Rules and decisions", { matches = null }) {
            SheetList {
                if (snapshot.partial) item { Caption("Partial results from the events available when the report opened.") }
                items(evidenceGroups) { item ->
                    Line(item.title, requestCount(item.events.size), onClick = { open(item) })
                    HorizontalDivider()
                }
            }
        }
    }
    breakdown?.let { field ->
        ReportGroups(context, report?.result?.matching, period, field, { breakdown = null }, parent = subject, evidence = { selector, label ->
            selection = ReportSelection(label, selector)
        })
    }
    selection?.let { choice ->
        val result by produceState<ReportEvidence?>(null, choice) {
            value = withContext(Dispatchers.Default) {
                val entries = if (choice.interval != null) events.filterIndexed { index, event ->
                    if (index % 256 == 0) ensureActive()
                    val time = period.period.timestamp(event, snapshot.now)
                    time >= choice.interval.start && time < choice.interval.end
                } else snapshot.select(choice.query.forReportRows(subject), events).matching
                ReportEvidence(choice.title, entries, choice.query.takeIf { choice.interval == null })
            }
        }
        ReportRecords(context, subject, choice.title, result) { selection = null }
    }
    evidence?.let { item -> ReportRecords(context, subject, item.title, item) { evidence = null } }
}

private class ReportSelection(val title: String, val query: HistoryQuery, val interval: ActivityBucket? = null)

@Composable
private fun ReportChart(
    report: NetworkReportData, snapshot: ReportSnapshot, open: (ReportEvidence) -> Unit,
    select: (ReportSelection) -> Unit,
) {
    val totals = report.result.total
    var counts by remember { mutableStateOf(totals.up + totals.down == 0L) }
    val all = report.result.matching
    val time = remember(snapshot) { DateTimeFormatter.ofPattern("MMM d, HH:mm")
        .withZone(snapshot.zone).format(Instant.ofEpochMilli(snapshot.now)) }
    Line(trafficBytes(totals.up + totals.down), joinFields(requestCount(totals.count), "As of $time"),
        onClick = { open(ReportEvidence("All events", all, HistoryQuery())) }) {
        Icon(Icons.Outlined.ChevronRight, "Show all events")
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("↓ ${trafficBytes(totals.down)}", color = MaterialTheme.colorScheme.primary)
        Text("↑ ${trafficBytes(totals.up)}", color = MaterialTheme.colorScheme.tertiary)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(!counts, { counts = false }, label = { Text("Data") })
        FilterChip(counts, { counts = true }, label = { Text("Events") })
    }
    TrafficBars(report.statistics.timeline, counts) { bucket ->
        select(ReportSelection(bucket.label, HistoryQuery(), bucket))
    }
}

@Composable
private fun ReportSections(
    context: ReportContext, subject: ReportSubject, statistics: ActivityStatistics, report: ReportFindings,
    open: (ReportEvidence) -> Unit,
    select: (ReportSelection) -> Unit, group: (HistoryField) -> Unit, matches: (List<ReportEvidence>) -> Unit,
) {
    Section("Highlights")
    Panel {
        for ((title, item) in report.highlights) {
            if (item.events.isEmpty()) continue
            val summary = requireNotNull(item.summary)
            val caption = joinFields(requestCount(summary.count),
                if (summary.up + summary.down > 0) trafficBytes(summary.up + summary.down) else "",
                if (summary.inferred > 0 && item.query?.trackingOnly == true) "${summary.inferred} inferred" else "")
            Line(title, caption, onClick = { open(item) })
        }
        Line("Explore all activity", "Routes, networks, DNS, ports and more", Icons.Outlined.Tune,
            { group(HistoryField.TUNNEL) })
    }
    @Composable fun Leaders(field: HistoryField, items: List<HistoryGroup>) {
        if (items.isEmpty()) return
        Section(reportBreakdowns.getValue(field))
        Panel {
            for (row in items) {
                val app = field == HistoryField.APP
                val title = if (app) context.labels[row.name] ?: appDisplayName(row.name) else field.display(row.name, emptyMap())
                val detail = joinFields(trafficBytes(row.summary.up + row.summary.down), requestCount(row.summary.count))
                val name = if (!app && row.summary.inferred > 0) "≈ $title" else title
                Line(name, detail, leading = if (app) ({ AppIcon(row.name) }) else null,
                    onClick = { select(ReportSelection(name, groupSelector(field, row.name))) })
            }
            Line("All ${reportBreakdowns.getValue(field).lowercase()}", icon = Icons.AutoMirrored.Outlined.List, onClick = { group(field) })
        }
    }
    if (!subject.app) Leaders(HistoryField.APP, statistics.apps)
    Leaders(HistoryField.DESTINATION, statistics.destinations)
    Section("Breakdown")
    Panel {
        for (field in listOf(HistoryField.TUNNEL, HistoryField.PROVIDER, HistoryField.COUNTRY, HistoryField.COMPANY,
            HistoryField.SERVICE, HistoryField.OPERATOR, HistoryField.ASN, HistoryField.GHOSTERY_OWNER, HistoryField.RADAR_OWNER)) {
            if (field == subject.field || field.source != null && field.source !in context.available) continue
            Line(reportBreakdowns.getValue(field), onClick = { group(field) }) { Icon(Icons.Outlined.ChevronRight, null) }
        }
        if (report.rules.isNotEmpty()) Line("Matched rules", report.rules.first().title, onClick = { matches(report.rules) })
        if (report.decisions.isNotEmpty()) Line("Firewall decisions", report.decisions.first().title, onClick = { matches(report.decisions) })
    }
}
