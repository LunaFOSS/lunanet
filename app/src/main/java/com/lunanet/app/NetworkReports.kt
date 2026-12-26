package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.ZoneId

internal class ReportRequest(val subject: ReportSubject?, val period: HistoryQuery, val labels: Map<String, String>)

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

internal class ReportContext(
    val app: NetApplication, val snapshot: ReportSnapshot?, val available: Set<DatabaseSource>,
    val labels: Map<String, String>, private val sessionStart: Long,
    val profile: Doc?, val edit: (RuleDraft) -> Unit, val delete: (String) -> Unit,
) {
    fun periods(period: HistoryPeriod) = HistoryPeriod.entries.filter {
        it != HistoryPeriod.SESSION || sessionStart > 0 || period == it
    }

    fun valid(query: HistoryQuery) = query.period != HistoryPeriod.CUSTOM ||
        query.window(snapshot?.now ?: System.currentTimeMillis(), snapshot?.zone ?: ZoneId.systemDefault(), sessionStart) != null
}

@Composable
internal fun NetworkReports(
    app: NetApplication, request: ReportRequest, state: HistoryState, profile: Doc?, trackers: ActivityTrackers,
    edit: (RuleDraft) -> Unit, delete: (String) -> Unit, close: () -> Unit,
) {
    val databases by app.ipDatabases.collectAsStateWithLifecycle()
    val available = availableDatabases()
    val deletion by app.history.deletion.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    // New traffic doesn't reorder an open investigation. A manual deletion or a new
    // session invalidates the snapshot. Automatic expiry is checked again in evidence.
    val completed = deletion?.takeIf { !it.running && !it.capturesOnly }
    var period by remember(request) { mutableStateOf(request.period) }
    val snapshot by key(request, refresh, state.sessionStart, databases, trackers, completed) {
        produceState<ReportSnapshot?>(null) {
            value = withContext(Dispatchers.Default) { reportSnapshot(state, databases, trackers) }
        }
    }
    val context = remember(app, snapshot, available, request, state.sessionStart, profile, edit, delete) {
        ReportContext(app, snapshot, available, request.labels, state.sessionStart, profile, edit, delete)
    }
    val reload = { refresh += 1 }
    if (request.subject == null) ReportGroups(context, snapshot?.rows, period, null, close,
        change = { period = it }, refresh = reload)
    else SubjectReport(context, request.subject, period, { period = it }, close, reload)
}

internal val breakdowns = linkedMapOf(
    HistoryField.APP to "Apps", HistoryField.DESTINATION to "Destinations", HistoryField.DOMAIN to "Domains",
    HistoryField.IP to "IP addresses", HistoryField.COUNTRY to "Countries", HistoryField.COMPANY to "Companies",
    HistoryField.SERVICE to "Services", HistoryField.CATEGORY to "Categories",
    HistoryField.OPERATOR to "Network operators", HistoryField.ASN to "Autonomous systems",
    HistoryField.TUNNEL to "Routes", HistoryField.PROVIDER to "VPN providers",
    HistoryField.NETWORK to "Networks", HistoryField.PHASE to "App activity", HistoryField.DNS_RESPONSE to "DNS responses",
    HistoryField.GHOSTERY_OWNER to "Ghostery companies", HistoryField.RADAR_OWNER to "Tracker Radar companies",
    HistoryField.GHOSTERY_CATEGORY to "Ghostery categories", HistoryField.RADAR_CATEGORY to "Tracker Radar categories",
    HistoryField.LIST to "Blocklists", HistoryField.PROTOCOL to "Transports", HistoryField.PORT to "Ports",
)

internal fun groupSelector(field: HistoryField, value: String): HistoryQuery =
    HistoryQuery(group = field).drillDown(value).copy(group = HistoryField.ROW)

private class ReportListing(val groups: List<HistoryGroup>, val labels: Map<String, String>)

private suspend fun ReportContext.listing(
    query: HistoryQuery, rows: List<HistoryEntry>, index: Boolean,
): ReportListing = withContext(Dispatchers.Default) {
    val groups = requireNotNull(snapshot).select(query, rows).groups
    val visible = if (!index) groups else groups.filterIndexed { i, group ->
        if (i % 256 == 0) ensureActive()
        query.group.reportSubject(group.name) != null
    }
    // Publish the rows and their search labels together, reusing Activity's names.
    val names = if (query.group != HistoryField.APP) emptyMap() else withContext(Dispatchers.IO) {
        val manager = app.packageManager
        visible.associate { group ->
            ensureActive()
            group.name to (labels[group.name] ?: manager.labelForApp(group.name))
        }
    }
    ReportListing(visible, names)
}

@Composable
internal fun ReportGroups(
    context: ReportContext, rows: List<HistoryEntry>?, period: HistoryQuery, initial: HistoryField?, close: () -> Unit,
    change: ((HistoryQuery) -> Unit)? = null, refresh: (() -> Unit)? = null, parent: ReportSubject? = null,
    evidence: ((HistoryQuery, String) -> Unit)? = null,
) {
    val index = initial == null
    val choices = (if (index) reportFields else breakdowns).filterKeys {
        it != parent?.field && (it.source == null || it.source in context.available || it == initial)
    }
    var field by remember { mutableStateOf(initial ?: HistoryField.APP) }
    var order by remember { mutableStateOf(HistoryOrder.BYTES) }
    var search by remember { mutableStateOf("") }
    var selected by rememberMenuState<ReportSubject?>(null, context.snapshot)
    val query = period.copy(group = field, order = order,
        filters = if (field == HistoryField.DNS_RESPONSE) setOf(HistoryFilter.DNS) else emptySet()).forReportRows(parent)
    val valid = context.valid(query)
    val result by key(context.snapshot, query) {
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
    SheetFrame(if (index) "Network reports" else "Breakdown", close, titleAction = {
        if (refresh != null) CompactAction("Refresh reports", Icons.Outlined.Refresh, onClick = refresh)
    }) {
        key(field) {
            SheetList {
                item("controls") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Pick(if (index) "Show reports for" else "Group by", field.name,
                            choices.mapKeys { it.key.name }) {
                            field = HistoryField.valueOf(it)
                            search = ""
                        }
                        if (change != null) FilterPeriod(period, context.periods(period.period), valid,
                            comparisons = false, change = change)
                        Pick("Sort by", order.name, HistoryOrder.entries.associate { it.name to it.title },
                            searchable = false) { order = HistoryOrder.valueOf(it) }
                        Field("Search ${choices[field]?.lowercase()}", search) { search = it }
                        if (field in listOf(HistoryField.OPERATOR, HistoryField.ASN))
                            Caption("The network carrying a destination IP can host many unrelated services.")
                    }
                }
                val list = visible
                if (valid && list == null) item { DelayedProgress() }
                else if (list?.isEmpty() == true) item {
                    Caption(if (search.isNotEmpty()) "No matches" else "No matching history in this period.")
                } else if (list != null) items(list, key = { "group:" + it.name }) { group ->
                    val subject = field.reportSubject(group.name)
                    val label = field.display(group.name, labels)
                    val inferred = field.usesCatalog || field in listOf(HistoryField.DOMAIN, HistoryField.DESTINATION,
                        HistoryField.GHOSTERY_OWNER, HistoryField.RADAR_OWNER, HistoryField.GHOSTERY_CATEGORY, HistoryField.RADAR_CATEGORY)
                    val title = if (inferred && group.summary.inferred > 0) "≈ $label" else label
                    val detail = with(group.summary) {
                        joinFields(requestCount(count), trafficBytes(up + down), when (order) {
                            HistoryOrder.RECENT -> timestamp(newest)
                            HistoryOrder.SENT -> "↑ ${trafficBytes(up)}"
                            HistoryOrder.RECEIVED -> "↓ ${trafficBytes(down)}"
                            HistoryOrder.BLOCKED -> "$blocked blocked"
                            HistoryOrder.FAILED -> "$failed failed"
                            HistoryOrder.DURATION -> historyDuration(duration)
                            else -> ""
                        })
                    }
                    Line(title, detail, onClick = {
                        if (index) selected = subject else evidence?.invoke(groupSelector(field, group.name), title)
                    }, leading = if (field == HistoryField.APP) ({ AppIcon(group.name) }) else null,
                        action = if (!index && subject != null) ({
                            CompactAction("Network report for $label", Icons.Outlined.Assessment) { selected = subject }
                        }) else null)
                    HorizontalDivider()
                }
            }
        }
    }
    selected?.let { subject ->
        var dates by remember(subject) { mutableStateOf(period) }
        SubjectReport(context, subject, dates, { dates = it }, { selected = null })
    }
}
