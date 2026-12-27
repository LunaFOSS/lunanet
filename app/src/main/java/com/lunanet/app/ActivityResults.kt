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

private data class RecordedNames(val packages: Set<String>, val devices: Map<String, String>)

@Composable
internal fun historyLabels(rows: List<HistoryEntry>): Map<String, String> {
    val latest by rememberUpdatedState(rows)
    val recorded by produceState(RecordedNames(emptySet(), emptyMap())) {
        var previous: List<HistoryEntry>? = null
        var names = value
        snapshotFlow { latest }.collect { current ->
            value = withContext(Dispatchers.Default) {
                val closed = (current as? LiveHistoryRows)?.closed ?: current
                if (closed !== previous) {
                    val devices = mutableMapOf<String, String>()
                    val packages = buildSet {
                        for ((index, row) in closed.withIndex()) {
                            if (index % 256 == 0) ensureActive()
                            add(row.app)
                            row.device?.addLabels(devices)
                        }
                    }
                    names = RecordedNames(packages, devices)
                    previous = closed
                }
                if (current !is LiveHistoryRows || current.open.isEmpty()) names else {
                    val devices = mutableMapOf<String, String>()
                    val packages = buildSet {
                        for (row in current.open) {
                            add(row.app)
                            row.device?.addLabels(devices)
                        }
                        addAll(names.packages)
                    }
                    RecordedNames(packages, if (devices.isEmpty()) names.devices else names.devices + devices)
                }
            }
        }
    }
    val apps = rememberAppNames(recorded.packages)
    return remember(apps, recorded.devices) { if (recorded.devices.isEmpty()) apps else apps + recorded.devices }
}

@Composable
internal fun activityResults(
    query: HistoryQuery, source: HistorySource, rows: List<HistoryEntry>, labels: Map<String, String>, sessionStart: Long,
    trackers: ActivityTrackers, countOnly: Boolean = false,
): State<HistoryResult?> {
    val databases = if (query.usesCountries || query.usesDatabases) ipDatabases() else null
    val cache = remember(source, databases, trackers) { ActivitySearch() }
    return key(query, source, cache, countOnly) {
        liveResults(query, rows, labels, sessionStart, trackers, databases, countOnly, cache)
    }
}

@Composable
private fun liveResults(
    query: HistoryQuery, rows: List<HistoryEntry>, labels: Map<String, String>, sessionStart: Long,
    trackers: ActivityTrackers, databases: IpDatabases?, countOnly: Boolean, cache: ActivitySearch,
): State<HistoryResult?> {
    val refreshMs = when (query.period) {
        HistoryPeriod.FIVE_MINUTES, HistoryPeriod.RECENT -> 5_000L
        else -> 60_000L
    }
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
    return produceState<HistoryResult?>(null, sessionStart) {
        if (countOnly) delay(150)
        else if (cache.debounce(query.search, latestRows.size)) delay(80)
        val countries = databases?.takeIf { query.usesCountries }?.let { HistoryCountries(it::country) }
        val lookups = databases?.takeIf { query.usesDatabases }?.let { ActivityLookups(it, trackers) }
        snapshotFlow { Triple(latestRows, latestLabels, tick) }.collect { (entries, names, _) ->
            value = withContext(Dispatchers.Default) {
                query.run(entries, System.currentTimeMillis(), ZoneId.systemDefault(), names, sessionStart,
                    countries = countries, lookups = lookups, countOnly = countOnly, searchCache = cache,
                    checkActive = { ensureActive() })
            }
        }
    }
}
