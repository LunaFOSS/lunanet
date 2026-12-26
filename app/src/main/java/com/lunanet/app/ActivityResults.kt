package com.lunanet.app

import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.ZoneId

// Keep the order and membership chosen when opening a sheet. Cleanup can
// remove bytes or entire records while the sheet is open.
@Composable
internal fun retainedSelection(
    selection: List<HistoryEntry>, rows: List<HistoryEntry>, httpOnly: Boolean = false,
): State<List<HistoryEntry>> {
    val latest by rememberUpdatedState(rows)
    return produceState(selection, selection) {
        withContext(Dispatchers.Default) {
            val positions = selection.indices.associateBy { selection[it].id }
            val kept = arrayOfNulls<HistoryEntry>(selection.size)
            snapshotFlow { latest }.collect { current ->
                kept.fill(null)
                for ((index, row) in current.withIndex()) {
                    if (index % 256 == 0) ensureActive()
                    val slot = positions[row.id] ?: continue
                    if (httpOnly && !row.canInspectHttp) continue
                    kept[slot] = if (row.captureRemoved) row else selection[slot]
                }
                value = kept.filterNotNull()
            }
        }
    }
}

@Composable
internal fun historyAppNames(rows: List<HistoryEntry>): Map<String, String> {
    val packages by produceState<Set<String>>(emptySet(), rows) {
        value = withContext(Dispatchers.Default) {
            buildSet {
                for ((index, row) in rows.withIndex()) {
                    if (index % 256 == 0) ensureActive()
                    add(row.app)
                }
            }
        }
    }
    return rememberAppNames(packages)
}

@Composable
internal fun activityResults(
    query: HistoryQuery, source: HistorySource, rows: List<HistoryEntry>, labels: Map<String, String>, sessionStart: Long,
    trackers: ActivityTrackers, countOnly: Boolean = false,
): State<HistoryResult?> = key(query, source) {
    val refreshMs = when (query.period) {
        HistoryPeriod.FIVE_MINUTES, HistoryPeriod.RECENT -> 5_000L
        else -> 60_000L
    }
    val databases = if (query.usesCountries || query.usesDatabases) ipDatabases() else null
    val latestRows by rememberUpdatedState(rows)
    val latestLabels by rememberUpdatedState(if (query.search.isBlank()) emptyMap() else labels)
    val tick by produceState(0) {
        while (true) {
            delay(refreshMs)
            value++
        }
    }
    // Let a large query finish even if another batch arrives during the scan.
    // snapshotFlow then supplies the most recent batch without queuing old ones.
    produceState<HistoryResult?>(null, sessionStart, databases, trackers.takeIf { query.usesDatabases }) {
        if (countOnly) delay(150)
        val countries = databases?.takeIf { query.usesCountries }?.let { HistoryCountries(it::country) }
        val lookups = databases?.takeIf { query.usesDatabases }?.let { ActivityLookups(it, trackers) }
        snapshotFlow { Triple(latestRows, latestLabels, tick) }.collect { (entries, names, _) ->
            value = withContext(Dispatchers.Default) {
                query.run(entries, System.currentTimeMillis(), ZoneId.systemDefault(), names, sessionStart,
                    countries = countries, lookups = lookups, countOnly = countOnly, checkActive = { ensureActive() })
            }
        }
    }
}
