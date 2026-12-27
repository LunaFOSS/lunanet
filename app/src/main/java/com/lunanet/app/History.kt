package com.lunanet.app

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import java.time.ZoneId

internal class HistoryDeletion(
    val all: Boolean,
    val stage: Stage,
    val change: CleanupChange? = null,
    val capturesOnly: Boolean = false,
    val freed: Long = 0L,
    val remainingHistory: Long? = null,
    val remainingCaptures: Long? = null,
) {
    enum class Stage { RUNNING, SUCCEEDED, FAILED }
    val running get() = stage == Stage.RUNNING
}

internal class History(private val store: HistoryStore, private val alerts: ActivityAlerts? = null,
    private val release: ((String) -> InstalledRelease?)? = null,
    private val reader: CoroutineDispatcher = Dispatchers.IO,
    archive: (() -> HistoryStore)? = null,
    private val applyCapture: () -> Unit = {}) : ActivityRecords {
    override val investigations by lazy { Investigations(this, requireNotNull(archive)) }
    override val links = ActivityLinks()
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutableState = MutableStateFlow(HistoryState())
    override val state: StateFlow<HistoryState> = mutableState
    private val mutableTotals = MutableStateFlow(TrafficTotals())
    val totals: StateFlow<TrafficTotals> = mutableTotals
    private val mutableDeletion = MutableStateFlow<HistoryDeletion?>(null)
    val deletion: StateFlow<HistoryDeletion?> = mutableDeletion
    private fun monitoring() = if (alerts?.hasViews == true) ActivityChanges() else null
    private var needsBaseline = true
    private var book = HistoryBook()
    private var progress = RestoreProgress()
    @Volatile private var loaded = false
    private var error: String? = null
    private var unsupportedVersion = false

    init {
        scope.launch {
            try {
                val start = store.prepare()
                book = HistoryBook(HistoryState(options = start.options), store, monitoring())
                loaded = true
                if (start.through > 0) book.beginRestore()
                publish()
                applyCapture()
                if (book.restoring) {
                    restore(start.through)
                    book.finishRestore()
                    // Cleanup can rewrite archived captures. Keep those IDs
                    // out of the live poll used to seed alerts.
                    val live = book.changes
                    book.changes = null
                    cleanUp()
                    book.changes = live
                }
            } catch (_: UnsupportedHistoryVersion) {
                unsupportedVersion = true
                error = "This version of Luna Net can’t read your saved history. Clear history in Activity settings to resume recording."
            } catch (_: CancellationException) {
                return@launch
            } catch (_: Exception) {
                if (loaded) stopRecording()
                error = error ?: "Couldn’t open activity storage. Unlock your phone and reopen Luna Net."
            }
            publish()
            while (isActive) {
                delay(60_000)
                cleanUp()
                publish()
            }
        }
    }

    private suspend fun restore(through: Long) {
        // Read and decrypt outside the writer. The upper bound never moves,
        // even if the service starts, stops or changes recording mode.
        var publishedAt = 0L
        suspend fun nextPage(cursor: Long, usage: Boolean): Long {
            if (cursor <= 0) return 0
            val first = cursor == through
            val limit = if (first) 64 else 256
            val rows = withContext(reader) { store.page(cursor, usage, limit) }
            check(loaded)
            if (rows.isEmpty()) return 0
            val read = book.restore(rows, usage, System.currentTimeMillis(), ZoneId.systemDefault())
            progress = progress.copy(read = progress.read + read)
            val now = System.nanoTime()
            val last = rows.size < limit
            if (first || last || now - publishedAt >= 500_000_000L) {
                publish()
                publishedAt = now
            }
            return if (last) 0 else rows.last().diskId - 1
        }
        // A long usage archive shouldn't hold the first History screen behind it.
        var usage = through
        var events = through
        while (usage > 0 || events > 0) {
            usage = nextPage(usage, usage = true)
            events = nextPage(events, usage = false)
            if (progress.total == null && (usage > 0 || events > 0)) {
                val remaining = withContext(reader) { store.remaining(usage, events) }
                check(loaded)
                // A daily total found while reading events can now also fall
                // in the unread part of the usage index.
                val overlap = state.value.daily.count { it.diskId in 1..usage }
                progress = progress.copy(total = progress.read + remaining - overlap)
                publish()
            }
        }
        progress = progress.copy(finishing = true)
        publish()
        withContext(reader) { store.removeAbandoned(through) }
        check(loaded)
    }

    fun refreshAlerts() {
        scope.launch {
            val current = state.value
            if (current.ready) {
                book.changes = monitoring()
                alerts?.submit(current, emptyList(), emptySet(), false)
            }
        }
    }

    private fun publish(reset: Boolean = false) {
        mutableState.value = book.snapshot().copy(ready = loaded && !book.restoring, restoring = loaded && book.restoring,
            progress = if (book.restoring) progress else RestoreProgress(),
            error = error, unsupportedVersion = unsupportedVersion)
        mutableTotals.value = book.totals
        if (alerts == null || !loaded || book.restoring) return
        val changes = book.changes
        if (needsBaseline || reset || changes == null) {
            if (!needsBaseline && !reset && !alerts.hasViews) return
            // Seed from the complete archive. Only IDs received from live polls
            // during restoration are new activity for the alert evaluator.
            val live = if (needsBaseline) changes?.updated?.mapNotNull(book::find).orEmpty() else emptyList()
            needsBaseline = !alerts.submit(mutableState.value, live, emptySet(), true)
            book.changes = monitoring()
        } else {
            needsBaseline = !alerts.submit(mutableState.value, changes.updated.mapNotNull(book::find), changes.removed, false)
            changes.updated.clear()
            changes.removed.clear()
        }
    }

    // A failed page can leave uncommitted mutations in the in-memory ledger.
    // Keep the prepared store attached so stopping still drops temporary keys.
    private fun stopRecording() {
        loaded = false
        book = HistoryBook(HistoryState(book.options, sessionStart = book.sessionStart), store)
    }

    private fun transaction(cleaning: Boolean = false, block: () -> Unit): Boolean {
        if (!loaded) return false
        try {
            store.transaction(block)
            return true
        } catch (_: Exception) {
            try {
                check(!book.restoring)
                needsBaseline = true
                book = book.reload(store.readRows(book.options))
            } catch (_: Exception) { stopRecording() }
            if (!cleaning || !loaded) error = "Some activity couldn’t be saved. Check free space on your phone."
            return false
        }
    }

    private fun cleanUp() {
        if (!book.restoring && (book.sessionStart != 0L || book.hasRecords)) transaction {
            book.trim(System.currentTimeMillis(), ZoneId.systemDefault())
        }
    }

    fun trim() { scope.launch { cleanUp(); publish() } }

    suspend fun beginSession() = withContext(dispatcher) {
        book.sessionStart = System.currentTimeMillis()
        publish()
    }

    private fun ingest(events: JSONArray, more: Boolean) {
        val now = System.currentTimeMillis()
        val elapsed = System.nanoTime() / 1_000_000
        if (loaded) {
            // Query each new package outside SQLite. The last native page
            // can contain every open flow, so bound the package cache too.
            var start = 0
            do {
                val page = if (release != null) book.newReleases(events, start, release) else null
                val end = page?.end ?: events.length()
                val success = transaction {
                    book.accept(events.entries(start, end), now, elapsed, ZoneId.systemDefault(),
                        more || end < events.length(), page?.versions.orEmpty())
                }
                if (!success) break
                start = end
            } while (start < events.length())
        }
        if (!more) publish()
    }

    // One poll can span several pages. Drain them in order with bounded memory
    // before another poll or a stop, including when the service is revoked.
    suspend fun drain(first: Doc) = withContext(dispatcher + NonCancellable) {
        var page = first
        do {
            val more = page.optBoolean("moreEvents")
            ingest(page.optJSONArray("events") ?: JSONArray(), more)
            if (more) page = Native.request("events")
        } while (more)
    }

    fun appendChunk(id: String, part: String, index: Int, data: ByteArray) {
        check(loaded)
        store.appendChunk(id, part, index, data)
    }

    override suspend fun captureParts(row: HistoryEntry): CaptureParts? =
        row.payload?.let { CaptureParts.inline(it) } ?: partsFor(row.id)

    private suspend fun partsFor(id: String): CaptureParts? = withContext(dispatcher) {
        val row = book.find(id) ?: return@withContext null
        try {
            val live = if (row.status == "active") Native.request("capture", doc("id" to id)) else null
            val tail = if (live != null) CapturedBytes.read(live, MAX_INLINE_CAPTURE_KIB) else store.loadPayload(row)
            val info = live ?: if (row.details.isEmpty()) Doc() else Doc(row.details)
            val counts = capturePartNames.associateWith { info.optInt(it + "Chunks") }.filterValues { it > 0 }
            if (counts.isEmpty() && tail == null) return@withContext null
            val n = store.captureId(row)
            CaptureParts(counts, tail, info.optLong("packetsCaptured")) { part, index ->
                withContext(dispatcher) {
                    // A delayed read must not follow a reused row number into a new session.
                    val current = book.find(id)?.let(store::captureId)
                    if (n == 0L || current == null || kotlin.math.abs(current) != kotlin.math.abs(n)) null
                    else try { store.chunk(current, part, index) } catch (_: Exception) { null }
                }
            }
        } catch (_: Exception) { null }
    }

    override suspend fun loadPayload(id: String, limit: Int): CapturedBytes? = withContext(Dispatchers.Default) {
        partsFor(id)?.inspection(limit)
    }

    suspend fun endSession() = withContext(dispatcher + NonCancellable) {
        try {
            book.reset()
        } catch (_: Exception) {
            error = "Couldn’t remove the encrypted temporary file."
        }
        publish(reset = true)
    }

    fun resetUnsupported() = runDeletion(all = true) {
        check(unsupportedVersion)
        store.clearUnsupported()
        book = HistoryBook(HistoryState(sessionStart = book.sessionStart), store, monitoring())
        unsupportedVersion = false
        loaded = true
        error = null
    }

    fun configure(change: (HistoryOptions) -> HistoryOptions) {
        scope.launch {
            if (!loaded) return@launch
            try {
                val next = change(book.options)
                if (next == book.options) return@launch
                store.saveOptions(next)
                val resize = next.captureKiB != book.options.captureKiB
                book.options = next
                error = null
                cleanUp()
                publish()
                if (resize) applyCapture()
            } catch (_: Exception) {
                error = "Activity settings weren’t saved."
                publish()
            }
        }
    }

    fun delete(ids: Set<String>? = null) = runDeletion(all = ids == null) {
        check(loaded)
        book.deleteCompleted(ids)
    }

    fun changeLimit(change: CleanupChange) {
        if (!change.tighterThan(state.value.options) || state.value.storageBytes == 0L) {
            configure(change::applyTo)
            return
        }
        runDeletion(all = false, change = change, capturesOnly = change.limit.capturesOnly) {
            check(loaded)
            val before = book.snapshot()
            val options = change.applyTo(before.options)
            store.saveOptions(options)
            book.options = options
            error = null
            val rows = change.rows(before, System.currentTimeMillis(), ZoneId.systemDefault())
            cleanInBatches(before, rows, change.limit.capturesOnly, change)
        }
    }

    fun clearCaptures() = runDeletion(all = false, capturesOnly = true) {
        check(loaded)
        val before = book.snapshot()
        val rows = before.events.asSequence().filter { it.status != "active" && it.captureSize > 0 }
        cleanInBatches(before, rows, capturesOnly = true)
    }

    // Bound SQLite journals on large histories. Publish only lightweight counters
    // between commits so the Activity list doesn't re-filter every batch.
    private fun cleanInBatches(
        before: HistoryState, rows: Sequence<HistoryEntry>, capturesOnly: Boolean, change: CleanupChange? = null,
    ) {
        val batch = ArrayList<HistoryEntry>(512)
        var bytes = 0L
        fun commit() {
            if (batch.isEmpty()) return
            check(transaction(cleaning = true) { book.applyBatch(batch, capturesOnly) })
            val freed = before.completedBytes - book.historyBytes - book.captureBytes
            mutableDeletion.value = HistoryDeletion(false, HistoryDeletion.Stage.RUNNING, change, capturesOnly,
                freed, book.historyBytes, book.captureBytes + store.pendingBytes)
            batch.clear()
            bytes = 0
        }
        for (row in rows) {
            batch.add(row)
            bytes += row.diskSize
            if (batch.size == 512 || bytes >= 32L * 1024 * 1024) commit()
        }
        commit()
    }

    fun dismissDeletion(result: HistoryDeletion) {
        if (!result.running) mutableDeletion.compareAndSet(result, null)
    }

    // Claim the operation before it queues behind a poll or a large write.
    @Synchronized
    private fun runDeletion(
        all: Boolean, change: CleanupChange? = null, capturesOnly: Boolean = false, action: () -> Unit,
    ) {
        if (mutableDeletion.value?.running == true) return
        mutableDeletion.value = HistoryDeletion(all, HistoryDeletion.Stage.RUNNING, change, capturesOnly)
        scope.launch {
            val stage = try {
                state.first { !it.restoring }
                action()
                HistoryDeletion.Stage.SUCCEEDED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                HistoryDeletion.Stage.FAILED
            }
            publish(reset = true)
            val result = HistoryDeletion(all, stage, change, capturesOnly, mutableDeletion.value?.freed ?: 0L)
            mutableDeletion.value = result
            if (result.stage == HistoryDeletion.Stage.SUCCEEDED) {
                delay(4_000)
                dismissDeletion(result)
            }
        }
    }
}
