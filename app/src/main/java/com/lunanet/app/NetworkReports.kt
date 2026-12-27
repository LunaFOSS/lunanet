package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.ZoneId

internal class ReportRequest(
    val subject: ReportSubject?, val period: HistoryQuery, val labels: Map<String, String>,
    val page: ProtectionPage? = null, val recordsTitle: String? = null,
)

internal fun HistoryQuery.reportPeriod(daily: Boolean) =
    if (daily && period.requiresExactTime) HistoryQuery() else HistoryQuery(period = period, from = from, through = through)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReportAppIcon(pkg: String, label: String, open: ((ReportSubject) -> Unit)?) {
    if (open == null || pkg.isBlank()) return AppIcon(pkg)
    val action = "Network report for $label"
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(action) } }, state = rememberTooltipState(),
    ) {
        IconButton({ open(ReportSubject(HistoryField.APP, pkg)) },
            Modifier.size(40.dp).semantics { contentDescription = action }) { AppIcon(pkg) }
    }
}

// A finished restore may replace the preview, but never change the evidence
// behind a chart interval or a finding while the user is inspecting it.
internal class ReportVisit {
    private var inspections by mutableIntStateOf(0)

    @Composable
    fun HoldEvidence() {
        DisposableEffect(this) {
            inspections++
            onDispose { inspections-- }
        }
    }

    suspend fun awaitEvidenceClosed() {
        snapshotFlow { inspections }.first { it == 0 }
    }
}

internal class ReportContext(
    val app: NetApplication, val snapshot: ReportSnapshot?, val available: Set<DatabaseSource>,
    val labels: Map<String, String>, private val sessionStart: Long,
    val profile: Doc?, val edit: (RuleDraft) -> Unit, val delete: (String) -> Unit,
    val visit: ReportVisit,
) {
    fun periods(period: HistoryPeriod) = HistoryPeriod.entries.filter {
        it != HistoryPeriod.SESSION || sessionStart > 0 || period == it
    }

    fun valid(query: HistoryQuery) = query.period != HistoryPeriod.CUSTOM ||
        query.window(snapshot?.now ?: System.currentTimeMillis(), snapshot?.zone ?: ZoneId.systemDefault(), sessionStart) != null

    @Composable
    fun Progress() {
        if (snapshot?.partial != true) return
        val state by app.history.state.collectAsStateWithLifecycle()
        if (state.restoring) {
            Caption("Partial results. Reports update when loading finishes.")
            HistoryProgress(state)
        } else Caption("Partial results. Updating reports…")
    }
}

@Composable
internal fun NetworkReports(
    app: NetApplication, request: ReportRequest, state: HistoryState, profile: Doc?, trackers: ActivityTrackers,
    edit: (RuleDraft) -> Unit, delete: (String) -> Unit, close: () -> Unit,
) {
    if (!state.recordingReady) {
        Sheet(request.recordsTitle ?: request.page?.title ?: "Network reports", close) {
            if (state.error != null) Caption(state.error) else HistoryProgress(state)
        }
        return
    }
    val databases by app.ipDatabases.collectAsStateWithLifecycle()
    val available = availableDatabases()
    val deletion by app.history.deletion.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    // New traffic doesn't reorder an open investigation. A manual deletion or a new
    // session invalidates the snapshot. Automatic expiry is checked again in evidence.
    val completed = deletion?.takeIf { !it.running && !it.capturesOnly }
    var period by retain(request) { mutableStateOf(request.period) }
    val revision by app.databases.revision.collectAsStateWithLifecycle()
    val visit = retain(request, state.sessionStart, revision, completed) { ReportVisit() }
    val snapshot by key(visit, databases, trackers, refresh) {
        // Take the first available page, then the complete archive. Intermediate
        // pages update progress without repeatedly cancelling a large report.
        produceState<ReportSnapshot?>(null, state.ready, state.restoring && state.events.isEmpty()) {
            val next = withContext(Dispatchers.Default) { reportSnapshot(state, databases, trackers) }
            if (value != null) visit.awaitEvidenceClosed()
            value = next
        }
    }
    val context = remember(app, snapshot, available, visit, profile, edit, delete) {
        ReportContext(app, snapshot, available, request.labels, state.sessionStart, profile, edit, delete, visit)
    }
    val reload = { refresh += 1 }
    if (request.recordsTitle != null) {
        val data by key(snapshot, request) {
            produceState<ReportEvidence?>(null) {
                val current = context.snapshot ?: return@produceState
                value = withContext(Dispatchers.Default) {
                    ReportEvidence(request.recordsTitle, current.select(request.period).matching, request.period, showRoute = true)
                }
            }
        }
        ReportRecords(context, null, request.recordsTitle, data, close)
    } else if (request.page != null) ProtectionReport(context, request.page, snapshot?.rows, period, null, reload, close)
    else if (request.subject == null) ReportGroups(context, snapshot?.rows, period, null, close,
        change = { period = it }, refresh = reload)
    else SubjectReport(context, request.subject, period, { period = it }, close, reload)
}

internal val breakdowns = linkedMapOf(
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

internal fun groupSelector(field: HistoryField, value: String): HistoryQuery =
    HistoryQuery(group = field).drillDown(value).copy(group = HistoryField.ROW)

private class ReportListing(val groups: List<HistoryGroup>, val labels: Map<String, String>, val total: TrafficSummary)

private suspend fun ReportContext.listing(
    query: HistoryQuery, rows: List<HistoryEntry>, index: Boolean,
): ReportListing = withContext(Dispatchers.Default) {
    val result = requireNotNull(snapshot).select(query, rows)
    val groups = result.groups
    val visible = if (!index) groups else groups.filterIndexed { i, group ->
        if (i % 256 == 0) ensureActive()
        query.group.reportSubject(group.name) != null
    }
    // Publish the rows and their search labels together, reusing Activity's names.
    val names = if (query.group.deviceSubject) buildMap {
        for ((i, row) in result.matching.withIndex()) {
            if (i % 256 == 0) ensureActive()
            row.device?.addLabels(this)
        }
    } else if (query.group != HistoryField.APP) emptyMap() else withContext(Dispatchers.IO) {
        val manager = app.packageManager
        visible.associate { group ->
            ensureActive()
            group.name to (labels[group.name] ?: manager.labelForApp(group.name))
        }
    }
    ReportListing(visible, names, result.total)
}

@Composable
internal fun ReportGroups(
    context: ReportContext, rows: List<HistoryEntry>?, period: HistoryQuery, initial: HistoryField?, close: () -> Unit,
    change: ((HistoryQuery) -> Unit)? = null, refresh: (() -> Unit)? = null, parent: ReportSubject? = null,
    routePage: ProtectionPage? = null,
    evidence: ((HistoryQuery, String) -> Unit)? = null,
) {
    val index = initial == null
    val fields = routePage?.groupFields?.associateWith { it.title } ?: if (index) reportFields else breakdowns
    val choices = fields.filterKeys {
        it != parent?.field && (it.source == null || it.source in context.available || it == initial)
    }
    var field by retain { mutableStateOf(initial ?: HistoryField.APP) }
    var attempts by retain { mutableStateOf(false) }
    var order by retain { mutableStateOf(if (routePage == ProtectionPage.DNS) HistoryOrder.COUNT else HistoryOrder.BYTES) }
    var search by retain { mutableStateOf("") }
    var selected by rememberMenuState<ReportSubject?>(null, context.visit)
    var page by rememberMenuState<ProtectionPage?>(null)
    val base = routePage?.query(period, attempts) ?: if (field == HistoryField.DNS_RESPONSE)
        period.withKind(HistoryFilter.DNS) else period
    val query = base.copy(group = field, order = if (attempts) HistoryOrder.COUNT else order).forReportRows(parent)
    val valid = context.valid(query)
    val result by key(context.snapshot, query, rows != null) {
        produceState<ReportListing?>(null) {
            if (valid && rows != null && context.snapshot != null) value = context.listing(query, rows, index)
        }
    }
    val groups = result?.groups
    val labels = result?.labels.orEmpty()
    val term = search.trim()
    val visible by key(result) {
        produceState(groups?.takeIf { term.isEmpty() }, term) {
            if (groups != null) value = if (term.isEmpty()) groups else withContext(Dispatchers.Default) {
                groups.filterIndexed { i, group ->
                    if (i % 256 == 0) ensureActive()
                    group.name.contains(term, true) || query.group.display(group.name, labels).contains(term, true)
                }
            }
        }
    }
    SheetFrame(routePage?.title ?: if (index) "Network reports" else "Breakdown", close, titleAction = {
        if (refresh != null) CompactAction("Refresh reports", Icons.Outlined.Refresh, onClick = refresh)
    }) {
        key(field, attempts) {
            SheetList {
                item("controls") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        context.Progress()
                        if (index) ReportLinks(includeTimeline = true) { page = it }
                        if (routePage != null && parent != null)
                            Caption(if (parent.app) context.labels[parent.value] ?: appDisplayName(parent.value)
                                else parent.field.display(parent.value, context.labels))
                        if (routePage == ProtectionPage.DIRECT) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(!attempts, { attempts = false; search = "" }, { Text("VPN skipped") })
                                FilterChip(attempts, { attempts = true; search = "" }, { Text("Attempts only") })
                            }
                            if (attempts) Caption("Pending or failed attempts outside the VPN. A backup route may have worked.")
                        }
                        Panel {
                            val group: @Composable () -> Unit = {
                                Pick(if (index) "Show reports for" else "Group by", field.name,
                                    choices.mapKeys { it.key.name }) {
                                    field = HistoryField.valueOf(it)
                                    search = ""
                                }
                            }
                            if (attempts) group() else ActivityPickers(first = group, second = {
                                Pick("Sort by", order.name, HistoryOrder.entries.associate { it.name to it.title },
                                    searchable = false) { order = HistoryOrder.valueOf(it) }
                            })
                            if (change != null) {
                                HorizontalDivider()
                                FilterPeriod(period, context.periods(period.period), valid, comparisons = false, change = change)
                            }
                        }
                        if (routePage == null || search.isNotEmpty() || (groups?.size ?: 0) > 6)
                            SearchField("Search ${choices[field]?.lowercase()}", search) { search = it }
                        val total = result?.total
                        if (routePage != null && total != null && total.count > 0 && term.isEmpty()) {
                            val title = if (attempts) "Attempts outside the VPN" else routePage.title
                            TextButton({ evidence?.invoke(query.copy(group = HistoryField.ROW), title) }) {
                                Text(joinFields("Show all ${requestCount(total.count)}",
                                    if (attempts) "" else trafficBytes(total.up + total.down)))
                            }
                        }
                        if (field in listOf(HistoryField.OPERATOR, HistoryField.ASN))
                            Caption("The network carrying a destination IP can host many unrelated services.")
                    }
                }
                val list = visible
                if (valid && list == null) item { DelayedProgress() }
                else if (list?.isEmpty() == true) item {
                    Caption(when {
                        context.snapshot?.partial == true -> "No matches in the events loaded so far."
                        search.isNotEmpty() -> "No matches"
                        attempts -> "No pending or failed attempts outside the VPN in this period."
                        routePage == ProtectionPage.DIRECT -> "No recorded traffic outside the VPN in this period."
                        routePage == ProtectionPage.DNS -> "No recorded DNS lookups in this period."
                        else -> "No matching history in this period."
                    })
                } else if (list != null) items(list, key = { "group:" + it.name }) { group ->
                    val subject = field.reportSubject(group.name)
                    val label = field.display(group.name, labels)
                    val inferred = field.usesCatalog || field in listOf(HistoryField.DOMAIN, HistoryField.DESTINATION,
                        HistoryField.GHOSTERY_OWNER, HistoryField.RADAR_OWNER, HistoryField.GHOSTERY_CATEGORY, HistoryField.RADAR_CATEGORY)
                    val title = if (inferred && group.summary.inferred > 0) "≈ $label" else label
                    val detail = with(group.summary) {
                        if (attempts) requestCount(count) else joinFields(requestCount(count), trafficBytes(up + down), when (order) {
                            HistoryOrder.RECENT -> timestamp(newest)
                            HistoryOrder.SENT -> "↑ ${trafficBytes(up)}"
                            HistoryOrder.RECEIVED -> "↓ ${trafficBytes(down)}"
                            HistoryOrder.BLOCKED -> "$blocked blocked"
                            HistoryOrder.FAILED -> "$failed failed"
                            HistoryOrder.DURATION -> historyDuration(duration)
                            else -> if (routePage == ProtectionPage.DNS) joinFields(
                                if (blocked > 0) "$blocked blocked" else "", if (failed > 0) "$failed failed" else "") else ""
                        })
                    }
                    Line(title, detail, onClick = {
                        if (index) selected = subject
                        else if (routePage != null) evidence?.invoke(query.drillDown(group.name), title)
                        else evidence?.invoke(groupSelector(field, group.name), title)
                    }, leading = if (field == HistoryField.APP) ({ AppIcon(group.name) }) else null,
                        action = if (!index && subject != null) ({
                            CompactAction("Network report for $label", Icons.Outlined.Assessment) { selected = subject }
                        }) else null)
                    HorizontalDivider()
                }
            }
        }
    }
    page?.let { ProtectionReport(context, it, rows, period, null, refresh) { page = null } }
    selected?.let { subject ->
        var dates by remember(subject) { mutableStateOf(period) }
        SubjectReport(context, subject, dates, { dates = it }, { selected = null }, refresh)
    }
}
