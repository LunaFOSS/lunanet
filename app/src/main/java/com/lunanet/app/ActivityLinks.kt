package com.lunanet.app

import java.lang.ref.WeakReference
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// One on-demand index per collection. Packed hashes and row positions avoid
// retaining payloads, names or a second copy of an old History after deletion.
// Every hit is checked against the original field, including hash collisions.
internal class ActivityLinks(private val offline: Boolean = false) {
    private val lock = Mutex()
    private var source = WeakReference<List<HistoryEntry>>(null)
    private var positions = LongArray(0)

    private suspend fun index(rows: List<HistoryEntry>): LongArray = lock.withLock {
        if (source.get() === rows) return positions
        val job = currentCoroutineContext()
        val result = LongArray(rows.sumOf { 2 + if (it.dns) it.dnsAnswers.size else 0 })
        var size = 0
        fun add(token: String, index: Int) {
            if (token.isNotBlank()) result[size++] = (token.hashCode().toLong() shl 32) or index.toLong()
        }
        for ((i, row) in rows.withIndex()) {
            if (i % 256 == 0) job.ensureActive()
            add(row.domain, i)
            if (row.dns) {
                add(row.id, i)
                for (answer in row.dnsAnswers) add(answer, i)
            } else add(row.ip, i)
        }
        result.sort(0, size)
        job.ensureActive()
        positions = if (size == result.size) result else result.copyOf(size)
        source = WeakReference(rows)
        positions
    }

    private suspend fun candidates(rows: List<HistoryEntry>, tokens: Set<String>): Sequence<HistoryEntry> {
        val live = rows as? LiveHistoryRows
        val closed = live?.closed ?: rows
        val positions = index(closed)
        val job = currentCoroutineContext()
        return sequence {
            // Active connections change independently from the closed archive.
            if (live != null) yieldAll(live.open)
            for (token in tokens) {
                if (token.isBlank()) continue
                val hash = token.hashCode()
                val start = positions.binarySearch(hash.toLong() shl 32)
                var i = if (start < 0) start.inv() else start
                var last = -1
                while (i < positions.size && (positions[i] shr 32).toInt() == hash) {
                    if (i % 256 == 0) job.ensureActive()
                    val current = positions[i++].toInt()
                    if (current != last) yield(closed[current])
                    last = current
                }
            }
        }
    }

    suspend fun lookup(rows: List<HistoryEntry>, id: String) =
        candidates(rows, setOf(id)).firstOrNull { it.dns && it.id == id }?.metadataOnly()

    suspend fun summary(entry: HistoryEntry, rows: List<HistoryEntry>): DestinationSummary {
        val target = if (entry.dns) entry.domain else entry.ip
        return DestinationSummary(entry, candidates(rows, setOf(target)).asIterable())
    }

    suspend fun related(entry: HistoryEntry, rows: List<HistoryEntry>): List<LinkedEvent> {
        val lookup = if (entry.dns) null else entry.detailFields("lookupId")
        val keys = buildSet {
            add(entry.domain)
            if (entry.dns) addAll(entry.dnsAnswers) else {
                add(entry.ip)
                lookup?.text("lookupId")?.let { add(it) }
            }
        }
        // DNS answer lists are capped at sixteen. An omitted answer can
        // still be referenced explicitly by a connection's lookupId.
        val candidates = if (entry.dns && entry.dnsAnswers.size >= 16) rows.asSequence() else candidates(rows, keys)
        val job = currentCoroutineContext()
        val linked = mutableMapOf<String, LinkedEvent>()
        for ((i, row) in candidates.withIndex()) {
            if (i % 256 == 0) job.ensureActive()
            if (row.id == entry.id || row.id in linked) continue
            val link = relationship(entry, row, lookup, offline) ?: continue
            linked[row.id] = LinkedEvent(row.metadataOnly(), link)
        }
        return linked.values.sortedWith(compareBy({ it.row.time }, { it.row.id }))
    }
}

internal class LinkedEvent(val row: HistoryEntry, val reason: String)

private fun relationship(entry: HistoryEntry, row: HistoryEntry, lookup: Doc?, offline: Boolean): String? {
    if (entry.dns != row.dns) {
        val dns = if (entry.dns) entry else row
        val flow = if (entry.dns) row else entry
        // A popular DNS answer can yield many candidates. Parse only likely
        // references when looking from DNS to a connection.
        val info = when {
            !entry.dns -> lookup
            dns.id in flow.diagnostics -> flow.detailFields("lookupId")
            else -> null
        }
        if (info != null && info.text("lookupId") == dns.id) {
            return joinFields("DNS match", when {
                flow.observed && flow.domain != dns.domain -> "Name differs"
                info.optBoolean("lookupMultiple") -> "Shared IP"
                flow.observed -> flow.nameSource
                else -> "Name inferred"
            }, if (info.text("lookupScope") == "shared") "Shared resolver" else "")
        }
    }
    // Timing alone cannot link events from different apps or recordings.
    // Files have no Android UID. Their segment identifies one client on one interface.
    if (offline && (entry.recordingSegment.isBlank() || entry.time <= 0 || row.time <= 0)) return null
    if (!offline && entry.app.isBlank() || entry.app != row.app || entry.recordingSegment != row.recordingSegment ||
        entry.network != row.network || entry.ssid != row.ssid) return null
    val sameName = entry.domain.isNotBlank() && entry.domain == row.domain
    val first = if (entry.time <= row.time) entry else row
    val next = if (first === entry) row else entry
    val retry = first.failedAttempt && next.time - first.timelineTime in 1..REPEAT_WINDOW
    if (!retry && next.time - first.time > REPEAT_WINDOW) return null
    if (entry.dns != row.dns) {
        val answer = first.dns && next.ip in first.dnsAnswers && first.time + first.duration <= next.time
        return when {
            answer && sameName -> "Same name and answer"
            answer && next.domain.isBlank() -> "Answer IP only"
            sameName -> "Same name only"
            else -> null
        }
    }
    if (entry.dns) {
        if (!sameName) return null
        return if (entry.dnsType == row.dnsType && retry) "Possible DNS retry" else "Same DNS name"
    }
    if (entry.destPort != row.destPort || entry.observed && row.observed && !sameName) return null
    val sameIp = entry.ip.isNotBlank() && entry.ip == row.ip
    if (!sameIp && !sameName) return null
    return when {
        !sameIp -> "Alternate address"
        entry.protocol != row.protocol -> "Different transport"
        retry -> "Possible retry"
        else -> "Same destination"
    }
}
