package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private fun SnapshotField.matches(term: String) = label.contains(term, true) || before.contains(term, true) ||
    after.contains(term, true) || removed.any { it.contains(term, true) } || added.any { it.contains(term, true) }

private fun SnapshotChange.matches(term: String) = title.contains(term, true) || kind.contains(term, true) ||
    status.title.contains(term, true) || profile.contains(term, true) || fields.any { it.matches(term) }

private fun SnapshotChange.summary(): String {
    val field = fields.firstOrNull() ?: return children
    val value = when {
        field.added.isNotEmpty() || field.removed.isNotEmpty() -> listOfNotNull(
            field.removed.size.takeIf { it > 0 }?.let { "$it removed" },
            field.added.size.takeIf { it > 0 }?.let { "$it added" },
        ).joinToString()
        status == SnapshotStatus.CHANGED && (field.before.isNotEmpty() || field.after.isNotEmpty()) ->
            "${field.before.ifEmpty { "None" }} → ${field.after.ifEmpty { "None" }}"
        else -> field.after.ifEmpty { field.before }
    }
    return joinFields(field.label, value, if (fields.size > 1) "+${fields.size - 1}" else "")
}

@Composable
internal fun SnapshotChanges(
    changes: List<SnapshotChange>, header: @Composable () -> Unit = {}, onRestore: ((RestoreTarget) -> Unit)? = null,
) {
    var search by retain(changes) { mutableStateOf("") }
    var selected by rememberMenuState<SnapshotChange?>(null, changes)
    val term = search.trim()
    val matching = if (term.isEmpty()) changes else {
        val result = remember(changes, term) { mutableStateOf<List<SnapshotChange>?>(null) }
        LaunchedEffect(result) {
            result.value = withContext(Dispatchers.Default) {
                changes.filter { ensureActive(); it.matches(term) }
            }
        }
        result.value
    }
    Column {
        SheetList {
            item(contentType = "header") { Column { header() } }
            item(contentType = "filters") {
                if (changes.size > 6) SearchField("Search changes", search) { search = it }
                when {
                    changes.isEmpty() -> Caption("No configuration changes.")
                    matching == null -> DelayedProgress()
                    matching.isEmpty() -> Caption("No matching changes.")
                    onRestore != null && changes.any { it.target != null } ->
                        Caption("Open a profile, rule, group, data budget or DNS exception to restore it separately.")
                }
            }
            items(matching.orEmpty()) { change ->
                HorizontalDivider()
                Line(change.title, joinFields(change.kind, change.profile, change.status.title), onClick = { selected = change },
                    leading = if (change.icon == null) null else ({ RuleIconImage(change.icon, 26.dp) }),
                    description = change.summary())
            }
        }
    }
    selected?.let { change ->
        ChangeDetails(change, onRestore) { selected = null }
    }
}

private fun SnapshotChange.restoreLabel(): String {
    val subject = when (target?.kind) {
        RestoreKind.PROFILE -> "profile"
        RestoreKind.RULE -> "rule"
        RestoreKind.BUDGET -> "budget"
        RestoreKind.DNS_EXCEPTION -> "DNS exception"
        RestoreKind.GROUP -> if (kind == SharedGroup.SCHEDULE.title) "schedule" else "group"
        else -> "network setup"
    }
    return if (status == SnapshotStatus.REMOVED) "Remove $subject" else "Restore $subject"
}

@Composable
private fun ChangeDetails(change: SnapshotChange, restore: ((RestoreTarget) -> Unit)?, close: () -> Unit) {
    SheetFrame("${change.kind} changes", close) {
        SheetList {
            item {
                Text(change.title, style = MaterialTheme.typography.titleMedium)
                Caption(joinFields(change.profile, change.status.title))
                if (change.children.isNotEmpty()) Line("Also included", change.children)
            }
            for (field in change.fields) {
                item {
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider()
                    Section(field.label)
                    if (field.before.isNotEmpty() || field.after.isNotEmpty()) {
                        DetailField("Before", field.before.ifEmpty { "None" })
                        DetailField("After", field.after.ifEmpty { "None" })
                    }
                }
                if (field.removed.isNotEmpty()) item { Caption("Removed · ${field.removed.size}") }
                items(field.removed) { Member(it, field.apps) }
                if (field.added.isNotEmpty()) item { Caption("Added · ${field.added.size}") }
                items(field.added) { Member(it, field.apps) }
            }
        }
        if (restore != null && change.target != null) {
            Box(Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                MainButton(change.restoreLabel()) {
                    close()
                    restore(change.target)
                }
            }
        }
    }
}

@Composable
private fun Member(value: String, app: Boolean) {
    Row(Modifier.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (app) AppIcon(value, 24.dp)
        Column {
            val label = if (app) appDisplayName(value) else value
            Text(label, style = MaterialTheme.typography.bodyMedium)
            if (label != value) Caption(value)
        }
    }
}
