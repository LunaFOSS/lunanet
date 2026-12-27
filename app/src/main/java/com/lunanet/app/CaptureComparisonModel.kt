package com.lunanet.app

import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlinx.coroutines.ensureActive

internal enum class CaptureGroup(val title: String) {
    IP("Destination IP"), NAME("Connection name"), DNS("DNS question"), TRANSPORT("Transport"),
    SERVICE("Transport and port"), PROTOCOL("Application protocol"), SOURCE("Source IP");

    // A DNS question does not imply a connection to the requested name.
    fun key(flow: OfflineFlow): String? = with(flow.entry) {
        when (this@CaptureGroup) {
            IP -> ip
            SOURCE -> flow.source
            NAME, DNS -> if (dns == (this@CaptureGroup == DNS)) domain.trimEnd('.').lowercase() else ""
            TRANSPORT -> protocol.uppercase()
            SERVICE -> if (destPort > 0) "${protocol.uppercase()} $destPort" else ""
            PROTOCOL -> if (dns) "DNS" else applicationProtocol.uppercase()
        }.takeIf { it.isNotBlank() }
    }

    suspend fun matching(rows: List<OfflineFlow>, label: String): List<OfflineFlow> = rows.filterIndexed { i, row ->
        if (i % 256 == 0) coroutineContext.ensureActive()
        key(row) == label
    }
}

internal class CaptureSample {
    var flows = 0
        private set
    var sent = 0L
        private set
    var received = 0L
        private set
    val bytes get() = sent + received
    var packets = 0
        private set
    var truncated = 0
        private set
    var inferred = 0
        private set
    var resets = 0
        private set
    var dnsErrors = 0
        private set
    var noReply = 0
        private set
    var timedFlows = 0
        private set
    private var first = Long.MAX_VALUE
    private var last = Long.MIN_VALUE
    private var timedPackets = 0
    private var totalMicros = 0.0

    val spanMicros get() = if (timedPackets < 2) null else last - first
    val meanMicros get() = if (timedFlows == 0) null else (totalMicros / timedFlows).toLong()

    fun add(flow: OfflineFlow, untimed: Int) {
        flows++
        sent += flow.entry.up
        received += flow.entry.down
        packets += flow.packets
        truncated += flow.truncated
        if (flow.entry.inferred) inferred++
        when (flow.outcome) {
            CaptureOutcome.RESET -> resets++
            CaptureOutcome.DNS_ERROR -> dnsErrors++
            CaptureOutcome.NO_REPLY -> noReply++
            else -> Unit
        }
        val start = flow.firstMicros ?: return
        val end = flow.lastMicros ?: return
        if (end < start) return
        first = minOf(first, start)
        last = maxOf(last, end)
        timedPackets += flow.packets - untimed
        // A lone packet or missing endpoint time can't give a measured duration.
        if (flow.packets > 1 && untimed == 0) {
            totalMicros += end - start
            timedFlows++
        }
    }
}

internal class CaptureChange(val name: String) {
    val before = CaptureSample()
    val after = CaptureSample()
    val byteDelta get() = after.bytes - before.bytes
    val flowDelta get() = after.flows - before.flows
    val packetDelta get() = after.packets - before.packets
    val durationDelta: Long? get() {
        val left = before.meanMicros ?: return null
        val right = after.meanMicros ?: return null
        return right - left
    }
}

internal enum class CaptureFilter(val title: String) {
    ALL("All"), ADDED("Only after"), REMOVED("Only before"), BOTH("In both"),
    MORE("More traffic"), LESS("Less traffic"), RESETS("TCP resets"), ERRORS("DNS errors"), UNANSWERED("No reply seen");

    fun includes(change: CaptureChange) = with(change) {
        when (this@CaptureFilter) {
            ALL -> true
            ADDED -> before.flows == 0
            REMOVED -> after.flows == 0
            BOTH -> before.flows > 0 && after.flows > 0
            MORE -> byteDelta > 0
            LESS -> byteDelta < 0
            RESETS -> before.resets + after.resets > 0
            ERRORS -> before.dnsErrors + after.dnsErrors > 0
            UNANSWERED -> before.noReply + after.noReply > 0
        }
    }
}

internal enum class CaptureSort(val title: String) {
    BYTES("Traffic change"), FLOWS("Flow count change"), PACKETS("Packet count change"),
    DURATION("Mean duration change"), AFTER("Most traffic after"), NAME("Name");

    fun rank(change: CaptureChange): Long = when (this) {
        BYTES -> abs(change.byteDelta)
        FLOWS -> abs(change.flowDelta.toLong())
        PACKETS -> abs(change.packetDelta.toLong())
        DURATION -> change.durationDelta?.let(::abs) ?: -1L
        AFTER -> change.after.bytes
        NAME -> 0L
    }
}

internal class CaptureDiff private constructor(
    val totals: CaptureChange, private val groups: Collection<CaptureChange>,
) {
    val added = groups.count { it.before.flows == 0 }
    val removed = groups.count { it.after.flows == 0 }

    suspend fun select(filter: CaptureFilter, sort: CaptureSort, search: String): List<CaptureChange> {
        val term = search.trim()
        val results = groups.filterIndexedTo(mutableListOf()) { i, change ->
            if (i % 256 == 0) coroutineContext.ensureActive()
            filter.includes(change) && (term.isEmpty() || change.name.contains(term, ignoreCase = true))
        }
        results.sortWith(compareByDescending<CaptureChange> { sort.rank(it) }.thenBy { it.name })
        return results
    }

    companion object {
        // Keep only aggregates for the selected breakdown. Resolve source rows
        // on drill-down so many distinct peers don't pin a list per destination.
        suspend fun compare(before: List<OfflineFlow>, after: List<OfflineFlow>, by: CaptureGroup): CaptureDiff {
            val totals = CaptureChange("")
            val groups = mutableMapOf<String, CaptureChange>()
            suspend fun add(rows: List<OfflineFlow>, side: (CaptureChange) -> CaptureSample) {
                for ((i, row) in rows.withIndex()) {
                    if (i % 256 == 0) coroutineContext.ensureActive()
                    val untimed = row.entry.detailFields("untimed")?.optInt("untimed") ?: 0
                    side(totals).add(row, untimed)
                    val key = by.key(row) ?: continue
                    side(groups.getOrPut(key) { CaptureChange(key) }).add(row, untimed)
                }
            }
            add(before) { it.before }
            add(after) { it.after }
            return CaptureDiff(totals, groups.values)
        }
    }
}
