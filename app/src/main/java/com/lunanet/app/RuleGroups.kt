package com.lunanet.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun RuleGroupField(profile: Doc, value: String, choose: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) {
        Icon(Icons.Outlined.FolderOpen, null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(if (value.isBlank()) "Add to folder" else value, Modifier.weight(1f, fill = false),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Outlined.ExpandMore, "Rule folder")
    }
    if (open) {
        val folders = remember(profile, value) { (profile.ruleFolderNames() + value).distinct().filter(String::isNotEmpty) }
        FolderPicker(folders, value, { open = false }, profile::ruleFolderNameError) {
            open = false
            choose(it)
        }
    }
}

@Composable
private fun RuleToolbar(
    cfg: Doc, profile: Doc, rules: List<Doc>, groups: List<String>, matches: Int, view: RuleView,
    add: () -> Unit, folder: (FolderAction) -> Unit, order: () -> Unit,
    search: () -> Unit, change: (RuleQuery) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val landscape = landscapeWindow()
        val count = rules.size
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val tools = count > 1 || view.searching || view.filtering || view.query.active
        val compact = tools && maxWidth < 248.dp + 140.dp * scale
        val narrow = compact && maxWidth < 198.dp + 130.dp * scale
        val buttonWidth = 150.dp * scale
        val actionsWidth = 36.dp + buttonWidth + 54.dp + 60.dp * scale + (if (tools) 144.dp else 0.dp)
        val bounded = landscape && maxWidth >= actionsWidth
        val inlineSearch = bounded && view.searching && maxWidth >= actionsWidth + 12.dp + 180.dp * scale
        val addIcon = if (!tools || narrow || maxWidth >= 270.dp + 140.dp * scale) Icons.Outlined.Add else null
        val find: @Composable () -> Unit = {
            CompactAction(if (view.searching) "Close search" else "Search rules",
                if (view.searching) Icons.Outlined.Close else Icons.Outlined.Search, onClick = search)
            CompactAction(if (view.filtering) "Close filters" else "Filter rules", Icons.Outlined.Tune,
                active = view.query.filtered, toggled = view.filtering) { view.filtering = !view.filtering }
        }
        // Keep results reachable even with the keyboard open or a large interface size.
        val toolbar = if (landscape) {
            val scroll = rememberScrollState()
            LaunchedEffect(view.filtering) {
                scroll.scrollTo(if (view.filtering) scroll.maxValue else 0)
            }
            Modifier.heightIn(max = maxHeight * .65f).scrollbar(scroll).verticalScroll(scroll)
        } else Modifier
        Column(toolbar) {
            val inset = if (compact && !narrow) 6.dp else 18.dp
            Column(Modifier.padding(horizontal = inset, vertical = if (landscape) 6.dp else 10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val width = if (bounded) Modifier.width(buttonWidth) else Modifier.weight(1f)
                    Box(width) { MainButton("Add rule", icon = addIcon, onClick = add) }
                    if (inlineSearch) Box(Modifier.weight(1f).padding(start = 12.dp)) {
                        RuleSearch(view.query, change)
                    } else if (bounded) Spacer(Modifier.weight(1f))
                    if (tools && !narrow) find()
                    if (!narrow && count > 1) CompactAction("Reorder rules", Icons.Outlined.SwapVert, onClick = order)
                    FolderMenu(if (count > 0) "Move rules" else null, compact = compact, choose = folder)
                }
                if (narrow) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    find()
                    if (count > 1) CompactAction("Reorder rules", Icons.Outlined.SwapVert, onClick = order)
                }
            }
            RuleFilters(cfg, profile, rules, groups, matches, view, inlineSearch, change)
        }
    }
}

@Composable
internal fun RulesPage(
    app: NetApplication, cfg: Doc, profile: Doc, rules: List<Doc>, view: RuleView,
    savedRuleId: String?, onRevealed: () -> Unit,
    edit: (Doc) -> Unit, add: (String) -> Unit,
) {
    var expanded by view.expandedFolders
    var ordering by rememberMenuState(false)
    var setting by remember(rules) { mutableStateOf<Int?>(null) }
    var folderAction by remember { mutableStateOf<FolderAction?>(null) }
    var rename by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf("") }
    var removingRule by rememberMenuState<Doc?>(null, profile.id)
    val groups = remember(profile) { profile.ruleFolderNames() }
    val live = app.liveProfile(cfg, profile)
    val controls = app.automationControls(profile)
    val indexed = remember(live) { live.rows("rules").withIndex().toList() }
    val folders = remember(indexed, groups) {
        // No active rule may drop out of the list if its folder is missing.
        val names = groups.toSet()
        indexed.groupBy { it.value.ruleGroup.takeIf(names::contains).orEmpty() }
    }
    val list = rememberLazyListState()
    val results = rememberLazyListState()
    val query = view.query
    val matches = filteredRules(cfg, live, indexed, query)
    fun filter(next: RuleQuery) {
        view.query = next
        results.requestScrollToItem(0)
    }
    fun toggleSearch() {
        if (view.searching) filter(query.copy(search = ""))
        view.searching = !view.searching
    }
    BackHandler(view.searching || view.filtering || query.active) {
        when {
            view.filtering -> view.filtering = false
            view.searching -> toggleSearch()
            else -> filter(RuleQuery())
        }
    }
    var reveal by remember { mutableStateOf<String?>(null) }
    fun openFolder(name: String) {
        expanded += name
        reveal = name
    }
    // A rule can be saved into a closed folder or moved from a search result.
    LaunchedEffect(savedRuleId, reveal, groups) {
        val saved = savedRuleId?.let { id -> rules.find { it.id == id } }
        val name = saved?.ruleGroup ?: reveal ?: return@LaunchedEffect
        view.clear()
        val preceding = groups.takeWhile { it != name }
        val header = preceding.size + preceding.sumOf { if (it in expanded) folders[it].orEmpty().size else 0 }
        if (groups.isNotEmpty()) expanded += name
        val offset = if (saved == null) 0 else folders[name].orEmpty().indexOfFirst { it.value.id == saved.id }
        val key = if (saved == null) "group/$name" else "rule/${saved.id}"
        val layout = list.layoutInfo
        if (layout.visibleItemsInfo.none { it.key == key && it.offset >= layout.viewportStartOffset &&
                it.offset + it.size <= layout.viewportEndOffset }) {
            val target = if (groups.isEmpty()) offset else if (offset == 0) header else header + 1 + offset
            list.requestScrollToItem(target)
        }
        reveal = null
        if (saved != null) onRevealed()
    }
    fun update(saved: (() -> Unit)? = null, change: (Doc) -> Doc) {
        app.save(onSaved = saved) { it.updateProfile(profile.id, change) }
    }
    val showRule: @Composable (IndexedValue<Doc>) -> Unit = { (index, rule) ->
        Panel {
            val priority = if (rules.size == 1) 0 else index + 1
            val toggle: (Boolean) -> Unit = { enabled ->
                update { it.withPolicyEnabled("rules", rule.id, enabled) }
            }
            BoxWithConstraints {
                val narrow = maxWidth < (if (rule.ruleIcon(profile) == null) 226.dp else 266.dp) * LocalDensity.current.fontScale
                val control = controls["rule/${rule.id}"]
                RuleLine(cfg, live, rule, priority, { edit(rules[index]) }, showFolder = query.active, automation = control) {
                    val actions: @Composable () -> Unit = {
                        Switch(rule.optBoolean("enabled"), toggle, enabled = control == null)
                        RuleMenu(rule.name.ifBlank { "rule ${index + 1}" }, edit = { edit(rules[index]) },
                            duplicate = { edit(rules[index].duplicateRule()) },
                            delete = { removingRule = rules[index] },
                            move = { folderAction = FolderAction.MoveOne(rules[index]) },
                            priority = if (rules.size > 1) ({ setting = index }) else null)
                    }
                    if (narrow) Column(horizontalAlignment = Alignment.CenterHorizontally) { actions() }
                    else Row(verticalAlignment = Alignment.CenterVertically) { actions() }
                }
            }
        }
    }
    Column(Modifier.widthIn(max = pageWidth()).fillMaxSize()) {
        RuleToolbar(cfg, profile, rules, groups, matches.size, view, add = { add("") }, folder = { folderAction = it },
            order = { ordering = true }, search = ::toggleSearch, change = ::filter)
        ScrollList(Modifier.fillMaxWidth().weight(1f), state = if (query.active) results else list,
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (query.active) {
                if (matches.isEmpty()) item { Caption("No matches") }
                items(matches, key = { "rule/${it.value.id}" }) { showRule(it) }
            } else if (groups.isEmpty()) {
                if (rules.isEmpty()) item {
                    Text("No rules yet", style = MaterialTheme.typography.titleMedium)
                    Caption("Block a website or choose how an app connects.")
                }
                items(indexed, key = { "rule/${it.value.id}" }) { showRule(it) }
            } else for (name in groups + "") {
                val entries = folders[name].orEmpty()
                if (name.isEmpty() && entries.isEmpty()) continue
                val open = name in expanded
                item("group/$name") {
                    RuleFolder(name, entries, open, toggle = {
                        expanded = if (open) expanded - name else expanded + name
                    }, add = { add(name) },
                        move = if (entries.size == rules.size) null else ({ folderAction = FolderAction.AddTo(name) }),
                        rename = { rename = name }, remove = { removing = name })
                }
                if (open) items(entries, key = { "rule/${it.value.id}" }) {
                    Box(Modifier.padding(start = 14.dp)) { showRule(it) }
                }
            }
        }
    }
    folderAction?.let { action ->
        FolderManager(app, cfg, action, { folderAction = null }, profile) { name ->
            folderAction = null
            if (action == FolderAction.Create && groups.isEmpty()) expanded += ""
            if (action != FolderAction.Move) openFolder(name)
        }
    }
    if (rename.isNotEmpty()) FolderNameDialog(rename, { rename = "" }, profile::ruleFolderNameError) { name ->
        val from = rename
        rename = ""
        update(saved = { expanded -= from; openFolder(name) }) { it.renameRuleFolder(from, name) }
    }
    if (removing.isNotEmpty()) {
        val name = removing
        val empty = folders[name].isNullOrEmpty()
        DecisionDialog("Delete folder “$name”?", if (empty) "This folder is empty." else
            "Its rules will move out of the folder and keep their priorities.",
            "Delete folder", { removing = "" }) {
            removing = ""
            update(saved = {
                expanded -= name
                if (!empty) openFolder("")
            }) { it.removeRuleFolder(name) }
        }
    }
    removingRule?.let { rule ->
        RemoveRuleDialog(app, cfg, profile, rule, dismiss = { removingRule = null })
    }
    setting?.let { from ->
        SetPriority(app, cfg, profile, rules, from, { setting = null })
    }
    if (ordering) RulePriority(app, cfg, profile, rules) { ordering = false }
}

@Composable
private fun RuleMenu(
    label: String, edit: () -> Unit, duplicate: () -> Unit, move: () -> Unit, priority: (() -> Unit)?, delete: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        CompactAction("Options for $label", Icons.Outlined.MoreVert) { open = true }
        if (open) DialogBack { open = false }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem(text = { Text("Edit rule") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                onClick = { open = false; edit() })
            DropdownMenuItem(text = { Text("Duplicate rule") }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                onClick = { open = false; duplicate() })
            DropdownMenuItem(text = { Text("Move to folder") },
                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.DriveFileMove, null) },
                onClick = { open = false; move() })
            if (priority != null) DropdownMenuItem(text = { Text("Set priority") },
                leadingIcon = { Icon(Icons.Outlined.SwapVert, null) },
                onClick = { open = false; priority() })
            DropdownMenuItem(text = { Text("Delete rule") }, leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null) },
                onClick = { open = false; delete() })
        }
    }
}

@Composable
private fun RuleFolder(
    name: String, entries: List<IndexedValue<Doc>>, open: Boolean, toggle: () -> Unit,
    add: () -> Unit, move: (() -> Unit)?, rename: () -> Unit, remove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.large, color = if (open) colors.primaryContainer else colors.surfaceContainerLow) {
        Column {
            Row(Modifier.fillMaxWidth().semantics {
                heading()
                stateDescription = if (open) "Expanded" else "Collapsed"
            }.clickable(role = Role.Button, onClick = toggle).padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (name.isNotEmpty()) {
                    Icon(if (open) Icons.Outlined.FolderOpen else Icons.Outlined.Folder, null,
                        Modifier.size(22.dp), tint = colors.primary)
                    Spacer(Modifier.width(10.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(name.ifEmpty { "Ungrouped" }, style = MaterialTheme.typography.titleSmall)
                    val summary = if (entries.size == 1) "1 rule" else "${entries.size} rules"
                    val enabled = entries.count { it.value.optBoolean("enabled") }
                    Caption(if (entries.isEmpty()) "Empty" else "$summary · $enabled enabled")
                }
                Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = colors.primary)
            }
            if (open && name.isNotEmpty()) FlowRow(Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = add) {
                    Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("New rule")
                }
                if (move != null) TextButton(onClick = move) { Text("Move rules here") }
                Row {
                    CompactAction("Rename folder $name", Icons.Outlined.Edit, onClick = rename)
                    CompactAction("Delete folder $name", Icons.Outlined.DeleteOutline, onClick = remove)
                }
            }
        }
    }
}

@Composable
internal fun RuleLine(
    cfg: Doc, profile: Doc, rule: Doc, priority: Int, click: (() -> Unit)?, compact: Boolean = false,
    showFolder: Boolean = compact, automation: String? = null, action: (@Composable () -> Unit)? = null,
) {
    val labels = rule.appLabels()
    val icon = rule.ruleIcon(profile)
    val generated = rule.optBoolean("generatedName") || rule.name.isBlank()
    val summary = rule.ruleName(cfg, labels, profile)
    val detail = buildList {
        if (automation != null) add("Automation · $automation")
        if (showFolder && rule.ruleGroup.isNotEmpty()) add(rule.ruleGroup)
        if (!generated && rule.name != summary) add(summary)
        if (rule.text("route").directRoute && profile.optBoolean("noDirect")) add("Blocked by profile")
        val backup = rule.text("fallback")
        if (backup.isNotBlank()) {
            val route = when {
                backup == "default" -> if (cfg.deviceTargets(rule).isNotEmpty()) DEVICE_ROUTES
                    else joinFields("Default connection", cfg.defaultBackupDescription(profile))
                backup == TAIL_BACKUP -> TAIL_BACKUP_LABEL
                backup.directRoute && profile.optBoolean("noDirect") -> "Blocked by profile"
                cfg.connection(backup)?.isTail == true -> "Tailscale · ${cfg.routeName(backup)}"
                else -> cfg.accessChoices()[backup] ?: "Unavailable"
            }
            add("Backup · $route")
        }
        if (!compact || rule.localAnswer) {
            if (!rule.localAnswer && ruleTargetFields.any { rule.text(it).isNotBlank() })
                rule.ruleConditions(profile, cfg).takeIf(String::isNotBlank)?.let(::add)
            rule.dnsSummary(cfg).takeIf(String::isNotBlank)?.let(::add)
        }
        rule.bandwidthSummary(cfg).takeIf(String::isNotBlank)?.let(::add)
        rule.selectionOverride?.let { add("Server selection · ${it.summary}") }
        rule.ruleStopSummary().takeIf(String::isNotBlank)?.let { add(it) }
        if (rule.optLong("expires") in 1..System.currentTimeMillis()) add("Expired")
    }.joinToString(" · ")
    val prefix = if (priority > 0) "$priority. " else ""
    Line(prefix + if (generated) summary else rule.name, detail, onClick = click,
        leading = if (icon == null) null else ({ RuleIconImage(icon) }),
        description = if (compact) "" else rule.text("description"), action = action)
}
