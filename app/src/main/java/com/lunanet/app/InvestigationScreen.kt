package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val UNFILED = "unfiled"
private const val UNFILED_DESCRIPTION = "Bookmarks that aren’t in an investigation"

private fun bookmarkCount(count: Int) = if (count == 1) "1 bookmark" else "$count bookmarks"

@Composable
private fun BookmarkMenu(
    result: HistoryResult?, state: InvestigationState, export: () -> Unit, search: () -> Unit, clear: (() -> Unit)?,
) {
    var open by rememberMenuState(false)
    Box {
        CompactAction("Bookmark actions", Icons.Outlined.MoreVert) { open = true }
        if (open) DialogBack { open = false }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem({ Text("Search captured data") }, { open = false; search() },
                enabled = result?.hasPayload == true,
                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.ManageSearch, null) })
            DropdownMenuItem({ Text("Export bookmarks") }, { open = false; export() },
                enabled = !result?.matching.isNullOrEmpty(),
                leadingIcon = { Icon(Icons.Outlined.FileDownload, null) })
            if (clear != null) {
                HorizontalDivider()
                DropdownMenuItem({ Text("Delete all bookmarks and investigations") }, { open = false; clear() },
                    enabled = !state.busy && (state.bookmarks.isNotEmpty() || state.cases.isNotEmpty()),
                    leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null) })
            }
        }
    }
}

@Composable
private fun TagFilter(tags: List<String>, tag: String, choose: (String) -> Unit) {
    if (tags.size > 4 || tags.sumOf { it.length } > 32) {
        Pick("Tag", tag, mapOf("" to "All tags") + tags.associateWith { it }, choose = choose)
    } else FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (item in tags) FilterChip(tag == item, { choose(if (tag == item) "" else item) }, { Text("#$item") })
    }
}

@Composable
private fun ColumnScope.InvestigationList(
    list: LazyListState, search: String, onSearch: (String) -> Unit,
    state: InvestigationState, select: (String) -> Unit, create: () -> Unit,
    edit: (Investigation) -> Unit, delete: (Investigation) -> Unit,
) {
    val matches = remember(state.cases, search) {
        val term = search.trim()
        state.cases.filter { it.name.contains(term, true) || it.note.contains(term, true) }
    }
    val counts by produceState(emptyMap<String, Int>(), state.bookmarks) {
        value = withContext(Dispatchers.Default) {
            buildMap {
                for (item in state.bookmarks.values) {
                    for (id in item.caseIds.ifEmpty { setOf(UNFILED) }) put(id, (get(id) ?: 0) + 1)
                }
            }
        }
    }
    SheetList(list) {
        item(contentType = "controls") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption("Group related bookmarks under a name. The same bookmark can belong to several investigations.")
                Line("New investigation", icon = Icons.Outlined.CreateNewFolder, onClick = create)
                if (state.cases.size > 8 || search.isNotEmpty()) SearchField("Search investigations", search, onSearch)
                if (matches.isEmpty() && search.isNotBlank()) Caption("No matching investigations.")
            }
        }
        items(matches, key = { it.id }) { item ->
            Column {
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        Line(item.name, bookmarkCount(counts[item.id] ?: 0), icon = Icons.Outlined.Folder,
                            onClick = { select(item.id) }, description = item.note)
                    }
                    InvestigationActions(item, !state.busy, edit, delete)
                }
            }
        }
        if (search.isBlank()) item(contentType = "unfiled") {
            HorizontalDivider()
            Line("Unfiled", bookmarkCount(counts[UNFILED] ?: 0), Icons.Outlined.FolderOff,
                onClick = { select(UNFILED) }, description = UNFILED_DESCRIPTION)
        }
    }
}

@Composable
private fun InvestigationActions(
    item: Investigation, enabled: Boolean, edit: (Investigation) -> Unit, delete: (Investigation) -> Unit,
) {
    CompactAction("Edit ${item.name}", Icons.Outlined.Edit, enabled) { edit(item) }
    CompactAction("Delete investigation ${item.name}", Icons.Outlined.DeleteOutline, enabled) { delete(item) }
}

private fun Bookmark.matches(term: String, labels: Map<String, String>, cases: Map<String, Investigation>): Boolean {
    fun String.hit() = contains(term, ignoreCase = true)
    return note.hit() || tags.any { it.hit() || "#$it".hit() } || labels[entry.app]?.hit() == true ||
        caseIds.any { cases[it]?.name?.hit() == true } || entry.containsTerm(term)
}

internal class BookmarkSelection(val rows: List<HistoryEntry>, val count: Int, val bytes: Long)

@Composable
internal fun bookmarkSelection(
    state: InvestigationState, labels: Map<String, String>, caseId: String?, tag: String, search: String,
): State<BookmarkSelection?> {
    val scope = remember(state.bookmarks, state.cases, caseId, tag, search, labels) { Any() }
    return key(scope) { produceState<BookmarkSelection?>(null) {
        if (search.isNotBlank() && state.bookmarks.size > 1000) delay(120)
        value = withContext(Dispatchers.Default) {
            val terms = search.trim().split(' ').filter(String::isNotEmpty)
            val cases = state.cases.associateBy { it.id }
            val rows = ArrayList<HistoryEntry>()
            var count = 0
            var bytes = 0L
            for ((index, item) in state.bookmarks.values.withIndex()) {
                if (index % 256 == 0) ensureActive()
                if (caseId == UNFILED && item.caseIds.isNotEmpty()) continue
                if (caseId != null && caseId != UNFILED && caseId !in item.caseIds) continue
                count++
                bytes += item.entry.diskSize
                if (tag.isNotEmpty() && item.tags.none { tag.equals(it, true) }) continue
                if (terms.any { !item.matches(it, labels, cases) }) continue
                rows += item.entry
            }
            BookmarkSelection(rows, count, bytes)
        }
    } }
}

private sealed interface BookmarkPage {
    class Detail(val id: String) : BookmarkPage { val visit = SheetVisit() }
    class Related(val query: HistoryQuery) : BookmarkPage { val visit = SheetVisit() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InvestigationsSheet(history: History, profile: Doc?, onRule: (RuleDraft) -> Unit, close: () -> Unit) {
    val library = history.investigations
    val state by library.library.collectAsStateWithLifecycle()
    val archive by library.state.collectAsStateWithLifecycle()
    val labels = historyAppNames(archive.events)
    val app = LocalContext.current.applicationContext as NetApplication
    val revision by app.databases.revision.collectAsStateWithLifecycle()
    val trackers = remember(revision) { ActivityTrackers { app.noBackupFilesDir } }
    val settings by app.settings.collectAsStateWithLifecycle()
    val view = retain { HistoryView(HistoryQuery()) }
    LaunchedEffect(settings) { settings?.let(view::refreshGroups) }
    val query = view.query
    var search by retain { mutableStateOf("") }
    var tag by retain { mutableStateOf("") }
    var caseId by retain { mutableStateOf<String?>(null) }
    var choosing by retain { mutableStateOf(false) }
    val groupList = rememberLazyListState()
    var groupSearch by retain { mutableStateOf("") }
    var editingCase by rememberMenuState<Investigation?>(null)
    var deletingCase by rememberMenuState<Investigation?>(null)
    var members by rememberMenuState(false)
    var creating by rememberMenuState(false)
    var clearing by remember { mutableStateOf(false) }
    var exporting by rememberMenuState(false)
    var searching by rememberMenuState(false)
    var editing by rememberMenuState<String?>(null)
    val operation = rememberInvestigationWrite()
    val pages = retain { mutableStateListOf<BookmarkPage>() }
    val current = state.cases.find { it.id == caseId }
    val caseNames = remember(state.cases) { state.cases.associate { it.id to it.name } }
    fun reset() {
        search = ""
        tag = ""
        view.reset(HistoryQuery())
    }
    fun select(id: String?) {
        caseId = id
        reset()
        choosing = false
    }
    fun showGroups() {
        select(null)
        choosing = true
    }
    LaunchedEffect(state.ready, caseId, current) {
        if (state.ready && caseId != null && caseId != UNFILED && current == null) {
            members = false
            showGroups()
        }
    }
    fun back() {
        when {
            choosing && groupSearch.isNotEmpty() -> groupSearch = ""
            view.canUndo -> view.back()
            tag.isNotEmpty() -> tag = ""
            search.isNotEmpty() -> search = ""
            caseId != null -> showGroups()
            choosing -> select(null)
            else -> close()
        }
    }
    val distinctTags by produceState<List<String>?>(null, state.bookmarks) {
        value = withContext(Dispatchers.Default) {
            state.bookmarks.values.asSequence().flatMap { it.tags }.distinctBy { it.lowercase() }
                .sortedBy { it.lowercase() }.toList()
        }
    }
    val tags = distinctTags.orEmpty()
    LaunchedEffect(distinctTags) { if (distinctTags != null && tag !in tags) tag = "" }
    val selected = if (choosing) null else bookmarkSelection(state, labels, caseId, tag, search).value
    val result by key(selected) {
        activityResults(query, HistorySource.EVENTS, selected?.rows.orEmpty(), labels, 0L, trackers)
    }
    val shown = if (selected == null) null else result
    val matching = shown?.matching.orEmpty()
    fun inspect(id: String) { pages.add(BookmarkPage.Detail(id)) }
    val filtered = query != HistoryQuery() || tag.isNotEmpty() || search.isNotBlank()
    SheetFrame("Bookmarks", close, back = ::back, titleAction = {
        if (!choosing && state.ready && state.error.isEmpty()) {
            BookmarkMenu(shown, state, export = { exporting = true }, search = { searching = true },
                clear = if (caseId == null) ({ clearing = true }) else null)
        }
    }) {
        if (!state.ready || state.error.isNotEmpty()) {
            Column(Modifier.padding(horizontal = 18.dp)) { InvestigationProgress(state) }
            return@SheetFrame
        }
        val groups = choosing || caseId != null
        SecondaryTabRow(selectedTabIndex = if (groups) 1 else 0) {
            Tab(!groups, onClick = { if (groups) select(null) }, text = { Text("All bookmarks") })
            Tab(groups, onClick = ::showGroups, text = { Text("Investigations") })
        }
        InvestigationProgress(state)
        Spacer(Modifier.height(10.dp))
        operation.error?.let { Box(Modifier.padding(horizontal = 18.dp)) { RuleWarning(it) } }
        if (choosing) {
            InvestigationList(groupList, groupSearch, { groupSearch = it }, state, ::select,
                { creating = true }, { editingCase = it }, { deletingCase = it })
            return@SheetFrame
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val stacked = maxWidth / LocalDensity.current.fontScale < 430.dp
            Column {
                SheetList {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (caseId == null) {
                                Caption(joinFields(bookmarkCount(state.bookmarks.size), if (state.bytes > 0) trafficBytes(state.bytes) else ""))
                            } else Panel {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CompactAction("Back to investigations", Icons.AutoMirrored.Outlined.ArrowBack, onClick = ::showGroups)
                                    Column(Modifier.weight(1f)) {
                                        Text(current?.name ?: "Unfiled", style = MaterialTheme.typography.titleMedium)
                                        selected?.let { Caption(joinFields(bookmarkCount(it.count),
                                            if (it.bytes > 0) trafficBytes(it.bytes) else "")) }
                                    }
                                    if (current != null) InvestigationActions(current, !state.busy,
                                        { editingCase = it }, { deletingCase = it })
                                }
                                if (current != null) {
                                    if (current.note.isNotBlank()) Text(current.note, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (state.bookmarks.isNotEmpty()) TextButton(onClick = { members = true }) {
                                        Icon(Icons.Outlined.Bookmarks, null, Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Choose bookmarks")
                                    }
                                } else Caption(UNFILED_DESCRIPTION)
                            }
                            if (state.bookmarks.isEmpty()) {
                                Caption("Tap the bookmark icon on a connection or DNS lookup to keep a copy here.")
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.weight(1f)) { SearchField("Search bookmarks", search) { search = it } }
                                    CompactAction("Filter bookmarks", Icons.Outlined.Tune, active = query != HistoryQuery()) {
                                        view.editor = ActivityFilterDraft(query)
                                    }
                                }
                                if (tags.isNotEmpty()) TagFilter(tags, tag) { tag = it }
                                if (filtered) Row(verticalAlignment = Alignment.CenterVertically) {
                                    val summary = joinFields(shown?.let { requestCount(it.total.count) }.orEmpty(),
                                        shown?.total?.let { trafficBytes(it.up + it.down) }.orEmpty(),
                                        query.viewFilters(labels), if (query.group == HistoryField.ROW) "" else query.group.title,
                                        if (query.order == HistoryOrder.RECENT) "" else query.order.title)
                                    Text(summary, Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodySmall)
                                    TextButton(onClick = ::reset) { Text("Reset") }
                                }
                                shown?.prior?.let {
                                    Caption(joinFields("Previous period", requestCount(it.count), trafficBytes(it.up + it.down)))
                                }
                                if (shown == null) DelayedProgress()
                                else if (matching.isEmpty() && shown.groups.isEmpty()) {
                                    Caption(if (filtered) "No matching bookmarks." else "No bookmarks here yet.")
                                }
                            }
                        }
                    }
                    if (shown != null) bookmarkRows(shown, query, state, labels, stacked, if (caseId == null) caseNames else emptyMap(),
                        inspect = ::inspect, edit = { editing = it }, change = view::commit)
                }
            }
        }
    }
    view.editor?.let { draft ->
        ActivityFilterEditor(draft, HistorySource.EVENTS, false, labels, selected?.rows.orEmpty(), 0, trackers,
            { view.editor = null }) {
            view.commit(it)
            view.editor = null
        }
    }
    if (creating) InvestigationEditor(library, null, { creating = false }, ::select)
    editingCase?.let { item ->
        InvestigationEditor(library, item, { editingCase = null }) { id ->
            if (id == null && caseId == item.id) showGroups()
        }
    }
    deletingCase?.let { item ->
        DeleteInvestigationDialog(item, state.busy || operation.writing, { deletingCase = null }) {
            deletingCase = null
            operation.submit({ if (caseId == item.id) showGroups() }) { library.deleteCase(item.id) }
        }
    }
    if (members && current != null) InvestigationMembership(library, current, state, labels) { members = false }
    editing?.let { id ->
        val item = state.bookmarks[id]
        if (item != null) BookmarkEditor(item.entry, library) { editing = null }
        else LaunchedEffect(id) { editing = null }
    }
    if (searching) CaptureSearch(matching, library) { searching = false }
    if (exporting) Sheet("Export bookmarks", { exporting = false }) {
        if (shown == null) DelayedProgress()
        else if (matching.isEmpty()) Caption("No matching bookmarks.")
        else {
            val items by produceState<List<Bookmark>?>(null, matching, state.bookmarks) {
                value = withContext(Dispatchers.Default) { matching.mapNotNull { state.bookmarks[it.id] } }
            }
            items?.let { InvestigationExport(it, library, current) } ?: DelayedProgress()
        }
    }
    if (clearing) DecisionDialog("Delete all bookmarks and investigations?",
        "This deletes every saved copy, capture, tag and note, including items outside the current filter. History is unaffected.",
        "Delete all", { clearing = false }, !state.busy) {
        clearing = false
        operation.submit({ select(null) }) { library.clear() }
    }
    BookmarkPages(pages, library, state, profile, trackers, labels, onRule)
}

@Composable
private fun BookmarkPages(
    pages: MutableList<BookmarkPage>, library: Investigations, state: InvestigationState, profile: Doc?,
    trackers: ActivityTrackers, labels: Map<String, String>, onRule: (RuleDraft) -> Unit,
) {
    pages.lastOrNull()?.let { page ->
        fun previous() { if (pages.lastOrNull() === page) pages.removeAt(pages.lastIndex) }
        key(page) {
            when (page) {
                is BookmarkPage.Detail -> {
                    val row = state.bookmarks[page.id]?.entry
                    if (row == null) LaunchedEffect(page) { previous() }
                    else HistoryDetail(row, HistorySource.EVENTS, library, profile, page.visit, ::previous,
                        related = { field, value -> pages.add(BookmarkPage.Related(groupSelector(field, value))) },
                        inspect = { pages.add(BookmarkPage.Detail(it)) }, delete = null, onRule = { onRule(RuleDraft(it, row.copy(payload = null))) })
                }
                is BookmarkPage.Related -> {
                    val archive by library.state.collectAsStateWithLifecycle()
                    val related by activityResults(page.query, HistorySource.EVENTS, archive.events, labels, 0L, trackers)
                    SheetFrame("Related bookmarks", ::previous, page.visit) {
                        SheetList {
                            val rows = related?.matching
                            if (rows == null) item { DelayedProgress() }
                            else if (rows.isEmpty()) item { Caption("No related bookmarks.") }
                            else items(rows, key = { it.id }) { row ->
                                HistoryRow(row, HistorySource.EVENTS, HistoryField.APP.display(row.app, labels), true) {
                                    pages.add(BookmarkPage.Detail(row.id))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.bookmarkRows(
    shown: HistoryResult, query: HistoryQuery, state: InvestigationState, labels: Map<String, String>, stacked: Boolean,
    caseNames: Map<String, String>,
    inspect: (String) -> Unit, edit: (String) -> Unit, change: (HistoryQuery) -> Unit,
) {
    if (query.group == HistoryField.ROW) {
        items(shown.matching, key = { it.id }) { row ->
            state.bookmarks[row.id]?.let { item ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        val group = item.caseIds.firstOrNull()?.let { caseNames[it] }?.let { name ->
                            if (item.caseIds.size == 1) "In $name" else "In $name +${item.caseIds.size - 1}"
                        }.orEmpty()
                        val note = joinFields(group, item.tags.joinToString { "#$it" }, item.note)
                            .replace('\n', ' ').let { if (it.length > 80) it.take(79) + "…" else it }
                        HistoryRow(row, HistorySource.EVENTS, HistoryField.APP.display(row.app, labels),
                            stacked, routeNote = note) { inspect(row.id) }
                    }
                    CompactAction("Edit bookmark for ${row.destination}", Icons.Outlined.EditNote) {
                        edit(row.id)
                    }
                }
            }
        }
    } else {
        val metric = if (query.order == HistoryOrder.RECENT) HistoryOrder.BYTES else query.order
        val max = shown.groups.maxOfOrNull { it.summary.metric(metric) }?.coerceAtLeast(1) ?: 1L
        items(shown.groups, key = { it.name }) { group ->
            GroupRow(group, query.group.display(group.name, labels), query, metric, max, stacked) {
                change(query.drillDown(group.name))
            }
        }
    }
}
