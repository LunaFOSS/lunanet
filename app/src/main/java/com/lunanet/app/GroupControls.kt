package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp

internal sealed interface FolderAction {
    data object Create : FolderAction
    data object Move : FolderAction
    data class MoveOne(val item: Doc) : FolderAction
    data class AddTo(val folder: String) : FolderAction
}

@Composable
internal fun FolderMenu(
    moveLabel: String? = "Move connections", reorder: (() -> Unit)? = null, compact: Boolean = false,
    choose: (FolderAction) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) {
            if (!compact) {
                Icon(Icons.Outlined.FolderOpen, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text("Folders")
        }
        if (open) DialogBack { open = false }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem(text = { Text("New folder") }, leadingIcon = { Icon(Icons.Outlined.CreateNewFolder, null) },
                onClick = { open = false; choose(FolderAction.Create) })
            if (moveLabel != null) DropdownMenuItem(text = { Text(moveLabel) }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.DriveFileMove, null) },
                onClick = { open = false; choose(FolderAction.Move) })
            if (reorder != null) {
                HorizontalDivider()
                DropdownMenuItem(text = { Text("Reorder rules") }, leadingIcon = { Icon(Icons.Outlined.SwapVert, null) },
                    onClick = { open = false; reorder() })
            }
        }
    }
}

@Composable
internal fun FolderPicker(
    folders: List<String>, current: String?, close: () -> Unit,
    validate: (String, String) -> String?, choose: (String) -> Unit,
) {
    var create by remember { mutableStateOf(false) }
    if (create) {
        FolderNameDialog("", { create = false }, validate, choose)
        return
    }
    SheetFrame("Move to folder", close) {
        SheetList {
            item { Line("New folder", icon = Icons.Outlined.CreateNewFolder, onClick = { create = true }) }
            item {
                Line(if (current == "") "No folder" else "Remove from folder",
                    icon = Icons.Outlined.FolderOff, onClick = { choose("") }) {
                    RadioButton(selected = current == "", onClick = null)
                }
            }
            items(folders) { name ->
                Line(name, icon = Icons.Outlined.Folder, onClick = { choose(name) }) {
                    RadioButton(selected = current == name, onClick = null)
                }
            }
        }
    }
}

@Composable
internal fun FolderNameDialog(
    original: String, close: () -> Unit, validate: (String, String) -> String?, save: (String) -> Unit,
) {
    var input by remember { mutableStateOf(original) }
    val name = input.trim()
    val issue = if (name.isEmpty() || name == original) null else validate(original, name)
    Sheet(if (original.isEmpty()) "New folder" else "Rename folder", close) {
        Field("Folder name", input) { input = it }
        if (issue != null) RuleWarning(issue)
        MainButton(if (original.isEmpty()) "Create" else "Rename",
            enabled = name.isNotEmpty() && issue == null && name != original) { save(name) }
    }
}

@Composable
internal fun GroupCheckbox(checked: Boolean) {
    Checkbox(checked, onCheckedChange = null, modifier = Modifier.semantics { toggleableState = ToggleableState(checked) })
}

@Composable
internal fun GroupMoveBar(
    matches: Set<String>, term: String, selected: Set<String>, saving: Boolean,
    select: (Set<String>) -> Unit, label: String = "Move (${selected.size})",
    valid: Boolean = selected.isNotEmpty(), move: () -> Unit,
) {
    val all = matches.isNotEmpty() && selected.containsAll(matches)
    HorizontalDivider()
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(enabled = !saving && matches.isNotEmpty(), onClick = {
            select(if (all) selected - matches else selected + matches)
        }) {
            Text(when {
                all && term.isBlank() -> "Clear selection"
                all -> "Clear matches"
                term.isBlank() -> "Select all"
                else -> "Select matches"
            })
        }
        Button(onClick = move, enabled = valid && !saving) { Text(label) }
    }
}

// Rule folders are local to one profile. VPN folders can also change routing across profiles.
@Composable
internal fun FolderManager(
    app: NetApplication, cfg: Doc, action: FolderAction, close: () -> Unit, ruleProfile: Doc? = null,
    saved: (String) -> Unit,
) {
    val noun = if (ruleProfile == null) "connections" else "rules"
    val folders = remember(cfg, ruleProfile) { ruleProfile?.ruleFolderNames() ?: cfg.vpnGroupNames() }
    val validate = if (ruleProfile == null) cfg::vpnFolderNameError else ruleProfile::ruleFolderNameError
    fun Doc.folder() = if (ruleProfile == null) vpnGroup else ruleGroup
    val single = (action as? FolderAction.MoveOne)?.item
    val destination = (action as? FolderAction.AddTo)?.folder
    val creating = action == FolderAction.Create
    var input by remember { mutableStateOf("") }
    val name = input.trim()
    val issue = if (creating && name.isNotEmpty()) validate("", name) else null
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(setOfNotNull(single?.id)) }
    var move by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    fun save(folder: String) {
        if (saving) return
        val ids = selected
        saving = true
        app.save(onSaved = { saved(folder) }, onError = { error = it; saving = false }) { current ->
            if (ruleProfile != null) current.updateProfile(ruleProfile.id) { profile ->
                if (profile !== ruleProfile) throw InvalidSettings("Rules changed. Reopen folders to try again.")
                val next = if (creating) profile.createRuleFolder(folder) else profile
                if (ids.isEmpty()) next else next.groupRules(ids, folder)
            } else {
                if (current.connections != cfg.connections || current.profiles != cfg.profiles ||
                    current.vpnGroupNames() != folders)
                    throw InvalidSettings("VPNs or rules changed. Reopen folders to try again.")
                val next = if (creating) current.createVpnFolder(folder) else current
                if (ids.isEmpty()) next else next.moveToVpnGroup(ids, folder)
            }
        }
    }
    fun moveTo(folder: String) {
        if (single != null && folder == single.folder()) {
            close()
        } else if (ruleProfile != null || cfg.affectedVpnGroups(selected, folder).isEmpty()) {
            save(folder)
        } else confirm = folder
    }
    if (single == null) {
        val title = when {
            creating -> "New folder"
            destination != null -> "Add to $destination"
            else -> "Move $noun"
        }
        val candidates = remember(cfg, ruleProfile, destination) {
            val entries = ruleProfile?.rows("rules") ?: cfg.connections.sortedBy { it.name }
            entries.withIndex().filter { it.value.folder() != destination }
        }
        val term = query.trim()
        val matches = if (ruleProfile != null) matchingRules(cfg, ruleProfile, candidates, term)
            else remember(candidates, term) {
                val terms = term.vpnSearchTerms()
                candidates.filter { it.value.matchesVpnQuery(terms) }
            }
        val validName = name.isNotEmpty() && issue == null
        if (candidates.isEmpty() && creating) {
            Sheet(title, close) {
                Field("Folder name", input) { input = it; error = "" }
                if (issue != null) RuleWarning(issue)
                if (error.isNotBlank()) RuleWarning(error)
                MainButton("Create folder", validName && !saving) { moveTo(name) }
            }
            return
        }
        SheetFrame(title, close) {
            val search: @Composable () -> Unit = {
                if (candidates.size > 6 || action == FolderAction.Move)
                    SearchField(if (ruleProfile == null) "Search by name, provider or folder" else "Search rules", query) { query = it }
                if (matches.isEmpty() && term.isNotEmpty()) Caption("No matches")
                if (error.isNotBlank()) RuleWarning(error)
            }
            if (!creating) Column(Modifier.padding(horizontal = 18.dp)) { search() }
            // Let the name and search fields scroll out of the way when the keyboard opens.
            SheetList {
                if (creating) item("folder-input") {
                    Field("Folder name", input) { input = it; error = "" }
                    if (issue != null) RuleWarning(issue)
                    Section("Add $noun (optional)")
                    search()
                }
                items(matches, key = { "item:" + it.value.id }) { (index, item) ->
                    val checked = item.id in selected
                    val toggle = {
                        error = ""
                        selected = if (checked) selected - item.id else selected + item.id
                    }
                    if (ruleProfile == null) Line(item.name, item.infoLine(), onClick = toggle) { GroupCheckbox(checked) }
                    else RuleLine(cfg, ruleProfile, item, index + 1, toggle, compact = true) { GroupCheckbox(checked) }
                    HorizontalDivider()
                }
            }
            val ids = remember(matches) { matches.map { it.value.id }.toSet() }
            val label = when {
                creating -> "Create folder"
                destination != null -> "Add (${selected.size})"
                else -> "Move (${selected.size})"
            }
            GroupMoveBar(ids, term, selected, saving, select = { selected = it; error = "" }, label = label,
                valid = if (creating) validName else selected.isNotEmpty()) {
                when {
                    creating -> moveTo(name)
                    destination != null -> moveTo(destination)
                    else -> move = true
                }
            }
        }
    }
    if (move || single != null) {
        FolderPicker(folders, single?.folder(), { if (single == null) move = false else close() }, validate) {
            move = false
            moveTo(it)
        }
    }
    if (single != null && error.isNotBlank()) {
        DialogBack { error = "" }
        AlertDialog(onDismissRequest = { error = "" },
            properties = androidx.compose.ui.window.DialogProperties(securePolicy = LocalScreenshotPolicy.current),
            title = { Text("Couldn’t move ${single.name.ifBlank { "rule" }}") }, text = { Text(error) },
            confirmButton = { TextButton(onClick = { error = "" }) { Text("OK") } })
    }
    confirm?.let { folder ->
        val affected = cfg.affectedVpnGroups(selected, folder)
        DecisionDialog("Change VPN routes?", "Moving these VPNs changes which servers can carry traffic for ${affected.joinToString()}.",
            "Move", { confirm = null }) { confirm = null; save(folder) }
    }
}
