package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BookmarkAction(entry: HistoryEntry, history: ActivityRecords, openLibrary: (() -> Unit)? = null) {
    val library = history.investigations
    val state by library.library.collectAsStateWithLifecycle()
    val saved = state.bookmarks[entry.id]
    var editing by rememberMenuState(false, entry.id)
    val label = if (saved == null) "Bookmark event" else "Edit bookmark"
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(),
    ) {
        IconButton({ editing = true }, Modifier.size(40.dp)) {
            Icon(if (saved == null) Icons.Outlined.BookmarkBorder else Icons.Filled.Bookmark,
                label, tint = MaterialTheme.colorScheme.primary)
        }
    }
    if (editing) BookmarkEditor(entry, library, openLibrary) { editing = false }
}

internal class InvestigationWrite(private val scope: CoroutineScope) {
    var writing by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun submit(done: () -> Unit, save: suspend () -> String?) {
        if (writing) return
        writing = true
        error = null
        scope.launch {
            try {
                error = save()
                ensureActive()
                if (error == null) done()
            } finally { writing = false }
        }
    }
}

@Composable
internal fun rememberInvestigationWrite(): InvestigationWrite {
    val scope = rememberCoroutineScope()
    return remember(scope) { InvestigationWrite(scope) }
}

@Composable
internal fun InvestigationProgress(state: InvestigationState) {
    if (state.error.isNotEmpty()) RuleWarning(state.error)
    else if (!state.ready || state.busy) {
        if (state.total > 1) {
            LinearProgressIndicator(progress = { state.completed.toFloat() / state.total }, Modifier.fillMaxWidth())
            Caption("Saving bookmarks · ${state.completed} of ${state.total}")
        } else LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

private fun parseTags(text: String) = text.split(',', '\n')
    .map { it.trim().trimStart('#').trimStart() }
    .filter(String::isNotEmpty)
    .distinctBy { it.lowercase() }

@Composable
internal fun BookmarkEditor(
    entry: HistoryEntry, library: Investigations, openLibrary: (() -> Unit)? = null, close: () -> Unit,
) {
    BookmarkForm(library, entry, null, openLibrary, close)
}

@Composable
internal fun SaveToInvestigation(entries: List<HistoryEntry>, history: History, linked: Boolean = false, close: () -> Unit) {
    BookmarkForm(history.investigations, null, entries, null, close, linked)
}

@Composable
private fun BatchSummary(entries: List<HistoryEntry>, saved: Map<String, Bookmark>) {
    val summary by produceState("", entries, saved) {
        value = withContext(Dispatchers.Default) {
            var existing = 0
            var bytes = 0L
            var active = false
            for (row in entries) {
                if (row.id in saved) existing++ else {
                    bytes += row.captureSize
                    if (row.status == "active") active = true
                }
            }
            joinFields(
                if (existing > 0) "$existing already saved" else "",
                if (bytes > 0) "${trafficBytes(bytes)} of captured data to copy" else "",
                if (active) "Active connections are saved as they are now" else "",
            )
        }
    }
    Section(requestCount(entries.size))
    if (summary.isNotEmpty()) Caption(summary)
    if (saved.isNotEmpty()) Caption("Existing bookmarks keep their notes, tags and investigations.")
}

@Composable
private fun BookmarkForm(
    library: Investigations, entry: HistoryEntry?, batch: List<HistoryEntry>?,
    openLibrary: (() -> Unit)?, close: () -> Unit, linked: Boolean = false,
) {
    val state by library.library.collectAsStateWithLifecycle()
    val original = state.bookmarks[entry?.id]
    val title = when {
        linked -> "Bookmark linked events"
        batch != null -> "Bookmark results"
        original != null -> "Edit bookmark"
        else -> "Bookmark event"
    }
    val operation = rememberInvestigationWrite()
    val writing = operation.writing || state.busy
    var creating by rememberMenuState(false)
    var deleting by remember { mutableStateOf(false) }
    var selected by retain(original?.entry?.id) { mutableStateOf(original?.caseIds.orEmpty()) }
    var note by retain(original?.entry?.id) { mutableStateOf(original?.note.orEmpty()) }
    var labels by retain(original?.entry?.id) { mutableStateOf(original?.tags.orEmpty().joinToString()) }
    val tags = remember(labels) { parseTags(labels) }
    val problem = when {
        note.length > 8000 -> "Use up to 8,000 characters for the note."
        tags.size > 32 -> "Use up to 32 tags."
        tags.any { it.length > 60 } -> "Use up to 60 characters per tag."
        else -> null
    }
    var search by retain { mutableStateOf("") }
    val cases = remember(state.cases, search) { state.cases.filter { it.name.contains(search.trim(), true) } }
    SheetFrame(title, close) {
        if (!state.ready || state.error.isNotEmpty()) {
            Column(Modifier.padding(horizontal = 18.dp)) { InvestigationProgress(state) }
            return@SheetFrame
        }
        SheetList {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (entry != null) {
                        val row = original?.entry ?: entry
                        Line(row.destination.ifBlank { "Unknown destination" },
                            joinFields(appDisplayName(row.app), row.dateText(), trafficBytes(row.bytes)),
                            leading = { AppIcon(row.app) })
                        if (original != null) Caption(joinFields("Saved ${timestamp(original.savedAt)}",
                            if (row.status == "active") "Active when saved" else ""))
                        else if (row.status == "active") Caption("Only the data available now will be saved.")
                    } else if (batch != null) {
                        BatchSummary(batch, state.bookmarks)
                        if (linked) Caption("Includes this event and the available matches, including possible links marked ≈.")
                    }
                    if (original == null) Caption("Bookmarks keep an encrypted copy, including captured data, even if History is paused or cleared.")
                    if (entry != null) {
                        Field("Notes", note, lines = 6) { note = it }
                        Field("Tags", labels, placeholder = "Separate tags with commas") { labels = it }
                        problem?.let { RuleWarning(it) }
                    }
                    Section("Investigations · optional")
                    Caption(when {
                        batch != null -> "Add these bookmarks to one or more groups. Existing memberships stay unchanged."
                        original != null -> "Uncheck a group to remove this bookmark from it. The bookmark stays saved."
                        else -> "Group related bookmarks for review. Choose as many groups as you like."
                    })
                    Line("New investigation", icon = Icons.Outlined.CreateNewFolder, onClick = { creating = true })
                    if (state.cases.size > 8) SearchField("Search investigations", search) { search = it }
                }
            }
            items(cases, key = { it.id }) { case ->
                val checked = case.id in selected
                Line(case.name, description = case.note,
                    onClick = { selected = if (checked) selected - case.id else selected + case.id }) {
                    GroupCheckbox(checked)
                }
            }
            if (original != null) item {
                if (openLibrary != null) Line("Open bookmarks", icon = Icons.Outlined.Bookmarks,
                    onClick = { close(); openLibrary() })
                TextButton({ deleting = true }, enabled = !writing) {
                    Text("Remove bookmark", color = MaterialTheme.colorScheme.error)
                }
            }
        }
        Column(Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
            operation.error?.let { RuleWarning(it) }
            InvestigationProgress(state)
            MainButton(if (original != null) "Save changes" else if (batch != null) "Save bookmarks" else "Save bookmark",
                enabled = !writing && problem == null && batch?.isEmpty() != true, icon = Icons.Outlined.Bookmark) {
                val ids = selected
                val text = note.trim()
                operation.submit(close) {
                    if (batch != null) library.saveAll(batch, ids)
                    else library.save(requireNotNull(entry), text, tags, ids)
                }
            }
        }
    }
    if (creating) InvestigationEditor(library, null, { creating = false }) { id ->
        if (id != null) selected = selected + id
        search = ""
    }
    if (deleting && original != null) DecisionDialog("Remove bookmark?",
        "Delete this saved copy, its captured data, notes and tags from every investigation. The original event in History is unaffected.",
        "Remove", { deleting = false }, !writing) {
        deleting = false
        operation.submit(close) { library.remove(original.entry.id) }
    }
}

@Composable
internal fun InvestigationEditor(
    library: Investigations, original: Investigation?, close: () -> Unit, saved: (String?) -> Unit,
) {
    val state by library.library.collectAsStateWithLifecycle()
    val id = retain { original?.id ?: newId() }
    var name by retain { mutableStateOf(original?.name.orEmpty()) }
    var note by retain { mutableStateOf(original?.note.orEmpty()) }
    var deleting by remember { mutableStateOf(false) }
    val operation = rememberInvestigationWrite()
    val writing = operation.writing || state.busy
    val problem = when {
        name.trim().length > 80 -> "Use up to 80 characters for the name."
        note.length > 8000 -> "Use up to 8,000 characters for the note."
        state.cases.any { it.id != id && it.name.equals(name.trim(), true) } -> "This name is already in use."
        else -> null
    }
    Sheet(if (original == null) "New investigation" else "Edit investigation", close) {
        if (original == null) Caption("An investigation groups related bookmarks. A bookmark can belong to several investigations.")
        Field("Investigation name", name) { name = it }
        Field("Notes", note, lines = 6) { note = it }
        problem?.let { RuleWarning(it) }
        operation.error?.let { RuleWarning(it) }
        InvestigationProgress(state)
        MainButton(if (original == null) "Create" else "Save changes",
            enabled = !writing && problem == null && name.isNotBlank()) {
            val item = Investigation(id, name.trim(), note.trim())
            operation.submit({ close(); saved(id) }) { library.saveCase(item) }
        }
        if (original != null) TextButton({ deleting = true }, enabled = !writing) {
            Text("Delete investigation", color = MaterialTheme.colorScheme.error)
        }
    }
    if (deleting && original != null) DeleteInvestigationDialog(original, writing, { deleting = false }) {
        deleting = false
        operation.submit({ close(); saved(null) }) { library.deleteCase(id) }
    }
}

@Composable
internal fun DeleteInvestigationDialog(item: Investigation, busy: Boolean, close: () -> Unit, confirm: () -> Unit) {
    DecisionDialog("Delete “${item.name}”?",
        "Only this investigation and its notes will be deleted. All bookmarks, captured data and other investigations will stay saved.",
        "Delete", close, !busy, confirm)
}
