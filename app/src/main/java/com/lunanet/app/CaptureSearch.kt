package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.NavigateBefore
import androidx.compose.material.icons.automirrored.outlined.NavigateNext
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class CapturePage(val from: CaptureHit? = null) {
    val scroll = LazyListState()
}

private class CaptureProgress(val record: Int = 0, val bytes: Long = 0, val hits: List<CaptureHit> = emptyList())

@Composable
internal fun CaptureSearch(rows: List<HistoryEntry>, history: ActivityRecords, close: () -> Unit) {
    val available = remember(rows) { rows.filter { it.hasPayload } }
    var query by retain { mutableStateOf("") }
    var mode by retain { mutableStateOf(CaptureSearchMode.TEXT) }
    // The order is fixed for a visit. If cleanup removes a capture, invalidate
    // all recorded positions, including an open match and any earlier pages.
    val pages = retain(available.size) { mutableStateListOf<CapturePage>() }
    val current = pages.lastOrNull()
    var selected by rememberMenuState<CaptureHit?>(null, available.size)
    var status by remember(current) { mutableStateOf(CaptureProgress()) }
    var result by remember(current) { mutableStateOf<CaptureResults?>(null) }
    if (current != null) LaunchedEffect(current) {
        result = searchCaptures(available, mode, query, current.from, progress = { record, count, hits ->
            status = CaptureProgress(record, count, hits)
        }, load = history::captureParts)
    }

    fun previous() {
        if (pages.size > 1) pages.removeAt(pages.lastIndex) else close()
    }
    SheetFrame("Search captured data", close, back = ::previous) {
        if (available.isEmpty()) {
            Box(Modifier.padding(horizontal = 18.dp)) { Caption("Captured data is no longer available.") }
            return@SheetFrame
        }
        val page = result
        val hits = page?.hits ?: status.hits
        val emptyScroll = remember { LazyListState() }
        val focus = LocalFocusManager.current
        fun submit() {
            if (query.isEmpty()) return
            focus.clearFocus()
            pages.clear()
            pages.add(CapturePage())
        }
        SheetList(current?.scroll ?: emptyScroll) {
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (choice in CaptureSearchMode.entries) FilterChip(mode == choice, {
                        if (mode != choice) {
                            pages.clear()
                            mode = choice
                        }
                    }, { Text(choice.title) })
                }
                CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                    OutlinedTextField(query, {
                        query = it
                        pages.clear()
                    }, Modifier.fillMaxWidth(), singleLine = true,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { submit() }),
                        label = { Text(when (mode) {
                            CaptureSearchMode.TEXT -> "Find text"
                            CaptureSearchMode.HEX -> "Find hex"
                            CaptureSearchMode.REGEX -> "Regular expression"
                        }) },
                        trailingIcon = {
                            Row {
                                if (query.isNotEmpty()) CompactAction("Clear search", Icons.Outlined.Clear) {
                                    query = ""
                                    pages.clear()
                                }
                                CompactAction("Search payloads", Icons.Outlined.Search, enabled = query.isNotEmpty(),
                                    onClick = ::submit)
                            }
                        })
                }
                Spacer(Modifier.height(8.dp))
            }
            item {
                when {
                    current == null -> {
                        Caption("All pages · Sent and received · ${requestCount(available.size)}")
                        Caption(when (mode) {
                            CaptureSearchMode.TEXT -> "Exact UTF-8 text, including spaces and capitalization."
                            CaptureSearchMode.HEX -> "Enter hex pairs with or without spaces, such as 17 03 03."
                            CaptureSearchMode.REGEX -> "UTF-8 · RE2 syntax · Up to 512 bytes. Empty matches are skipped. " +
                                "Long patterns may miss or shorten matches beyond 8 KiB."
                        })
                    }
                    page == null -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Caption("Searching event ${status.record + 1} of ${available.size} · ${trafficBytes(status.bytes)}")
                        TextButton(onClick = { pages.clear() }) { Text("Cancel search") }
                    }
                    page.error != null -> RuleWarning(page.error)
                    else -> {
                        if (page.unavailable > 0) RuleWarning("Unreadable captures · ${page.unavailable}")
                        if (page.partial > 0) Caption("Partial captures · ${page.partial}")
                        if (page.clipped) Caption("Skipped matches longer than 8 KiB.")
                        if (pages.size > 1 || page.next != null) {
                            SearchPager(pages.size, page.next, ::previous) { pages.add(CapturePage(it)) }
                        } else Caption(when (hits.size) {
                            0 -> if (page.unavailable > 0) "No matches in readable data" else "No matches"
                            1 -> "1 match"
                            else -> "${hits.size} matches"
                        })
                    }
                }
            }
            items(hits) { hit ->
                val row = available[hit.record]
                Line(joinFields(hit.direction, byteRangeLabel(0 until hit.length, hit.offset)),
                    joinFields(appDisplayName(row.app), row.destination, row.dateText(HistorySource.EVENTS)),
                    onClick = { selected = hit })
                HorizontalDivider()
            }
            if (page != null && hits.size > 10 && (pages.size > 1 || page.next != null)) item {
                SearchPager(pages.size, page.next, ::previous) { pages.add(CapturePage(it)) }
            }
        }
    }
    selected?.let { hit ->
        CapturedMatch(available[hit.record], history, hit) { selected = null }
    }
}

private val CaptureHit.direction get() = if (part == "received") "Received" else "Sent"

@Composable
private fun SearchPager(page: Int, next: CaptureHit?, previous: () -> Unit, advance: (CaptureHit) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        CompactAction("Previous page", Icons.AutoMirrored.Outlined.NavigateBefore, enabled = page > 1, onClick = previous)
        Text("Page $page", style = MaterialTheme.typography.labelLarge)
        CompactAction("Next page", Icons.AutoMirrored.Outlined.NavigateNext, enabled = next != null) {
            next?.let(advance)
        }
    }
}

@Composable
private fun CapturedMatch(row: HistoryEntry, history: ActivityRecords, hit: CaptureHit, close: () -> Unit) {
    Sheet("Matching bytes", close) {
        Caption(joinFields(appDisplayName(row.app), row.destination, row.dateText()))
        var loading by remember { mutableStateOf(true) }
        val result by produceState<Pair<CaptureParts, MatchBytes>?>(null, hit) {
            value = withContext(Dispatchers.Default) {
                val source = history.captureParts(row) ?: return@withContext null
                val bytes = source.matchBytes(hit) ?: return@withContext null
                source to bytes
            }
            loading = false
        }
        val match = result
        if (match == null) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            else Caption("Matching bytes are no longer available.")
            return@Sheet
        }
        val (source, data) = match
        Caption("${hit.direction} · ${trafficBytes(source.streamSize(hit.part))} captured")
        if (!row.dns && row.protocol == "tcp" && source.count("pcap") > 0) {
            var following by rememberMenuState(false)
            TextButton(onClick = { following = true }) { Text("Follow TCP stream") }
            if (following) {
                TcpStreamSheet(source, row.ip, row.limitedPackets, match = hit, httpEntry = row) { following = false }
            }
        }
        HexBytes(data.bytes, data.base, initialRange = data.range)
    }
}
