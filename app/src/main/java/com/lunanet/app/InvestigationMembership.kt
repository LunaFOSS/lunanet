package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun InvestigationMembership(
    library: Investigations, item: Investigation, state: InvestigationState, labels: Map<String, String>, close: () -> Unit,
) {
    var search by retain(item.id) { mutableStateOf("") }
    val selection by bookmarkSelection(state, labels, caseId = null, tag = "", search = search)
    val rows = selection?.rows
    val matches = remember(rows) { rows.orEmpty().mapTo(linkedSetOf()) { it.id } }
    val original = remember(item.id, state.bookmarks) {
        state.bookmarks.values.mapNotNullTo(linkedSetOf()) { if (item.id in it.caseIds) it.entry.id else null }
    }
    var added by retain(item.id) { mutableStateOf(emptySet<String>()) }
    var removed by retain(item.id) { mutableStateOf(emptySet<String>()) }
    val selected = remember(original, added, removed) { (original + added) - removed }
    fun select(ids: Set<String>) {
        added = ids - original
        removed = original - ids
    }
    val operation = rememberInvestigationWrite()
    val writing = operation.writing || state.busy
    SheetFrame("Choose bookmarks", close) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
            Text(joinFields(item.name, "${selected.size} selected"), style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            SearchField("Search bookmarks", search) { search = it }
        }
        SheetList {
            item { Caption("Unchecked items stay in Bookmarks.") }
            when {
                rows == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                rows.isEmpty() -> item { Caption(if (state.bookmarks.isEmpty()) "No bookmarks yet" else "No matching bookmarks") }
                else -> items(rows, key = { it.id }) { row ->
                    val checked = row.id in selected
                    val mark = state.bookmarks.getValue(row.id)
                    val label = labels[row.app] ?: row.app.ifEmpty { "Unknown app" }
                    val detail = joinFields(label, row.dateText(HistorySource.EVENTS),
                        if (row.dns) "DNS" else row.applicationProtocol.ifEmpty { row.protocol.uppercase() })
                    val note = joinFields(mark.tags.joinToString(" ") { "#$it" }, mark.note)
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = !writing, role = Role.Checkbox) {
                        select(if (it) selected + row.id else selected - row.id)
                    }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AppIcon(row.app, 28.dp)
                        Column(Modifier.weight(1f)) {
                            Text((if (row.inferred) "≈ " else "") + row.destination.ifBlank { "Unknown destination" },
                                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(detail, style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Checkbox(checked, onCheckedChange = null)
                    }
                }
            }
        }
        operation.error?.let { RuleWarning(it) }
        InvestigationProgress(state)
        GroupMoveBar(matches, search, selected, writing, ::select, label = "Save changes",
            valid = state.ready && (added.isNotEmpty() || removed.isNotEmpty())) {
            val add = added
            val remove = removed
            operation.submit(close) { library.updateMembership(item.id, add, remove) }
        }
    }
}
