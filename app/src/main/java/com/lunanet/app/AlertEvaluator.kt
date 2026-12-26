package com.lunanet.app

import java.time.ZoneId
import java.util.TreeSet

// Owned by the alert worker. Each view seeds once from retained events, then
// updates only the rows changed by a poll and the rows leaving its time window.
internal class AlertEvaluator {
    private val watches = mutableMapOf<String, ActivityWatch>()
    private val activeIds = HashSet<String>()
    private var session = 0L
    private var databaseRevision = 0
    private var timeZone: ZoneId? = null
    private var previousTime = Long.MIN_VALUE

    fun reset() {
        watches.clear()
        activeIds.clear()
    }

    fun update(
        views: List<SavedActivityView>,
        state: HistoryState,
        changed: List<HistoryEntry> = emptyList(),
        removed: Set<String> = emptySet(),
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        labels: Map<String, String> = emptyMap(),
        countries: HistoryCountries? = null,
        lookups: ActivityLookups? = null,
        revision: Int = 0,
        recent: List<AlertRecord> = emptyList(),
    ): List<AlertHit> {
        if (session != state.sessionStart) reset()
        if (timeZone != zone || previousTime > now || databaseRevision != revision) watches.clear()
        session = state.sessionStart
        timeZone = zone
        previousTime = now
        databaseRevision = revision
        val active = views.filter { it.alert?.enabled == true && it.alert.supports(it.query) }
        watches.keys.retainAll(active.mapTo(mutableSetOf()) { it.id })
        if (active.isEmpty()) {
            reset()
            return emptyList()
        }

        // A poll can include several pages and a flow can change status. The
        // last update for an ID supersedes its previous cumulative counters.
        val updates = changed.filter { it.status != "total" }.associateBy { it.id }
        val batch = updates.values.sortedBy { it.time }
        // A settings edit or database refresh can coincide with a poll.
        // Existing active connections belong to the new watch's baseline.
        val initial = watches.isEmpty()
        val newIds by lazy { updates.keys - activeIds }
        val inputs = HistoryScan(now, zone, labels, countries, lookups)
        val hits = mutableListOf<AlertHit>()
        for (view in active) {
            val alert = requireNotNull(view.alert)
            val query = view.query.copy(group = HistoryField.ROW, order = HistoryOrder.RECENT, compare = false)
            val window = query.window(now, zone, session) ?: continue
            val current = watches[view.id]
            val watch = if (current == null || current.alert != alert || current.query != query) {
                ActivityWatch(alert, query).also { fresh ->
                    fresh.seed(state.events, inputs, window, newIds)
                    fresh.restoreCooldown(view.id, recent, state.events, now)
                    watches[view.id] = fresh
                }
            } else current
            watch.advance(window, removed, updates.keys)
            if (batch.isNotEmpty()) {
                watch.check(view, batch, inputs, window, hits)
                // A small retention limit can evict a live match in the same poll.
                for (id in removed) if (id in updates) watch.forget(id)
            }
        }
        if (initial) for (row in state.events) if (row.status == "active") activeIds.add(row.id)
        for (row in batch) {
            if (row.status == "active") activeIds.add(row.id) else activeIds.remove(row.id)
        }
        activeIds.removeAll(removed)
        return hits
    }
}

private fun HistoryScan.firstValue(kind: AlertKind, row: HistoryEntry): String = when {
    kind == AlertKind.APP -> row.app
    kind == AlertKind.DOMAIN -> row.domain.removeSuffix(".").lowercase()
    row.dns -> "" // The app-facing IP can be Luna's synthetic DNS address.
    kind == AlertKind.IP -> row.ip
    kind == AlertKind.COUNTRY -> country?.invoke(row.ip)?.takeIf { it in countryCodes }.orEmpty()
    kind == AlertKind.OPERATOR -> data?.value(HistoryField.OPERATOR, row).orEmpty()
    else -> ""
}

private class ActivityWatch(val alert: ActivityAlert, val query: HistoryQuery) {
    private val kind = alert.kind
    private val perApp = alert.perApp && kind != AlertKind.APP
    private val simple = !kind.isFirst && !kind.isThreshold
    private val seen = HashSet<String>()
    private val lastAlert = mutableMapOf<String?, Long>()
    private val members = HashMap<String, Contribution>()
    private val groups = mutableMapOf<String?, AlertGroup>()

    private fun forEachMatch(
        rows: List<HistoryEntry>, inputs: HistoryScan, window: HistoryWindow, accept: (HistoryEntry) -> Unit,
    ) {
        val range = if (kind == AlertKind.SPIKE) window.copy(start = window.prior) else window
        query.forEachMatch(rows, inputs, range) match@{ row ->
            if (row.status == "total") return@match
            if (kind == AlertKind.DIRECT && !HistoryFilter.DIRECT_PUBLIC.matches(row)) return@match
            if (kind == AlertKind.BACKUP && !HistoryFilter.BACKUP.matches(row)) return@match
            accept(row)
        }
    }

    fun seed(rows: List<HistoryEntry>, inputs: HistoryScan, window: HistoryWindow, pending: Set<String>) {
        forEachMatch(rows, inputs, window) { row ->
            if (row.id !in pending) account(row, inputs, window, null)
        }
    }

    fun restoreCooldown(viewId: String, recent: List<AlertRecord>, rows: List<HistoryEntry>, now: Long) {
        if (alert.cooldownMinutes == 0) return
        val records = recent.filter { it.viewId == viewId && it.kind == kind &&
            now - it.time in 0L until alert.cooldownMinutes * 60_000L }
        if (records.isEmpty()) return
        if (!perApp) {
            lastAlert[null] = records.maxOf { it.time }
            return
        }
        // Only event references are stored. Recover package names from the
        // retained events even if the original matches are outside this period.
        val times = records.groupBy { it.eventId }.mapValues { (_, events) -> events.maxOf { it.time } }
        for (row in rows) {
            val time = times[row.id] ?: continue
            lastAlert[row.app] = maxOf(lastAlert[row.app] ?: time, time)
        }
    }

    fun advance(window: HistoryWindow, removed: Set<String>, pending: Set<String>) {
        for (id in removed) if (id !in pending) forget(id)
        if (window.start == Long.MIN_VALUE || simple) return
        groups.values.removeAll { group ->
            group.advance(window, members)
            group.empty
        }
    }

    fun forget(id: String) {
        seen.remove(id)
        val old = members.remove(id) ?: return
        val group = groups.getValue(old.app)
        group.remove(old)
        if (group.empty) groups.remove(old.app)
    }

    fun check(
        view: SavedActivityView, batch: List<HistoryEntry>, inputs: HistoryScan, window: HistoryWindow,
        out: MutableList<AlertHit>,
    ) {
        val matches = HashSet<String>()
        forEachMatch(batch, inputs, window) { matches.add(it.id) }
        // Active-only filters can lose a row when the connection closes.
        // Remove those counters before comparing new rows to the threshold.
        if (!simple) for (row in batch) if (row.id !in matches) forget(row.id)
        for (row in batch) {
            if (row.id !in matches) continue
            val hit = account(row, inputs, window, view) ?: continue
            val app = row.app.takeIf { perApp }
            val previous = lastAlert[app]
            if (previous != null && inputs.now - previous < alert.cooldownMinutes * 60_000L) continue
            lastAlert[app] = inputs.now
            out.add(if (row.payload == null) hit else hit.copy(event = row.copy(payload = null)))
        }
    }

    private fun account(
        row: HistoryEntry, inputs: HistoryScan, window: HistoryWindow, view: SavedActivityView?,
    ): AlertHit? {
        if (simple) return if (seen.add(row.id) && view != null) AlertHit(view, row) else null
        val app = row.app.takeIf { perApp }
        val value = if (kind.isFirst) inputs.firstValue(kind, row) else ""
        val amount = when (kind) {
            AlertKind.BYTES -> row.bytes
            AlertKind.UPLOAD -> row.up
            AlertKind.DOWNLOAD -> row.down
            AlertKind.BLOCKED, AlertKind.SPIKE -> row.blocked.toLong()
            else -> 0L
        }
        if (kind.isFirst && value.isBlank() || kind.isThreshold && amount == 0L && kind != AlertKind.SPIKE) {
            forget(row.id)
            return null
        }
        // In Recent, an open connection stays visible until it ends, even if
        // no new bytes arrive for several minutes.
        val stamp = if (query.period == HistoryPeriod.RECENT && row.status == "active") Long.MAX_VALUE
            else query.period.timestamp(row, inputs.now)
        val point = Contribution(row.id, app, stamp, value, amount)
        val old = members[row.id]
        if (old == point) return null
        val wasHigh = view != null && kind.isThreshold && groups[app]?.reached(alert) == true
        if (old != null) forget(row.id)
        val group = groups.getOrPut(app) { AlertGroup(kind) }
        val isNew = view != null && kind.isFirst && (old == null || old.value != value || old.app != app) && group.first(value)
        val compared = group.size
        val since = if (isNew) group.earliest?.coerceAtMost(inputs.now) else null
        group.add(point, window.start)
        members[row.id] = point
        if (view == null || stamp < window.start) return null
        return when {
            isNew -> AlertHit(view, row, value, compared = compared, since = since)
            !wasHigh && group.reached(alert) && amount > 0 ->
                AlertHit(view, row, amount = group.amount, prior = group.prior)
            else -> null
        }
    }
}

// Only the fields needed to subtract a contribution are retained. In
// particular, an alert never holds a HistoryEntry, a packet or a snapshot.
private data class Contribution(
    val id: String, val app: String?, val stamp: Long, val value: String, val amount: Long,
)

private val byTime = compareBy<Contribution> { it.stamp }.thenBy { it.id }

private class AlertGroup(kind: AlertKind) {
    private val rows = TreeSet(byTime)
    private val previous = if (kind == AlertKind.SPIKE) TreeSet(byTime) else null
    private val values = if (kind.isFirst) HashMap<String, Int>() else null
    var amount = 0L
        private set
    var prior = 0L
        private set

    val size get() = rows.size
    val empty get() = rows.isEmpty() && previous.isNullOrEmpty()
    val earliest get() = rows.firstOrNull()?.stamp
    fun first(value: String) = values?.containsKey(value) == false

    fun reached(alert: ActivityAlert): Boolean {
        if (!alert.kind.isThreshold || amount < alert.threshold) return false
        return previous == null || previous.isNotEmpty() && amount >= prior * 2L
    }

    fun add(entry: Contribution, start: Long) {
        if (entry.stamp < start) {
            requireNotNull(previous).add(entry)
            prior += entry.amount
        } else {
            rows.add(entry)
            amount += entry.amount
            if (values != null) values[entry.value] = (values[entry.value] ?: 0) + 1
        }
    }

    fun remove(entry: Contribution) {
        if (rows.remove(entry)) {
            amount -= entry.amount
            if (values != null) {
                val count = values.getValue(entry.value)
                if (count > 1) values[entry.value] = count - 1 else values.remove(entry.value)
            }
        } else if (previous?.remove(entry) == true) prior -= entry.amount
    }

    fun advance(window: HistoryWindow, members: MutableMap<String, Contribution>) {
        while (rows.isNotEmpty() && rows.first().stamp < window.start) {
            val entry = rows.first()
            remove(entry)
            if (previous != null && entry.stamp >= window.prior) add(entry, window.start)
            else members.remove(entry.id)
        }
        while (previous != null && previous.isNotEmpty() && previous.first().stamp < window.prior) {
            val entry = previous.first()
            remove(entry)
            members.remove(entry.id)
        }
    }
}
