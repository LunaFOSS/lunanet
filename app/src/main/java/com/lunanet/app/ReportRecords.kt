package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val ruleFieldsFromHistory = setOf(
    HistoryField.APP, HistoryField.DESTINATION, HistoryField.DOMAIN, HistoryField.IP, HistoryField.COMPANY,
    HistoryField.CATEGORY, HistoryField.COUNTRY, HistoryField.OPERATOR, HistoryField.ASN, HistoryField.PHASE,
    HistoryField.NETWORK, HistoryField.SSID, HistoryField.PROTOCOL, HistoryField.PORT, HistoryField.SERVICE,
)

// Only targets and conditions known when forwarding starts belong in a rule.
// For an owner known only to a tracker database, use the names in the sample.
internal suspend fun HistoryQuery.reportRule(
    rows: List<HistoryEntry>, companies: Map<String, String>, selected: LookupTarget? = null,
): Doc? {
    val draft = newRule().change("route" to null, "task" to "targets")
    fun set(key: String, value: String?) {
        if (!value.isNullOrBlank()) draft.put(key, value)
    }
    if (excludingApps || selectedApps.any { it.isBlank() }) return null
    set("apps", selectedApps.joinToString(","))
    if (selected == null && exact.keys.any { it.deviceSubject }) {
        // A real IP can belong to several networks. Auto-fill a rule only
        // for one virtual endpoint and one unambiguous service, if selected.
        if (exact.keys.any { !it.deviceSubject && it != HistoryField.APP } ||
            filters.any { it != HistoryFilter.CONNECTIONS } || dnsResponses.isNotEmpty() ||
            selectedCategories.isNotEmpty() || selectedCountries.isNotEmpty()) return null
        val row = rows.firstOrNull() ?: return null
        val device = row.device ?: return null
        val service = exact[HistoryField.DEVICE_SERVICE]
        val path = exact[HistoryField.DEVICE_PATH]
        if (device.virtual.isBlank() || exact[HistoryField.DEVICE]?.let { it != device.id } == true) return null
        if (service != null && (service.isBlank() || service != device.serviceKey)) return null
        if (path != null && (path.isBlank() || path != device.pathKey)) return null
        for ((i, event) in rows.withIndex()) {
            if (i % 256 == 0) kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val saved = event.device ?: return null
            if (event.dns || saved.id != device.id || event.ip != device.virtual) return null
            if (path != null && saved.pathKey != path) return null
            if (service != null && (saved.serviceKey != service ||
                    event.protocol != row.protocol || event.destPort != row.destPort)) return null
        }
        return draft.forMappedDevice(row, service != null)
    }
    val host = exact[HistoryField.DESTINATION] ?: exact[HistoryField.DOMAIN] ?: exact[HistoryField.IP]
    val target = selected ?: host?.let { parseLookupTarget(it) ?: return null }
    if (target != null) {
        if (target.reverse) set("ips", target.value) else set("domains", "=${target.value}")
    } else if (dnsResponses.isNotEmpty() || filters.any { it != HistoryFilter.BACKGROUND && it != HistoryFilter.FOREGROUND } ||
        selectedCountries.any { it !in countryCodes } || exact.any { (field, value) ->
            value.isBlank() || field !in ruleFieldsFromHistory && field.source != DatabaseSource.RADAR &&
                field.source != DatabaseSource.GHOSTERY
        }) {
        // A status, chosen route or DNS response cannot stand in for a
        // destination. Ask for one instead of silently targeting the entire app.
        return null
    }
    set("operators", exact[HistoryField.OPERATOR])
    set("asns", exact[HistoryField.ASN]?.removePrefix("AS"))
    val company = exact[HistoryField.COMPANY]
    val companyId = if (company.isNullOrBlank()) null else companies.entries.singleOrNull { it.value == company }?.key
    if (companyId != null) {
        set("company", companyId)
        set("companyName", company)
    }
    val category = selectedCategories.singleOrNull()
    val categoryKey = DomainCategory.entries.find { it.title == category }?.key
    set("category", categoryKey)
    set("countries", selectedCountries.filter { it in countryCodes }.joinToString(","))
    set("network", exact[HistoryField.NETWORK]?.takeIf { it in ruleNetworks })
    set("ssid", exact[HistoryField.SSID])
    set("protocol", exact[HistoryField.PROTOCOL]?.takeIf { it in ruleProtocols })
    set("ports", exact[HistoryField.PORT]?.takeIf { it.toIntOrNull() in 1..65535 })
    val phase = when {
        HistoryFilter.BACKGROUND in filters -> "background"
        HistoryFilter.FOREGROUND in filters -> "foreground"
        else -> exact[HistoryField.PHASE]?.lowercase()
    }
    set("phase", phase?.takeIf { it in rulePhases })
    if (target == null && (company != null && companyId == null || selectedCategories.isNotEmpty() && categoryKey == null ||
            exact.keys.any { it == HistoryField.SERVICE || it.source in listOf(DatabaseSource.GHOSTERY, DatabaseSource.RADAR) })) {
        val sites = linkedSetOf<String>()
        for ((i, row) in rows.withIndex()) {
            if (i % 256 == 0) kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (row.domain.isNotEmpty() && row.domain !in sites)
                parseLookupTarget(row.domain)?.takeUnless { it.reverse }?.let { sites += it.value }
        }
        if (sites.isEmpty()) return null
        set("domains", sites.joinToString("\n") { "=$it" })
    }
    return draft.takeIf { it.hasRuleScope() }
}

@Composable
internal fun ReportRecords(
    context: ReportContext, subject: ReportSubject?, title: String, evidence: ReportEvidence?, close: () -> Unit,
) {
    context.visit.HoldEvidence()
    SheetFrame(title, close) {
        if (evidence == null) DelayedProgress()
        else RecordList(context, subject, evidence)
    }
}

@Composable
private fun ColumnScope.RecordList(context: ReportContext, subject: ReportSubject?, evidence: ReportEvidence) {
    if (context.snapshot == null) return
    val app = context.app
    val state by app.history.state.collectAsStateWithLifecycle()
    val retained = remember(state.removalRevision) { state.events }
    val entries by retainedSelection(evidence.events, retained)
    val labels = historyLabels(entries).ifEmpty { context.labels }
    val query = remember(subject, evidence) { evidence.query?.let { subject?.scope(it) ?: it } }
    val details = remember { mutableStateListOf<HistoryVisit>() }
    var watch by rememberMenuState<SavedActivityView?>(null)
    var report by rememberMenuState<ReportSubject?>(null)
    var chooseTarget by rememberMenuState(false)
    val open: (ReportSubject) -> Unit = { report = it }
    val targetQuery = query ?: subject?.query ?: HistoryQuery()
    val options by key(remember(entries) { Any() }) {
        produceState<Pair<Doc?, Map<String, String>>?>(null, targetQuery) {
            value = withContext(Dispatchers.Default) {
                val companies = if (HistoryField.COMPANY in targetQuery.exact)
                    DomainCatalog.bundled.companies("") else emptyMap()
                query?.reportRule(entries, companies) to companies
            }
        }
    }
    val groups = query?.reportScope(labels).orEmpty()
    @Composable fun Actions() {
        if (context.snapshot.partial) Caption("Partial results from the events available when the report opened.")
        Caption(joinFields(requestCount(entries.size), groups))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (query != null) TextButton({
                val name = listOfNotNull(subject?.let { it.field.display(it.value, labels) }, evidence.title)
                    .distinct().joinToString(" · ").lineSequence().first()
                watch = SavedActivityView(newId(), name, HistorySource.EVENTS, query.withPeriod(HistoryPeriod.TODAY))
            }) {
                Icon(Icons.Outlined.Notifications, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Watch traffic")
            }
            if ("" !in targetQuery.selectedApps) {
                TextButton({
                    val draft = options?.first
                    if (draft == null) chooseTarget = true
                    else context.edit(RuleDraft(draft, entries.first().copy(payload = null)))
                }, enabled = options != null) {
                    Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (HistoryField.DEVICE_PATH in targetQuery.exact && options?.first != null)
                        "Create rule for all paths" else "Create rule")
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
        val stacked = maxWidth / LocalDensity.current.fontScale < 390.dp
        Column {
            SheetList {
                if (entries.isNotEmpty()) item { Actions() }
                if (entries.isEmpty()) item { Caption("These events are no longer in History.") }
                items(entries, key = { it.id }) { event ->
                    val note = if (evidence.showRoute) remember(event) { event.routeNote() } else ""
                    HistoryRow(event, HistorySource.EVENTS, HistoryField.APP.display(event.app, labels), stacked,
                        open.takeUnless { subject?.app == true }, note) { details.add(HistoryVisit(event.id, HistorySource.EVENTS)) }
                }
            }
        }
    }
    watch?.let { ActivityAlertEditor(app, it, labels, creating = true) { watch = null } }
    if (chooseTarget) RuleFromDestination(entries, targetQuery, options?.second.orEmpty(),
        { chooseTarget = false }, context.edit)
    ReportDetailPages(context, details, open.takeUnless { subject?.app == true })
    report?.let {
        var period by remember(it) { mutableStateOf(HistoryQuery()) }
        SubjectReport(context, it, period, { period = it }, { report = null })
    }
}

@Composable
internal fun ReportDetailPages(
    context: ReportContext, details: MutableList<HistoryVisit>, openReport: ((ReportSubject) -> Unit)?,
) {
    val snapshot = context.snapshot ?: return
    val app = context.app
    val state by app.history.state.collectAsStateWithLifecycle()
    val deleting by app.history.deletion.collectAsStateWithLifecycle()
    var related by rememberMenuState<HistoryQuery?>(null)
    var investigating by rememberMenuState(false)
    details.lastOrNull()?.let { visit ->
        val row = state.events.firstOrNull { it.id == visit.id }
        fun back() {
            if (details.lastOrNull() === visit) details.removeAt(details.lastIndex)
        }
        if (row == null) LaunchedEffect(visit) { back() }
        else key(visit) {
            HistoryDetail(row, visit.source, app.history, context.profile, visit.sheet, ::back,
                related = { field, value -> related = groupSelector(field, value) },
                inspect = { details.add(HistoryVisit(it, HistorySource.EVENTS)) },
                delete = if (!state.ready || deleting?.running == true) null else ({ context.delete(row.id) }),
                report = openReport,
                openLibrary = { investigating = true },
                onRule = { context.edit(RuleDraft(it, row.copy(payload = null))) })
        }
    }
    related?.let { filter ->
        val data by produceState<ReportEvidence?>(null, filter) {
            value = withContext(Dispatchers.Default) {
                ReportEvidence("Related activity", snapshot.select(filter).matching, filter)
            }
        }
        ReportRecords(context, null, "Related activity", data) { related = null }
    }
    if (investigating) InvestigationsSheet(app.history, context.profile, context.edit) { investigating = false }
}

@Composable
private fun RuleFromDestination(
    rows: List<HistoryEntry>, query: HistoryQuery, companies: Map<String, String>, close: () -> Unit,
    edit: (RuleDraft) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<Pair<LookupTarget, HistoryEntry>?>(null) }
    val targets by produceState<List<Pair<LookupTarget, HistoryEntry>>?>(null, rows) {
        value = withContext(Dispatchers.Default) {
            val items = linkedMapOf<LookupTarget, HistoryEntry>()
            for ((i, row) in rows.withIndex()) {
                if (i % 256 == 0) ensureActive()
                parseLookupTarget(row.destination)?.let { items.putIfAbsent(it, row) }
            }
            items.toList()
        }
    }
    val visible by produceState(emptyList<Pair<LookupTarget, HistoryEntry>>(), targets, search) {
        value = withContext(Dispatchers.Default) {
            val term = search.trim()
            targets.orEmpty().filterIndexed { index, item ->
                if (index % 256 == 0) ensureActive()
                item.first.value.contains(term, true)
            }
        }
    }
    SheetFrame("Choose a destination", close) {
        SheetList {
            item {
                Caption("Choose which destination this rule should cover. It will apply before the connection starts.")
                if (targets == null) DelayedProgress()
                else if (targets?.isEmpty() == true) Caption("No usable destinations in these events.")
                else if ((targets?.size ?: 0) > 6) Field("Search destinations", search) { search = it }
            }
            items(visible) { item ->
                val name = item.first.value
                Line(if (item.second.inferred) "≈ $name" else name, onClick = { selected = item })
            }
        }
    }
    selected?.let { (target, row) ->
        LaunchedEffect(target) {
            val draft = query.reportRule(listOf(row), companies, target)
            selected = null
            if (draft != null) edit(RuleDraft(draft, row.copy(payload = null)))
        }
    }
}
