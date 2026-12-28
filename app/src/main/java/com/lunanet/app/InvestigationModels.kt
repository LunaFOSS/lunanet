package com.lunanet.app

import kotlinx.coroutines.flow.StateFlow

// Detail readers always resolve IDs and capture pages in the same collection.
// A bookmark must never follow its original event back into live History.
internal interface ActivityRecords {
    val state: StateFlow<HistoryState>
    val links: ActivityLinks
    val investigations: Investigations
    suspend fun captureParts(row: HistoryEntry): CaptureParts?
    suspend fun loadPayload(id: String, limit: Int = HTTP_PREVIEW_BYTES): CapturedBytes?
}

internal class CaptureUnavailable : Exception()

// Copy and export must agree about missing data. A readable packet trace
// alone is insufficient when the record also promises a stream.
internal suspend fun ActivityRecords.bookmarkCapture(row: HistoryEntry): CaptureParts? {
    if (!row.hasPayload && !row.hasPackets) return null
    val parts = captureParts(row) ?: throw CaptureUnavailable()
    if (row.hasPayload && !parts.hasStream || row.hasPackets && !parts.hasPackets) throw CaptureUnavailable()
    return parts
}

internal data class Investigation(val id: String, val name: String, val note: String = "")

internal data class Bookmark(
    val entry: HistoryEntry,
    val note: String,
    val tags: List<String>,
    val caseIds: Set<String>,
    val savedAt: Long,
)

internal data class InvestigationState(
    val ready: Boolean = false,
    val error: String = "",
    val busy: Boolean = false,
    val bookmarks: Map<String, Bookmark> = emptyMap(),
    val cases: List<Investigation> = emptyList(),
    val bytes: Long = 0,
    val completed: Int = 0,
    val total: Int = 0,
)
