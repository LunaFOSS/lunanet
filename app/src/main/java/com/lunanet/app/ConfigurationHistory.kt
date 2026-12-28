package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SnapshotActions(val app: NetApplication) {
    var progress by mutableStateOf("")
    var failure by mutableStateOf("")
    var result by mutableStateOf("")

    fun begin(label: String): Boolean {
        if (progress.isNotEmpty()) return false
        progress = label
        result = ""
        return true
    }

    fun failed(message: String) {
        progress = ""
        failure = message
    }

    fun run(label: String, done: () -> Unit = {}, action: SnapshotStore.() -> Unit) {
        if (!begin(label)) return
        app.work(::failed, "Couldn’t update configuration history. Check available storage.") {
            app.snapshots.action()
            withContext(Dispatchers.Main) {
                progress = ""
                done()
            }
        }
    }

    @Composable
    fun Feedback() {
        if (progress.isEmpty() && failure.isEmpty()) return
        val dismiss = { failure = "" }
        DialogBack(dismiss)
        AlertDialog(onDismissRequest = dismiss, properties = DialogProperties(securePolicy = LocalScreenshotPolicy.current),
            text = {
                if (failure.isNotEmpty()) Text(failure)
                else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(progress)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = { if (failure.isNotEmpty()) TextButton(onClick = dismiss) { Text("OK") } })
    }
}

private val snapshotTime = DateTimeFormatter.ofPattern("MMM d, yyyy · HH:mm:ss")
internal fun SnapshotRef.savedTime(): String = snapshotTime.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))

private fun snapshotCount(count: Int) = if (count == 1) "1 snapshot" else "$count snapshots"

internal fun SnapshotRef.summary(): String = joinFields(
    if (profiles == 1) "1 profile" else "$profiles profiles",
    if (rules == 1) "1 rule" else "$rules rules",
    if (connections == 1) "1 VPN" else "$connections VPNs",
)

private fun SnapshotIndex.status() = if (!automatic) "Off" else "Keep the latest $keep"

@Composable
internal fun ConfigurationHistory(app: NetApplication, cfg: Doc, close: () -> Unit) {
    val actions = retain { SnapshotActions(app) }
    val index by app.snapshots.state.collectAsStateWithLifecycle()
    var problem by remember { mutableStateOf(false) }
    fun open() {
        problem = false
        app.work(onError = { problem = true }) { app.snapshots.load() }
    }
    LaunchedEffect(Unit) { open() }
    SheetFrame("Configuration history", close, titleAction = {
        HelpButton("About snapshots") {
            Text("Snapshots keep network profiles, rules, groups, data budgets, filter lists, DNS and VPN settings encrypted on this device, including WireGuard keys. Usage totals stay outside snapshots.")
            Spacer(Modifier.height(10.dp))
            Text("Tailscale sign-ins, activity, permissions and app lock stay separate. Use Export and import for a backup you can move to another device.")
        }
    }) {
        val data = index
        when {
            data != null -> SnapshotLibrary(actions, cfg, data)
            problem -> Page {
                RuleWarning("Couldn’t open configuration history. Try unlocking your phone and opening it again.")
                MainButton("Retry", onClick = ::open)
            }
            else -> DelayedProgress()
        }
    }
    actions.Feedback()
}

@Composable
private fun ColumnScope.SnapshotLibrary(actions: SnapshotActions, cfg: Doc, index: SnapshotIndex) {
    var creating by rememberMenuState(false)
    var preferences by rememberMenuState(false)
    var manage by rememberMenuState(false)
    var deleting by rememberMenuState<SnapshotRef?>(null)
    var selected by rememberMenuState<String?>(null)
    var search by retain { mutableStateOf("") }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val matches = remember(index, search) {
        val term = search.trim()
        index.entries.filter { it.name.contains(term, true) || it.note.contains(term, true) }
    }
    val total = remember(index) { index.entries.sumOf { it.bytes } }
    fun resetList() {
        search = ""
        scope.launch { list.scrollToItem(0) }
    }
    SheetList(list) {
        item {
            Panel {
                Line("Save snapshot", "Keep a named copy of your setup", Icons.Outlined.Add, { creating = true })
                HorizontalDivider()
                Line("Automatic snapshots", index.status(), Icons.Outlined.Schedule, { preferences = true })
            }
            if (actions.result.isNotEmpty()) Text(actions.result, Modifier.padding(vertical = 10.dp),
                color = MaterialTheme.colorScheme.primary)
            if (index.entries.isEmpty()) {
                Spacer(Modifier.height(16.dp))
                Caption("Save a snapshot before trying new rules or VPNs. You can compare versions and undo changes later.")
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(joinFields(snapshotCount(index.entries.size), trafficBytes(total)), Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = { manage = true }) { Text("Manage storage") }
                }
                if (index.entries.size > 6 || search.isNotEmpty()) SearchField("Search snapshots", search) { search = it }
                if (matches.isEmpty()) Caption("No matching snapshots.")
            }
        }
        items(matches, key = { it.id }) { ref ->
            Column {
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        Line(if (ref.kind == SnapshotKind.UNDO) "Undo last restore" else ref.name,
                            joinFields(ref.savedTime(), trafficBytes(ref.bytes)),
                            when (ref.kind) {
                                SnapshotKind.NAMED -> Icons.Outlined.BookmarkBorder
                                SnapshotKind.AUTOMATIC -> Icons.Outlined.Schedule
                                SnapshotKind.UNDO -> Icons.Outlined.Restore
                            }, onClick = { selected = ref.id }, description = ref.note.ifBlank { ref.summary() })
                    }
                    CompactAction("Delete snapshot " + ref.name, Icons.Outlined.DeleteOutline) { deleting = ref }
                }
            }
        }
    }
    if (creating) SnapshotEditor(actions, null, { creating = false }) {
        actions.result = "Snapshot saved"
        creating = false
        resetList()
    }
    if (preferences) AutomaticSnapshots(actions, index) { preferences = false }
    if (manage) SnapshotStorage(actions, index) { manage = false }
    deleting?.let { ref ->
        DecisionDialog("Delete “" + ref.name + "”?", "This removes the saved copy. Your current settings won’t change.",
            "Delete", { deleting = null }) {
            deleting = null
            actions.run("Deleting snapshot…") { delete(setOf(ref)) }
        }
    }
    val target = index.entries.find { it.id == selected }
    if (target != null) SnapshotComparison(actions, index, cfg, target, close = { selected = null }) {
        selected = null
        actions.result = "Settings restored. Tap Undo last restore to review the previous setup."
        resetList()
    } else if (selected != null && actions.progress.isEmpty()) LaunchedEffect(selected) { selected = null }
}

@Composable
internal fun SnapshotEditor(actions: SnapshotActions, ref: SnapshotRef?, close: () -> Unit, saved: () -> Unit) {
    val edit = ref?.kind == SnapshotKind.NAMED
    val action = when {
        ref == null -> "Save snapshot"
        edit -> "Edit snapshot"
        else -> "Keep as named snapshot"
    }
    Sheet(action, close) {
        var name by retain { mutableStateOf(ref?.name.orEmpty()) }
        var note by retain { mutableStateOf(ref?.note.orEmpty()) }
        Field("Snapshot name", name) { name = it }
        Field("Description (optional)", note, lines = 5) { note = it }
        val problem = when {
            name.trim().length > 80 -> "Use up to 80 characters for the name."
            note.length > 2000 -> "Use up to 2,000 characters for the description."
            else -> null
        }
        if (problem != null) RuleWarning(problem)
        if (ref == null) Caption("Includes profiles, rules, DNS and VPN settings, including WireGuard keys. Encrypted on this device.")
        else if (!edit) Caption("Named snapshots stay saved until you delete them.")
        MainButton(if (ref == null) "Save" else "Save changes", enabled = name.isNotBlank() && problem == null) {
            val title = name
            val description = note
            actions.run("Saving snapshot…", saved) {
                actions.app.saveSnapshot(ref, title, description)
            }
        }
    }
}

@Composable
private fun AutomaticSnapshots(actions: SnapshotActions, index: SnapshotIndex, close: () -> Unit) {
    var enabled by retain { mutableStateOf(index.automatic) }
    var limit by retain { mutableStateOf(index.keep.toString()) }
    var custom by rememberMenuState(false)
    var confirming by rememberMenuState(false)
    val choices = listOf(1, 3, 5, 10, 25, 50, 100)
    val keep = limit.toInt()
    val removed = index.entries.count { it.kind == SnapshotKind.AUTOMATIC } - keep
    fun apply() {
        val save = enabled
        actions.run("Updating automatic snapshots…", close) { configure(save, keep) }
    }
    Sheet("Automatic snapshots", close) {
        Panel {
            Toggle("Save before changes", "Keep a copy before editing profiles, rules, DNS or VPNs.", enabled) { enabled = it }
            if (enabled) {
                HorizontalDivider()
                Pick("Keep latest", limit, (choices + keep).distinct().sorted().associate { it.toString() to snapshotCount(it) } +
                    ("custom" to "Custom"), searchable = false) {
                    if (it == "custom") custom = true else limit = it
                }
            }
        }
        Caption(if (enabled) "Encrypted copies include WireGuard keys, even after a VPN is removed. This limit only applies to automatic snapshots."
            else "Turning this off keeps existing snapshots. Restoring settings still saves one undo copy.")
        MainButton("Apply") { if (enabled && removed > 0) confirming = true else apply() }
    }
    if (custom) Sheet("Custom limit", { custom = false }) {
        var count by remember { mutableStateOf(limit) }
        Field("Snapshots to keep", count) { count = it.filter(Char::isDigit).take(3) }
        val n = count.toIntOrNull()
        Caption("Choose a number from 1 to 100.")
        MainButton("Use limit", enabled = n != null && n in 1..100) { limit = n.toString(); custom = false }
    }
    if (confirming) DecisionDialog("Reduce snapshot history?", "This deletes the oldest " + snapshotCount(removed) +
        " from automatic history. Named snapshots and the undo copy stay saved.", "Delete and apply", { confirming = false }) {
        confirming = false
        apply()
    }
}

@Composable
private fun SnapshotStorage(actions: SnapshotActions, index: SnapshotIndex, close: () -> Unit) {
    var pending by rememberMenuState<List<SnapshotRef>?>(null)
    val automatic = index.entries.filter { it.kind == SnapshotKind.AUTOMATIC }
    fun summary(refs: List<SnapshotRef>) = joinFields(snapshotCount(refs.size), trafficBytes(refs.sumOf { it.bytes }))
    Sheet("Manage storage", close) {
        Line("Named snapshots", summary(index.entries.filter { it.kind == SnapshotKind.NAMED }))
        Line("Automatic snapshots", summary(automatic))
        Line("Undo", summary(index.entries.filter { it.kind == SnapshotKind.UNDO }))
        HorizontalDivider()
        if (automatic.isNotEmpty()) TextButton(onClick = { pending = automatic }) { Text("Delete automatic snapshots") }
        TextButton(onClick = { pending = index.entries }) {
            Text("Delete all snapshots", color = MaterialTheme.colorScheme.error)
        }
        Caption("Deleting snapshots leaves your current network settings and automatic saving preference unchanged.")
    }
    pending?.let { refs ->
        DecisionDialog("Delete " + snapshotCount(refs.size) + "?",
            if (refs.size == index.entries.size) "This removes all saved versions, including any undo copy."
            else "This removes only automatic copies. Named snapshots and the undo copy stay saved.",
            "Delete", { pending = null }) {
            pending = null
            actions.run("Deleting snapshots…", close) { delete(refs.toSet()) }
        }
    }
}
