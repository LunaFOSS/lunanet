package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal fun HistorySource.exactFields() = HistoryField.entries.filter {
    it != HistoryField.ROW && it != HistoryField.APP && it != HistoryField.CATEGORY &&
        it != HistoryField.COUNTRY && it != HistoryField.DNS_RESPONSE && (this == HistorySource.EVENTS || !it.detailed)
}

internal data class RecordedValue(val raw: String, val title: String, val count: Int)

internal suspend fun HistoryField.recordedValues(
    rows: List<HistoryEntry>, labels: Map<String, String>, selected: String?,
    catalog: DomainCatalog? = if (usesCatalog) DomainCatalog.bundled else null,
    data: ActivityValues? = null,
    exact: Map<HistoryField, String> = emptyMap(),
): List<RecordedValue> {
    val zone = ZoneId.systemDefault()
    val counts = mutableMapOf<String, Int>()
    val names = catalog?.let(::HistoryDomains)
    val deviceNames = if (deviceSubject) mutableMapOf<String, String>() else null
    val radar = if (source == DatabaseSource.RADAR) RadarValues(data, this, exact - this) else null
    for ((i, row) in rows.withIndex()) {
        if (i % 256 == 0) coroutineContext.ensureActive()
        if (deviceNames != null) row.device?.addLabels(deviceNames)
        if (radar != null) {
            for (raw in radar[row.domain]) counts[raw] = (counts[raw] ?: 0) + row.count
        } else {
            val raw = if (source != null) data?.value(this, row) ?: continue else value(row, zone, names?.lookup(row.domain))
            counts[raw] = (counts[raw] ?: 0) + row.count
        }
    }
    return counts.map { (raw, count) -> RecordedValue(raw, display(raw, deviceNames ?: labels), count) }
        .sortedWith(compareBy<RecordedValue> { it.raw != selected }.thenBy { it.raw.isEmpty() }
            .thenByDescending { it.count }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.title })
}

@Composable
internal fun ActivityFieldFilters(
    query: HistoryQuery, source: HistorySource, rows: List<HistoryEntry>, labels: Map<String, String>,
    available: Set<DatabaseSource>, trackers: ActivityTrackers,
    change: (HistoryQuery) -> Unit,
) {
    val fields = source.exactFields().filter { it.source == null || it.source in available || it in query.exact }
    var choosing by rememberMenuState(false)
    var editing by rememberMenuState<HistoryField?>(null)
    Panel {
        for ((field, value) in query.exact) if (field in fields) {
            Line(field.title, field.display(value, labels), onClick = { editing = field }) {
                CompactAction("Remove ${field.title} filter", Icons.Outlined.Close) {
                    change(query.copy(exact = query.exact - field))
                }
            }
            HorizontalDivider()
        }
        if (fields.any { it !in query.exact }) {
            val hint = when {
                source == HistorySource.DAILY -> "Route, provider, day…"
                available.any { it.ip == null } -> "IP, domain, port, operator, tracker details…"
                DatabaseSource.CITY in available -> "IP, domain, port, operator, city…"
                else -> "IP, domain, port, operator, rule…"
            }
            Line("Match specific values", hint, Icons.Outlined.Add, { choosing = true })
        }
    }
    if (choosing) SheetFrame("Choose a field", { choosing = false }) {
        var search by remember { mutableStateOf("") }
        val term = search.trim()
        val options = fields.filter {
            it !in query.exact && (it.title.contains(term, true) || it.source?.title?.contains(term, true) == true ||
                it.name.equals(term, true))
        }
        Column(Modifier.padding(horizontal = 18.dp)) {
            Field("Search fields", search) { search = it }
            if (options.isEmpty()) Caption("No matches")
        }
        key(search) {
            SheetList {
                items(options) { field -> Line(field.title, onClick = { editing = field }) }
            }
        }
    }
    editing?.let { field ->
        key(field, rows.isEmpty(), trackers) {
            RecordedValuePicker(field, rows, labels, query.exact, trackers, { editing = null }) { value ->
                change(query.copy(exact = query.exact + (field to value)))
                editing = null
                choosing = false
            }
        }
    }
}

@Composable
private fun RecordedValuePicker(
    field: HistoryField, rows: List<HistoryEntry>, labels: Map<String, String>, exact: Map<HistoryField, String>,
    trackers: ActivityTrackers, close: () -> Unit, choose: (String) -> Unit,
) {
    // Freeze the choices while the picker is open so live traffic can't move a tap target.
    val app = LocalContext.current.applicationContext as NetApplication
    val selected = exact[field]
    val options by produceState<List<RecordedValue>?>(null) {
        value = withContext(Dispatchers.Default) {
            val data = if (field.source == null) null else ActivityLookups(app.ipDatabases.value, trackers).snapshot()
            field.recordedValues(rows, labels, selected, data = data, exact = exact)
        }
    }
    SheetFrame("Choose a value", close) {
        var search by remember { mutableStateOf("") }
        val term = search.trim()
        val values = options
        val matches by key(term, values == null) {
            produceState(if (term.isEmpty()) values else null) {
                if (term.isNotEmpty() && values != null) value = withContext(Dispatchers.Default) {
                    values.filterIndexed { i, option ->
                        if (i % 256 == 0) ensureActive()
                        option.title.contains(term, true) || option.raw.contains(term, true)
                    }
                }
            }
        }
        Column(Modifier.padding(horizontal = 18.dp)) {
            HistoryCaption(field.title)
            Field("Search values", search) { search = it }
            when {
                matches == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                matches?.isEmpty() == true -> Caption(if (term.isEmpty()) "No recorded values" else "No matches")
            }
        }
        key(term) {
            SheetList {
                items(matches.orEmpty()) { item ->
                    Line(item.title, requestCount(item.count), onClick = { choose(item.raw) }) {
                        RadioButton(item.raw == selected, onClick = null)
                    }
                }
            }
        }
    }
}
