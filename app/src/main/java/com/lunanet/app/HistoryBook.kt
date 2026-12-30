package com.lunanet.app

import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import org.json.JSONArray

private data class DailyKey(
    val day: Long,
    val app: String,
    val network: String,
    val route: String,
    val background: Boolean?,
)

private fun HistoryEntry.key(day: Long = time) = DailyKey(day, app, network, route, background)

// Confined to History’s serial dispatcher. Closed events and daily totals share retention limits.
internal class HistoryBook(initial: HistoryState = HistoryState(), private val store: HistoryStore? = null,
    var changes: ActivityChanges? = null) {
    // A final capture includes the whole connection. A poll can also deliver
    // events from the paused interval after saving has already resumed.
    private var saveSince = Long.MIN_VALUE
    private val sessionFlows = mutableSetOf<String>()
    var options = initial.options
        set(value) {
            if (field.persistent != value.persistent) archives.forEach { it.segment = null }
            if (!field.persistent && value.persistent && sessionStart != 0L) {
                saveSince = System.currentTimeMillis()
                sessionFlows.addAll(active.keys)
            }
            field = value
        }
    var sessionStart = initial.sessionStart
    private var removalRevision = initial.removalRevision
    var totals = TrafficTotals()
        private set

    // Sequence numbers let reports detect missing retained rows. Assign them
    // on first sight, independent of poll order and eventual completion time.
    // Paused events never advance a sequence saved to permanent history.
    private class Segment {
        val id = UUID.randomUUID().toString()
        var count = 0L
    }

    private class Archive(val temporary: Boolean) {
        var segment: Segment? = null
        var metadata = HistoryMetadata()
        val events = HistoryPages()
        val daily = linkedMapOf<DailyKey, HistoryEntry>()

        fun retain(row: HistoryEntry) = events.put(metadata.retain(row))
    }
    private val saved = Archive(false)
    private val temporary = Archive(true)
    private val archives = listOf(temporary, saved)

    private fun storedArchive(row: HistoryEntry) =
        if (row.sessionOnly || (row.diskId == 0L && !options.persistent)) temporary else saved

    init {
        for (row in initial.events) storedArchive(row).events.put(row)
        for (row in initial.daily) storedArchive(row).daily[row.key()] = row
    }
    // While paging newest first, the insertion order is not yet safe for
    // oldest-first cleanup. Live polls continue to write to the same ledger.
    var restoring = false
        private set

    fun beginRestore() { restoring = true }

    fun restore(rows: List<HistoryEntry>, indexed: Boolean, now: Long, zone: ZoneId): Int {
        check(restoring)
        var read = rows.size
        val db = requireNotNull(store)
        val cutoff = if (options.days > 0) cleanupCutoff(now, zone, options.days) else Long.MIN_VALUE
        val captureCutoff = if (options.captureDays > 0) cleanupCutoff(now, zone, options.captureDays) else Long.MIN_VALUE
        fun applyPage() {
            for (row in rows) {
                val end = row.time + row.duration
                when {
                    end < cutoff -> db.delete(row)
                    row.status == "total" -> {
                        val key = row.key()
                        val current = saved.daily[key]
                        // An index entry added by the other cursor may appear
                        // in this page. Only combine distinct stored totals.
                        if (current?.diskId == row.diskId) {
                            read--
                            continue
                        }
                        if (current == null) {
                            if (!indexed) db.indexUsage(row.diskId)
                            saved.daily[key] = row
                            storageBytes += row.diskSize
                        } else {
                            // A live poll can update this bucket before its old
                            // row arrives. Fold both into one durable total,
                            // atomically even if the process stops mid-restore.
                            val combined = current.copy(up = current.up + row.up, down = current.down + row.down,
                                count = current.count + row.count, blocked = current.blocked + row.blocked,
                                failed = current.failed + row.failed)
                            db.delete(row)
                            storageBytes -= current.diskSize
                            saved.daily[key] = saved.write(combined)
                        }
                    }
                    else -> {
                        val retained = if (row.captureSize > 0 && end < captureCutoff) db.removeCapture(row) else row
                        saved.retain(retained)
                        storageBytes += retained.diskSize
                        captureBytes += retained.captureSize
                        closedSnapshot = null
                    }
                }
            }
        }
        if (rows.any { it.status == "total" || it.time + it.duration < cutoff ||
                it.captureSize > 0 && it.time + it.duration < captureCutoff }) db.transaction(::applyPage)
        else applyPage()
        return read
    }

    fun finishRestore() {
        // A long capture can reserve its ID long before it closes.
        val byEnd = saved.events.snapshot().sortedWith { a, b ->
            val order = (a.time + a.duration).compareTo(b.time + b.duration)
            if (order != 0) order else a.diskId.compareTo(b.diskId)
        }
        saved.events.clear()
        for (row in byEnd) saved.events.put(row)
        val byDay = saved.daily.values.sortedWith(compareBy({ it.time }, { it.diskId }))
        saved.daily.clear()
        for (row in byDay) saved.daily[row.key()] = row
        closedSnapshot = null
        restoring = false
    }

    private var storageBytes = initial.completedBytes
    var captureBytes = initial.completedCaptureBytes
        private set
    private var lastCaptureCutoff: Long? = null
    private var lastCutoff: Long? = null
    private var closedSnapshot: List<HistoryEntry>? = null
    private var active = mutableMapOf<String, HistoryEntry>()
    private var previousPoll: MutableMap<String, HistoryEntry>? = null
    private var lastSample: Long? = null
    private var sent = 0L
    private var received = 0L

    fun snapshot(): HistoryState {
        // Idle ticks and open-connection updates should not copy the whole timeline.
        val closed = closedSnapshot ?: when {
            temporary.events.size == 0 -> saved.events.snapshot()
            saved.events.size == 0 -> temporary.events.snapshot()
            else -> JoinedHistoryRows(saved.events.snapshot(), temporary.events.snapshot())
        }.also { closedSnapshot = it }
        val rows = if (active.isEmpty()) closed else LiveHistoryRows(active.values.toList(), closed)
        val pending = store?.pendingBytes ?: 0L
        val daily = ArrayList<HistoryEntry>(saved.daily.size + temporary.daily.size)
        for (row in saved.daily.values) daily.add(row)
        for (row in temporary.daily.values) daily.add(row)
        return HistoryState(options, rows, daily, sessionStart,
            storageBytes + pending, ready = true, completedCount = closed.size, completedBytes = storageBytes,
            completedCaptureBytes = captureBytes, captureBytes = captureBytes + pending, removalRevision = removalRevision)
    }

    val hasRecords get() = archives.any { it.events.size != 0 || it.daily.isNotEmpty() }
    fun find(id: String) = saved.events[id] ?: temporary.events[id] ?: active[id]

    class ReleasePage(val end: Int, val versions: Map<String, InstalledRelease?>)

    fun newReleases(events: JSONArray, start: Int, release: (String) -> InstalledRelease?): ReleasePage {
        val result = mutableMapOf<String, InstalledRelease?>()
        for (i in start until events.length()) {
            val row = events.optJSONObject(i) ?: continue
            val pkg = row.text("app")
            if (pkg.isBlank() || pkg in result) continue
            val id = row.text("id")
            if (find(id) != null || previousPoll?.containsKey(id) == true) continue
            if (result.size == 256) return ReleasePage(i, result)
            result[pkg] = release(pkg)
        }
        return ReleasePage(events.length(), result)
    }

    // Reloading committed rows after a failed write must not erase a pause
    // boundary while older packets are still queued in the engine.
    fun reload(rows: HistoryState) = HistoryBook(rows.copy(sessionStart = sessionStart), store, changes).also {
        it.removalRevision = removalRevision + 1
        it.saveSince = saveSince
        it.sessionFlows.addAll(sessionFlows)
        it.active = active
        it.totals = totals
        it.lastSample = lastSample
    }

    fun reset() {
        sessionStart = 0
        archives.forEach { it.segment = null }
        removalRevision += temporary.events.size + active.size + (previousPoll?.size ?: 0)
        active.clear()
        previousPoll = null
        lastSample = null
        sent = 0
        received = 0
        totals = TrafficTotals()
        sessionFlows.clear()
        saveSince = Long.MIN_VALUE
        storageBytes -= temporary.events.snapshot().sumOf { it.diskSize } + temporary.daily.values.sumOf { it.diskSize }
        captureBytes -= temporary.events.snapshot().sumOf { it.captureSize }
        temporary.events.clear()
        temporary.metadata = HistoryMetadata()
        temporary.daily.clear()
        closedSnapshot = null
        store?.removeUnfinished()
    }

    private fun Archive.write(row: HistoryEntry): HistoryEntry {
        val stored = store?.save(row, temporary) ?: row.payload?.let {
            row.copy(diskSize = it.size.toLong(), captureSize = it.size.toLong())
        } ?: row
        captureBytes += stored.captureSize
        storageBytes += stored.diskSize
        return stored
    }

    private val storageLimit get() = options.maxMiB * 1024L * 1024L

    private val captureLimit get() = options.maxCaptureMiB * 1024L * 1024L
    val historyBytes get() = storageBytes - captureBytes

    private fun archiveFor(entry: HistoryEntry): Archive {
        val id = entry.id
        val sessionOnly = !options.persistent || entry.time < saveSince || id in sessionFlows ||
            store?.temporaryCapture(id) == true
        if (entry.status == "active" && sessionOnly) sessionFlows.add(id) else sessionFlows.remove(id)
        return if (sessionOnly) temporary else saved
    }

    private fun Archive.storeCompleted(entry: HistoryEntry) {
        if (entry.time + entry.duration < (lastCutoff ?: Long.MIN_VALUE)) lastCutoff = null
        if (entry.time + entry.duration < (lastCaptureCutoff ?: Long.MIN_VALUE)) lastCaptureCutoff = null
        val recorded = write(entry)
        if (storageLimit > 0 && recorded.historySize > storageLimit) {
            retire(recorded)
            return
        }
        // One unlimited transfer must not displace every smaller capture.
        if (captureLimit > 0 && recorded.captureSize > captureLimit) clearCapture(recorded)
        else retain(recorded)
        closedSnapshot = null
    }

    // One poll may span several pages. Compute speeds only once the last page arrives.
    private fun finishPoll(elapsedMs: Long) {
        val elapsed = lastSample?.let { elapsedMs - it } ?: 0L
        lastSample = elapsedMs
        totals = totals.copy(
            up = totals.up + sent, down = totals.down + received,
            upSpeed = if (elapsed > 0) sent * 1000 / elapsed else 0,
            downSpeed = if (elapsed > 0) received * 1000 / elapsed else 0,
            active = active.size,
        )
        previousPoll?.keys?.let { changes?.removed?.addAll(it) }
        removalRevision += previousPoll?.size ?: 0
        previousPoll = null
        sessionFlows.retainAll(active.keys)
        sent = 0
        received = 0
    }

    private fun Archive.atStart(
        row: HistoryEntry, earlier: HistoryEntry?, releases: Map<String, InstalledRelease?>,
    ): HistoryEntry {
        if (earlier != null) return row.copy(
            appVersion = earlier.appVersion, appBuild = earlier.appBuild, appUpdated = earlier.appUpdated,
            screenOn = earlier.screenOn, recordingSegment = earlier.recordingSegment, recordingIndex = earlier.recordingIndex,
        )
        val release = releases[row.app]?.takeIf { it.presentAt(row.time) }
        val current = segment ?: Segment().also { segment = it }
        return row.copy(
            appVersion = release?.version ?: row.appVersion, appBuild = release?.build ?: row.appBuild,
            appUpdated = release?.updateTime ?: row.appUpdated, recordingSegment = current.id, recordingIndex = ++current.count,
        )
    }

    fun accept(
        batch: Sequence<HistoryEntry>, now: Long, elapsedMs: Long, zone: ZoneId, moreEvents: Boolean = false,
        releases: Map<String, InstalledRelease?> = emptyMap(),
    ) {
        if (sessionStart == 0L) sessionStart = now
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val day = today.atStartOfDay(zone).toInstant().toEpochMilli()
        if (previousPoll == null) {
            previousPoll = active
            active = mutableMapOf()
        }
        val previous = requireNotNull(previousPoll)
        val changed = mutableSetOf<Pair<Archive, DailyKey>>()
        var blocked = 0
        var failed = 0
        for (row in batch) {
            val id = row.id
            if (id.isEmpty() || id in saved.events || id in temporary.events) continue
            changes?.updated?.add(id)
            val earlier = active.remove(id) ?: previous.remove(id)
            val target = archiveFor(row)
            val entry = target.atStart(row, earlier, releases)
            val up = (entry.up - (earlier?.up ?: 0)).coerceAtLeast(0)
            val down = (entry.down - (earlier?.down ?: 0)).coerceAtLeast(0)
            sent += up
            received += down
            blocked += entry.blocked
            failed += entry.failed
            if (entry.status == "active") active[id] = entry
            else target.storeCompleted(entry)
            if (earlier != null && up == 0L && down == 0L && entry.blocked == 0 && entry.failed == 0) continue
            val key = entry.key(day)
            val old = target.daily[key]
            target.daily[key] = HistoryEntry(
                id = old?.id ?: UUID.randomUUID().toString(), time = day, status = "total",
                app = entry.app, network = entry.network, background = entry.background,
                route = entry.route, tunnel = entry.tunnel, provider = entry.provider,
                up = (old?.up ?: 0) + up, down = (old?.down ?: 0) + down,
                count = (old?.count ?: 0) + if (earlier == null) 1 else 0,
                blocked = (old?.blocked ?: 0) + entry.blocked, failed = (old?.failed ?: 0) + entry.failed,
                diskId = old?.diskId ?: 0, diskSize = old?.diskSize ?: 0,
            )
            changed.add(target to key)
        }
        for ((target, key) in changed) {
            val row = target.daily.getValue(key)
            storageBytes -= row.diskSize
            target.daily[key] = target.write(row)
        }
        totals = totals.copy(blocked = totals.blocked + blocked, failed = totals.failed + failed)
        if (!moreEvents) finishPoll(elapsedMs)
        trim(now, zone)
    }

    private fun Archive.forget(row: HistoryEntry) {
        if (row.status != "total") closedSnapshot = null
        storageBytes -= row.diskSize
        captureBytes -= row.captureSize
    }

    private fun Archive.retire(row: HistoryEntry) {
        if (row.status != "total") {
            changes?.removed?.add(row.id)
            removalRevision++
        }
        store?.delete(row)
        forget(row)
    }

    private fun Archive.clearCapture(row: HistoryEntry) {
        changes?.updated?.add(row.id)
        val cleaned = store?.removeCapture(row) ?: row.withoutCapture()
        forget(row)
        retain(cleaned)
        storageBytes += cleaned.diskSize
    }

    fun trim(now: Long, zone: ZoneId) {
        if (restoring) return
        if (options.days > 0) {
            val cutoff = cleanupCutoff(now, zone, options.days)
            if (cutoff != lastCutoff) {
                expireBefore(cutoff)
                lastCutoff = cutoff
            }
        } else lastCutoff = null
        // Both sets share the limits. Evict temporary activity first so that
        // pausing can never push previously saved records out of the history.
        while (options.maxEvents > 0 && saved.events.size + temporary.events.size > options.maxEvents) {
            val archive = if (temporary.events.size != 0) temporary else saved
            val first = requireNotNull(archive.events.firstOrNull())
            archive.events.remove(first.id)
            archive.retire(first)
        }
        for (archive in archives) {
            if (storageLimit == 0L || historyBytes <= storageLimit) break
            archive.trimSize(zone)
        }
        val cutoff = if (options.captureDays > 0) cleanupCutoff(now, zone, options.captureDays) else null
        if (cutoff != null && cutoff != lastCaptureCutoff) {
            for (archive in archives) {
                for (row in archive.events.snapshot()) {
                    if (row.captureSize > 0 && row.time + row.duration < cutoff) archive.clearCapture(row)
                }
            }
        }
        lastCaptureCutoff = cutoff
        if (captureLimit > 0) for (archive in archives) {
            while (captureBytes > captureLimit) {
                archive.clearCapture(archive.events.firstCapture() ?: break)
            }
        }
    }

    private fun Archive.trimSize(zone: ZoneId) {
        while (historyBytes > storageLimit) {
            val first = events.firstOrNull()
            val bucket = daily.keys.firstOrNull()
            if (bucket != null && retireDailyFirst(bucket.day, first, zone)) {
                retire(requireNotNull(daily.remove(bucket)))
            } else if (first != null) {
                retire(requireNotNull(events.remove(first.id)))
            } else break
        }
    }

    fun applyBatch(rows: List<HistoryEntry>, capturesOnly: Boolean) {
        if (!capturesOnly) store?.deleteBatch(rows)
        for (row in rows) {
            val archive = storedArchive(row)
            if (capturesOnly) archive.clearCapture(row)
            else {
                if (row.status == "total") archive.daily.remove(row.key())
                else if (archive.events.remove(row.id) != null) removalRevision++
                archive.forget(row)
            }
        }
    }

    fun deleteCompleted(ids: Set<String>?) {
        val rows = archives.asSequence().flatMap { archive ->
            if (ids == null) archive.events.snapshot().asSequence()
            else ids.asSequence().mapNotNull(archive.events::get) + archive.daily.values.asSequence().filter { it.id in ids }
        }
        store?.deleteCompleted(rows, all = ids == null)
        closedSnapshot = null
        for (archive in archives) archive.metadata = HistoryMetadata()
        if (ids == null) {
            for (archive in archives) {
                archive.segment = null
                removalRevision += archive.events.size
                archive.events.clear()
                archive.daily.clear()
            }
            storageBytes = 0
            captureBytes = 0
        } else {
            for (archive in archives) {
                for (id in ids) archive.events.remove(id)?.let {
                    removalRevision++
                    archive.forget(it)
                }
                archive.daily.values.removeAll { row ->
                    if (row.id !in ids) return@removeAll false
                    storageBytes -= row.diskSize
                    true
                }
            }
        }
    }

    private fun expireBefore(cutoff: Long) {
        for (archive in archives) {
            fun expire(row: HistoryEntry): Boolean {
                if (row.time + row.duration >= cutoff) return false
                archive.retire(row)
                return true
            }
            for (row in archive.events.snapshot()) if (expire(row)) archive.events.remove(row.id)
            archive.daily.values.removeAll(::expire)
        }
    }
}
