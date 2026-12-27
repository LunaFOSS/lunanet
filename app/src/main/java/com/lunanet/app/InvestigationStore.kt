package com.lunanet.app

import kotlinx.coroutines.*
import org.json.JSONArray
import java.util.concurrent.Executors

internal fun Investigation.document() = doc("id" to id, "name" to name, "note" to note)
internal fun Bookmark.annotation() = doc("id" to entry.id, "note" to note, "tags" to JSONArray(tags),
    "caseIds" to JSONArray(caseIds), "savedAt" to savedAt)

// This database has its own Vault key. It never shares disk IDs, retention
// limits or temporary keys with the recorder.
internal class InvestigationStore(private val open: () -> HistoryStore) {
    private lateinit var store: HistoryStore
    private val options = HistoryOptions(persistent = true, days = 0, maxMiB = 0, maxCaptureMiB = 0)

    fun load(): InvestigationState {
        if (::store.isInitialized) store.close()
        store = open()
        store.prepare()
        if (!store.persistentKeyAvailable) return InvestigationState(ready = true)
        store.prepareAnnotations()
        val rows = store.readRows(options).events.associateBy { it.diskId }
        val cases = mutableListOf<Investigation>()
        val bookmarks = mutableMapOf<String, Bookmark>()
        var bytes = 0L
        store.readAnnotations { n, data, size ->
            bytes += size
            if (n < 0) {
                cases += Investigation(data.id, data.name, data.text("note"))
            } else {
                val row = rows.getValue(n)
                check(row.id == data.id)
                bookmarks[row.id] = Bookmark(row, data.text("note"), data.values("tags"),
                    data.values("caseIds").toSet(), data.getLong("savedAt"))
                bytes += row.diskSize
            }
        }
        check(bookmarks.size == rows.size)
        return InvestigationState(ready = true, bookmarks = bookmarks, cases = cases, bytes = bytes)
    }

    suspend fun commit(before: InvestigationState, change: suspend () -> InvestigationState): InvestigationState {
        if (!store.persistentKeyAvailable) {
            store.saveOptions(options)
            store.prepareAnnotations()
        }
        // SQLite transactions belong to one thread. Fetch one page at a time
        // from the recorder without blocking its writer or holding a second copy.
        return Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            withContext(worker) {
                lateinit var result: InvestigationState
                store.transaction {
                    val next = change()
                    if (before.cases != next.cases) {
                        for (i in 0 until maxOf(before.cases.size, next.cases.size)) {
                            val item = next.cases.getOrNull(i)
                            if (before.cases.getOrNull(i) != item) store.annotate(-1L - i, item?.document())
                        }
                    }
                    for ((id, old) in before.bookmarks) if (id !in next.bookmarks) {
                        store.annotate(old.entry.diskId, null)
                        store.delete(old.entry)
                    }
                    var bytes = 0L
                    for ((id, mark) in next.bookmarks) {
                        bytes += mark.entry.diskSize
                        if (before.bookmarks[id] !== mark) store.annotate(mark.entry.diskId, mark.annotation())
                    }
                    result = next.copy(bytes = bytes + store.annotationBytes())
                }
                result
            }
        }
    }

    suspend fun snapshot(entry: HistoryEntry, history: ActivityRecords): HistoryEntry {
        require(entry.id.isNotBlank() && entry.status != "total")
        val capture = if (entry.hasPayload || entry.hasPackets) history.captureParts(entry)
            ?: throw CaptureUnavailable() else null
        var details = entry.details
        if (capture != null) {
            val info = if (details.isBlank()) Doc() else Doc(details)
            for (part in capturePartNames) {
                val count = capture.chunks(part)
                if (count > 0) info.put(part + "Chunks", count) else info.remove(part + "Chunks")
                for (i in 0 until count) {
                    val page = capture.read(part, i) ?: throw CaptureUnavailable()
                    store.appendChunk(entry.id, part, i, page)
                }
            }
            if (capture.packetCount > 0) info.put("packetsCaptured", capture.packetCount)
            details = if (info.length() > 0) info.toString() else ""
        }
        return store.save(entry.copy(diskId = 0, payload = capture?.tail, details = details,
            storedPayload = capture != null && (capture.count("sent") > 0 || capture.count("received") > 0),
            hasPackets = capture != null && capture.count("pcap") > 0))
    }

    fun parts(entry: HistoryEntry, read: suspend (String, Int) -> ByteArray?): CaptureParts? {
        if (!entry.hasPayload && !entry.hasPackets) return null
        val info = if (entry.details.isEmpty()) Doc() else Doc(entry.details)
        val counts = capturePartNames.associateWith { info.optInt(it + "Chunks") }.filterValues { it > 0 }
        return CaptureParts(counts, store.loadPayload(entry), info.optLong("packetsCaptured"), load = read)
    }

    fun page(entry: HistoryEntry, part: String, index: Int) = store.chunk(entry.diskId, part, index)
}

internal class CaptureUnavailable : Exception()
