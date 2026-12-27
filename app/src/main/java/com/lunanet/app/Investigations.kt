package com.lunanet.app

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class Investigations(private val history: ActivityRecords, open: () -> HistoryStore) : ActivityRecords {
    private val store = InvestigationStore(open)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val contents = MutableStateFlow(InvestigationState())
    val library: StateFlow<InvestigationState> = contents.asStateFlow()
    private val records = MutableStateFlow(HistoryState())
    override val state: StateFlow<HistoryState> = records.asStateFlow()
    override val links = ActivityLinks()
    override val investigations get() = this

    private val initialized = scope.launch { lock.withLock { reload() } }

    private fun publish(value: InvestigationState) {
        val events = value.bookmarks.values.map { it.entry }
        records.value = HistoryState(events = events, storageBytes = value.bytes,
            completedCaptureBytes = events.sumOf { it.captureSize }, ready = value.ready,
            error = value.error.ifEmpty { null }, removalRevision = state.value.removalRevision + 1)
        contents.value = value
    }

    private fun reload() {
        try {
            publish(store.load())
        } catch (_: Exception) {
            publish(InvestigationState(error = "Couldn’t open bookmarks. Unlock your phone and reopen Luna Net."))
        }
    }

    // Rotation or a lock may dismiss the editor while the copy is running.
    // The library owns the operation once the user has confirmed it.
    private suspend fun edit(total: Int = 0, change: suspend (InvestigationState) -> InvestigationState): String? =
        scope.async {
            initialized.join()
            lock.withLock {
                val before = contents.value
                if (!before.ready) return@withLock before.error
                contents.value = before.copy(busy = true, total = total)
                try {
                    publish(store.commit(before) { change(before) })
                    null
                } catch (e: Exception) {
                    // A rolled back copy may have created pending chunk keys.
                    // Reopen committed rows before accepting another edit.
                    reload()
                    when (e) {
                        is CaptureUnavailable -> "Captured data is no longer available. Reopen the record and try again."
                        is InvalidInvestigation -> e.message
                        else -> "Couldn’t save changes. Check free space and try again."
                    }
                }
            }
        }.await()

    suspend fun save(entry: HistoryEntry, note: String, tags: List<String>, caseIds: Set<String>): String? {
        if (note.length > 8000 || tags.size > 32 || tags.any { it.isBlank() || it.length > 60 })
            return "Check the note and tags."
        return saveEntries(listOf(entry), caseIds.toSet(), note.trim(), tags.map(String::trim).distinctBy { it.lowercase() })
    }

    suspend fun saveAll(entries: List<HistoryEntry>, caseIds: Set<String>) =
        saveEntries(entries, caseIds.toSet(), null, emptyList())

    private suspend fun saveEntries(entries: List<HistoryEntry>, caseIds: Set<String>, note: String?,
        tags: List<String>): String? = edit(entries.size) { before ->
        if (!before.cases.map { it.id }.containsAll(caseIds)) throw InvalidInvestigation("Choose an existing investigation.")
        val marks = before.bookmarks.toMutableMap()
        val now = System.currentTimeMillis()
        var updated = 0L
        for ((index, entry) in entries.withIndex()) {
            val saved = marks[entry.id]
            marks[entry.id] = when {
                saved == null -> Bookmark(store.snapshot(entry, history), note.orEmpty(), tags, caseIds, now)
                note != null -> saved.copy(note = note, tags = tags, caseIds = caseIds)
                saved.caseIds.containsAll(caseIds) -> saved
                else -> saved.copy(caseIds = saved.caseIds + caseIds)
            }
            val tick = System.nanoTime()
            if (tick - updated > 150_000_000L) {
                contents.value = contents.value.copy(completed = index + 1)
                updated = tick
            }
        }
        before.copy(bookmarks = marks)
    }

    suspend fun remove(id: String) = edit { it.copy(bookmarks = it.bookmarks - id) }

    suspend fun updateMembership(caseId: String, add: Set<String>, remove: Set<String>) = edit { before ->
        if (before.cases.none { it.id == caseId }) throw InvalidInvestigation("This investigation no longer exists.")
        val marks = before.bookmarks.mapValues { (id, mark) ->
            when {
                id in add && caseId !in mark.caseIds -> mark.copy(caseIds = mark.caseIds + caseId)
                id in remove && caseId in mark.caseIds -> mark.copy(caseIds = mark.caseIds - caseId)
                else -> mark
            }
        }
        before.copy(bookmarks = marks)
    }

    suspend fun saveCase(item: Investigation) = edit { before ->
        val cleaned = item.copy(name = item.name.trim(), note = item.note.trim())
        if (item.id.isBlank() || cleaned.name.length !in 1..80 || cleaned.note.length > 8000)
            throw InvalidInvestigation("Check the name and notes.")
        if (before.cases.any { it.id != item.id && it.name.equals(cleaned.name, true) })
            throw InvalidInvestigation("An investigation already has this name.")
        val cases = before.cases.toMutableList()
        val i = cases.indexOfFirst { it.id == item.id }
        if (i == -1) cases.add(cleaned) else cases[i] = cleaned
        before.copy(cases = cases)
    }

    suspend fun deleteCase(id: String) = edit { before ->
        before.copy(cases = before.cases.filterNot { it.id == id }, bookmarks = before.bookmarks.mapValues { (_, saved) ->
            if (id in saved.caseIds) saved.copy(caseIds = saved.caseIds - id) else saved
        })
    }

    suspend fun clear() = edit { InvestigationState(ready = true) }

    private suspend fun <T> read(row: HistoryEntry, block: () -> T?): T? = withContext(Dispatchers.IO) {
        lock.withLock {
            if (contents.value.bookmarks[row.id]?.entry?.diskId != row.diskId) return@withLock null
            try { block() } catch (_: Exception) { null }
        }
    }

    override suspend fun captureParts(row: HistoryEntry): CaptureParts? = read(row) {
        store.parts(row) { part, index -> read(row) { store.page(row, part, index) } }
    }

    override suspend fun loadPayload(id: String, limit: Int): CapturedBytes? {
        val row = contents.value.bookmarks[id]?.entry ?: return null
        return captureParts(row)?.inspection(limit)
    }
}

private class InvalidInvestigation(message: String) : Exception(message)
