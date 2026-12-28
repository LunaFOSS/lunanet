package com.lunanet.app

import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.isActive

@Composable
internal fun SharedGroupPicker(
    app: NetApplication, profile: Doc, kind: SharedGroup, selected: String, choose: (String) -> Unit,
) {
    var open by rememberMenuState(false, profile.id)
    val summary = if (selected.isEmpty()) "None" else profile.sharedGroup(kind, selected)?.name ?: "Missing ${kind.noun}"
    Line(kind.title, summary, onClick = { open = true })
    if (open) SharedGroupList(app, profile, kind, { open = false }, selected) {
        open = false
        choose(it)
    }
}

@Composable
internal fun SharedGroupList(
    app: NetApplication, profile: Doc, kind: SharedGroup, close: () -> Unit,
    selected: String = "", choose: ((String) -> Unit)? = null,
) {
    var edit by rememberMenuState<Doc?>(null, profile.id)
    var search by remember(profile.id) { mutableStateOf("") }
    val cfg by app.settings.collectAsStateWithLifecycle()
    val all = remember(profile, kind) { profile.rows(kind.collection).sortedBy { it.name.lowercase() } }
    val apps = remember(all, kind) {
        if (kind == SharedGroup.APPS) all.flatMapTo(mutableSetOf()) { it.packages() } else emptySet()
    }
    val labels = rememberAppNames(apps)
    val groups = remember(all, search, labels, cfg) {
        val term = search.trim()
        if (term.isEmpty()) all else all.filter { group ->
            kind.matches(group, term, cfg) || kind == SharedGroup.APPS &&
                group.packages().any { labels[it]?.contains(term, true) == true }
        }
    }
    val title = when {
        choose == null -> kind.plural
        kind == SharedGroup.APPS -> "Choose an app group"
        else -> "Choose a ${kind.shortTitle}"
    }
    SheetFrame(title, close) {
        SheetList {
            item {
                MainButton("New ${kind.shortTitle}", icon = Icons.Outlined.Add) { edit = kind.newDraft() }
                if (all.isEmpty()) Caption(kind.hint)
                else if (all.size > 5 || search.isNotEmpty()) Field("Search ${kind.plural.lowercase()}", search) { search = it }
                if (choose != null) Line("None", onClick = { choose("") }) {
                    RadioButton(selected.isEmpty(), onClick = null)
                }
                if (search.isNotBlank() && groups.isEmpty()) Caption("No matches")
            }
            items(groups, key = { it.id }) { group ->
                val summary = if (kind == SharedGroup.APPS) {
                    val packages = group.packages()
                    if (packages.size > 2) "${packages.size} apps" else packages.joinToString { labels[it] ?: it }
                } else remember(group, cfg) { kind.summary(group, cfg) }
                Line(group.name, summary, onClick = { if (choose == null) edit = group else choose(group.id) },
                    leading = if (kind == SharedGroup.APPS) ({ AppIcon(group.packages().firstOrNull().orEmpty()) }) else null,
                    action = if (choose == null) null else ({
                        IconButton({ edit = group }) { Icon(Icons.Outlined.Edit, "Edit ${group.name}") }
                        RadioButton(group.id == selected, onClick = null)
                    }))
            }
        }
    }
    edit?.let { original ->
        val creating = !original.has("name")
        SharedGroupEditor(app, profile, kind, original, creating, close = { edit = null }) {
            edit = null
            if (creating) choose?.invoke(original.id)
        }
    }
}

internal fun Doc.groupViews(profile: Doc, id: String? = null): List<SavedActivityView> = activityViews().filter { view ->
    val ref = view.query.appGroup
    ref?.profileId == profile.id && (id == null || ref.groupId == id)
}

@Composable
private fun SharedGroupEditor(
    app: NetApplication, profile: Doc, kind: SharedGroup, original: Doc, creating: Boolean,
    close: () -> Unit, saved: () -> Unit,
) {
    var draft by remember(original) { mutableStateOf(original) }
    var remove by rememberMenuState(false)
    val editor = rememberCoroutineScope()
    val settings by app.settings.collectAsStateWithLifecycle()
    val used = remember(profile, original) { profile.sharedUses(kind, original.id) }
    val views = remember(settings, profile, original) {
        if (kind == SharedGroup.APPS && !creating) settings?.groupViews(profile, original.id).orEmpty() else emptyList()
    }
    val group = remember(draft) { kind.prepare(draft) }
    val issue = remember(group, profile) { profile.sharedProblem(kind, group) }
    val title = (if (creating) "New " else "Edit ") + kind.shortTitle
    Sheet(title, close) {
        Field(if (kind == SharedGroup.SCHEDULE) "Schedule name" else "Group name", draft.name) {
            draft = draft.change("name" to it)
        }
        SharedGroupFields(app, kind, draft) { draft = it }
        if (views.isNotEmpty()) GroupViewChanges(profile, original, group, views)
        if (used.isNotEmpty()) {
            val heading = if (used.any { it.has("limit") }) "Rules, budgets and firewall" else "Rules and firewall"
            Disclosure(heading, used.size.toString()) {
                CaptureList {
                    items(used) { row ->
                        when {
                            row.has("action") -> {
                                val action = if (row.text("action") == "block") "Block" else "Allow"
                                Line("$action · ${row.firewallApps(profile)}", row.firewallDestination(profile),
                                    description = row.firewallConditions(profile, settings))
                            }
                            row === profile.interactive -> Line("Unfamiliar traffic", "Profile default")
                            row.has("limit") -> Line(row.name, "Data budget")
                            else -> Line(row.name, row.ruleGroup, leading = { row.ruleIcon(profile)?.let { RuleIconImage(it) } })
                        }
                    }
                }
            }
        }
        if (issue != null && draft !== original) Caption(issue)
        val saveTitle = if (kind == SharedGroup.SCHEDULE) "Save schedule" else "Save group"
        SavePolicy(app, profile, saved, issue == null, saveTitle, previewRulesIn = settings.takeIf { used.isNotEmpty() }) {
            it.saveSharedGroup(kind, original.takeUnless { creating }, group)
        }
        if (!creating) {
            if (used.isEmpty() && views.isEmpty()) TextButton({ remove = true }) {
                Text("Delete ${kind.noun}", color = MaterialTheme.colorScheme.error)
            } else Caption("Remove references before deleting this ${kind.noun}.")
        }
    }
    if (remove) HistoryConfirm("Delete ${original.name}?", "Delete", { remove = false }) {
        remove = false
        app.save(onSaved = { if (editor.isActive) close() }) { cfg ->
            if (kind == SharedGroup.APPS && cfg.groupViews(profile, original.id).isNotEmpty())
                throw InvalidSettings("Remove this group from saved views first.")
            cfg.updateProfile(profile.id) { current ->
                if (current.sharedGroup(kind, original.id) !== original)
                    throw InvalidSettings("This ${kind.noun} changed. Reopen it to delete.")
                current.removeSharedGroup(kind, original.id)
            }
        }
    }
}
