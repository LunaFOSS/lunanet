package com.lunanet.app

import java.lang.ref.WeakReference
import java.time.ZoneId
import java.util.BitSet

internal open class JoinedHistoryRows(private val first: List<HistoryEntry>, private val second: List<HistoryEntry>) :
    AbstractList<HistoryEntry>(), RandomAccess {
    override val size = first.size + second.size
    override fun get(index: Int) = if (index < first.size) first[index] else second[index - first.size]
}

internal class LiveHistoryRows(val open: List<HistoryEntry>, val closed: List<HistoryEntry>) :
    JoinedHistoryRows(open, closed)

// A filter can narrow a previous result only if it keeps every previous
// restriction. Choices in the same filter category are alternatives.
private fun HistoryQuery.narrows(old: HistoryQuery): Boolean {
    fun <T> subset(previous: Set<T>, next: Set<T>) =
        previous.isEmpty() || next.isNotEmpty() && previous.containsAll(next)
    if (old.appGroup?.available == false || excludingApps != old.excludingApps) return false
    if (excludingApps) {
        if (!selectedApps.containsAll(old.selectedApps)) return false
    } else if (!subset(old.selectedApps, selectedApps)) return false
    if (!subset(old.selectedCategories, selectedCategories) || !subset(old.selectedCountries, selectedCountries) ||
        !subset(old.dnsResponses, dnsResponses) || !exact.entries.containsAll(old.exact.entries)) return false
    if (old.filters.isNotEmpty()) {
        val conditions = filters.groupBy { it.category }
        for ((category, choices) in old.filters.groupBy { it.category }) {
            if (!choices.containsAll(conditions[category] ?: return false)) return false
        }
    }
    return search.startsWith(old.search)
}

// The current view keeps up to three bitmaps (128 KiB each) for refinements and
// Back. Weak references identify archives without pinning removed events.
internal class ActivitySearch {
    private class Selection(
        val query: HistoryQuery, rows: List<HistoryEntry>, val labels: Map<String, String>,
        val zone: ZoneId, val start: Long, val end: Long,
    ) {
        val archive = WeakReference(rows)
        val matches = BitSet()
    }

    @Volatile private var recent = emptyList<Selection>()

    fun debounce(search: String, size: Int) = search.isNotEmpty() && size >= 8_192 && recent.none {
        it.query.search.isNotEmpty() && search.startsWith(it.query.search)
    }

    internal class Candidates(
        private val offset: Int, private val limit: Int, private val possible: BitSet?,
        private val textMatches: BitSet?, private val matches: BitSet, val publish: () -> Unit,
    ) {
        fun next(index: Int): Int {
            if (possible == null || index < offset || index >= limit) return index
            val found = possible.nextSetBit(index - offset)
            return if (found < 0) limit else offset + found
        }

        fun includesText(index: Int) = index >= offset && textMatches?.get(index - offset) == true

        fun accept(index: Int) {
            if (index in offset until limit) matches.set(index - offset)
        }
    }

    fun prepare(query: HistoryQuery, rows: List<HistoryEntry>, inputs: HistoryScan, start: Long, end: Long,
        checkActive: (() -> Unit)?): Candidates? {
        if (query.search.isBlank() && query.exact.isEmpty() && query.filters.isEmpty() && query.selectedApps.isEmpty() &&
            query.selectedCategories.isEmpty() && query.selectedCountries.isEmpty() && query.dnsResponses.isEmpty()) return null
        val archive = (rows as? LiveHistoryRows)?.closed ?: rows
        if (archive.size < 512) return null
        val offset = rows.size - archive.size
        val size = minOf(archive.size, 1_048_576)
        val saved = recent
        val current = Selection(query, archive, inputs.labels, inputs.zone, start, end)
        val prior = saved.firstOrNull {
            it.zone == inputs.zone && it.start <= start && (it.end >= end || query.period == HistoryPeriod.RECENT) &&
                (it.query.period == HistoryPeriod.RECENT) == (query.period == HistoryPeriod.RECENT) &&
                (it.query.search.isEmpty() || it.labels == inputs.labels) && query.narrows(it.query)
        }
        val before = prior?.archive?.get()
        var possible = if (before != null) prior.matches else null
        var text = possible?.takeIf { prior?.query?.search == query.search }
        if (before != null && before !== archive) {
            // A completion, cleanup or restore page can add, remove, replace
            // or reorder records. Only reuse an unchanged object in its slot.
            possible = prior.matches.clone() as BitSet
            text = text?.clone() as BitSet?
            for (i in 0 until size) {
                if (i % 256 == 0) checkActive?.invoke()
                if (before.getOrNull(i) !== archive[i]) {
                    possible.set(i)
                    text?.clear(i)
                }
            }
        }
        return Candidates(offset, offset + size, possible, text, current.matches) {
            recent = listOf(current) + saved.filter { it.query != query && it.archive.get() === archive }.take(2)
        }
    }
}
