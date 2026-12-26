package com.lunanet.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

// Match the router's list separators. A dash, slash, colon or wildcard belongs to the entry.
internal fun ruleItems(value: String): List<String> =
    value.splitToSequence(',', ' ', '\t', '\r', '\n').filter(String::isNotEmpty).distinct().toList()

internal enum class RuleList(val field: String, val title: String, val plural: String, val helpTitle: String) {
    APPS("apps", "Package names", "apps", "App package formats"),
    SITES("domains", "Website names", "websites", "Website name formats"),
    IPS("ips", "IP addresses or ranges", "IP entries", "IP address formats"),
    PORTS("ports", "Ports or ranges", "port entries", "Port formats");

    fun summary(raw: String): String {
        val items = ruleItems(raw)
        return when (items.size) {
            0 -> ""
            1 -> when {
                this == IPS && items.first() == "local" -> "local addresses"
                this == IPS && items.first() == "public" -> "public addresses"
                else -> items.first()
            }
            else -> "${items.size} $plural"
        }
    }
}

// Keep single entries editable in place. Never replace a field while someone is typing in it.
@Composable
internal fun RuleListField(kind: RuleList, value: String, title: String = kind.title, change: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val entries = remember(value) { ruleItems(value) }
    val edit = { focus.clearFocus(); open = true }
    val actions: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CompactAction("Edit ${title.lowercase()}", Icons.Outlined.EditNote, onClick = edit)
            RuleListHelp(kind)
        }
    }
    if (entries.size > 1 && !focused) {
        Panel {
            Line(title, kind.summary(value), onClick = edit, action = actions)
        }
    } else {
        OutlinedTextField(value, change, Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
            label = { Text(title) }, maxLines = 2, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            trailingIcon = actions)
    }
    if (open) RuleListEditor(kind, title, entries, { open = false }) {
        change(it.joinToString(", "))
        open = false
    }
}

@Composable
private fun RuleListEditor(kind: RuleList, title: String, initial: List<String>, close: () -> Unit, done: (List<String>) -> Unit) {
    var entries by remember { mutableStateOf(initial) }
    var input by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<String?>(null) }
    var search by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val pending = remember(input) { ruleItems(input) }
    val filtered = remember(entries, search) {
        val term = search.orEmpty().trim()
        if (term.isEmpty()) entries else entries.filter { it.contains(term, ignoreCase = true) }
    }
    fun resetInput() {
        input = ""
        editing = null
        error = null
    }
    fun applyInput(finish: Boolean) {
        if (busy || editing != null && pending.isEmpty()) return
        val next = when {
            pending.isEmpty() -> entries
            editing == null -> (pending + entries).distinct()
            else -> entries.flatMap { if (it == editing) pending else listOf(it) }.distinct()
        }
        busy = true
        error = null
        scope.launch {
            try {
                val issue = validateRuleList(kind.field, next)
                if (issue != null) {
                    error = issue
                } else if (finish) {
                    done(next)
                } else {
                    val first = next.indexOf(pending.first()).coerceAtLeast(0)
                    entries = next
                    resetInput()
                    list.scrollToItem(first)
                }
            } finally { busy = false }
        }
    }

    SheetFrame(title, close, titleAction = { RuleListHelp(kind) }, back = {
        when {
            search != null -> search = null
            editing != null -> resetInput()
            else -> close()
        }
    }) {
        Column(Modifier.padding(horizontal = 18.dp)) {
            if (search != null) {
                OutlinedTextField(search.orEmpty(), { search = it }, Modifier.fillMaxWidth(),
                    label = { Text("Search list") }, singleLine = true, trailingIcon = {
                        IconButton(onClick = { search = null }) { Icon(Icons.Outlined.Close, "Close search") }
                    })
            } else {
                OutlinedTextField(input, { input = it; error = null }, Modifier.fillMaxWidth(),
                    label = { Text(if (editing != null) "Edit entry" else "Type or paste entries") },
                    maxLines = 3, enabled = !busy, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    trailingIcon = {
                        TextButton({ applyInput(false) }, enabled = !busy && pending.isNotEmpty()) {
                            Text(if (editing != null) "Update" else "Add")
                        }
                    })
                if (editing != null) TextButton(onClick = { resetInput() }, enabled = !busy) { Text("Cancel edit") }
            }
            error?.let { RuleWarning(it) }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (search != null) "${filtered.size} of ${entries.size}" else if (entries.size == 1) "1 entry"
                    else "${entries.size} entries", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (search == null && entries.isNotEmpty()) IconButton(
                    onClick = { search = "" }, enabled = !busy && input.isEmpty() && editing == null,
                ) { Icon(Icons.Outlined.Search, "Search list") }
            }
        }
        SheetList(list) {
            if (search != null && filtered.isEmpty()) item { Caption("No matches") }
            items(filtered, key = { it }) { entry ->
                val editable = !busy && input.isEmpty() && editing == null
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = editable) {
                    search = null
                    editing = entry
                    input = entry
                    error = null
                }, verticalAlignment = Alignment.CenterVertically) {
                    Text(entry, Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (editable) Icon(Icons.Outlined.Edit, "Edit $entry", Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    IconButton(onClick = { entries = entries - entry; error = null }, enabled = !busy && editing == null) {
                        Icon(Icons.Outlined.Close, "Remove $entry")
                    }
                }
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { entries = emptyList(); search = null; resetInput() },
                enabled = entries.isNotEmpty() && !busy && search == null && input.isEmpty() && editing == null) {
                Text("Clear all")
            }
            Button(onClick = { applyInput(true) }, enabled = !busy && (editing == null || pending.isNotEmpty())) { Text("Done") }
        }
    }
}
