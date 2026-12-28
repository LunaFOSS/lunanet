package com.lunanet.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.AltRoute
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

internal enum class RuleSection(val label: String) {
    USER("Your rules"), FIREWALL("Firewall"), LISTS("Lists & groups"), REVIEW("Review")
}

// Back visits the previous section before leaving Rules.
private fun List<RuleSection>.visit(tab: RuleSection): List<RuleSection> {
    val prior = indexOf(tab)
    return if (prior < 0) this + tab else take(prior + 1)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Policies(app: NetApplication, cfg: Doc, p: Doc, view: RuleView) {
    var path by rememberSaveable { mutableStateOf(listOf(RuleSection.USER)) }
    val request = view.request
    val section = request?.section ?: path.last()
    val positions = rememberSaveableStateHolder()
    var editing by rememberMenuState<Doc?>(null, p.id)
    var newRuleGroup by rememberMenuState<String?>(null, p.id, initial = if (request?.addRule == true) "" else null)
    var importingHosts by rememberMenuState(false, p.id)
    var savedRuleId by remember(p.id) { mutableStateOf<String?>(null) }
    val rules = remember(p) { p.rows("rules") }
    // Apply search shortcuts on the first frame without briefly showing the old tab.
    if (request != null) SideEffect {
        path = path.visit(request.section)
        if (request.addRule) newRuleGroup = ""
        view.request = null
    }
    BackHandler(path.size > 1) { path = path.dropLast(1) }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        SecondaryTabRow(selectedTabIndex = section.ordinal, modifier = Modifier.widthIn(max = pageWidth())) {
            for (tab in RuleSection.entries) {
                Tab(selected = section == tab, onClick = { path = path.visit(tab) },
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(tab.label, Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                }
            }
        }
        Box(Modifier.widthIn(max = pageWidth()).padding(horizontal = 16.dp)) { AutomationSummary(app, cfg, p) }
        positions.SaveableStateProvider("${p.id}/${section.name}") {
            when (section) {
                RuleSection.USER -> RulesPage(app, cfg, p, rules, view, savedRuleId, { savedRuleId = null },
                    edit = { editing = it }, add = { newRuleGroup = it })
                RuleSection.LISTS -> key(p.id) { ListsAndGroups(app, cfg, p) }
                RuleSection.FIREWALL -> key(p.id) { FirewallPage(app, cfg, p) }
                RuleSection.REVIEW -> RuleReview(cfg, p, rules) { editing = it }
            }
        }
    }
    val rule = editing
    val group = newRuleGroup
    if (rule == null && group == null) return
    val close: () -> Unit = {
        when {
            importingHosts -> importingHosts = false
            editing != null -> editing = null
            else -> newRuleGroup = null
        }
    }
    val recipe = remember(group, p.id) { SheetVisit() }
    // Keep the Android window while switching pages. Each form starts at the
    // top, and Back restores the picker at the chosen rule type.
    SheetWindow(close) {
        if (importingHosts && group != null) {
            HostsImportPage(app, cfg, p, group, onSaved = { id ->
                savedRuleId = id
                importingHosts = false
                newRuleGroup = null
            }, close = close)
        } else if (rule != null) {
            RuleEditorPage(app, cfg, p, rule, onSaved = { folder ->
                if (group != null || rule.optBoolean("duplicate") || rule.ruleGroup != folder) savedRuleId = rule.id
                editing = null
                newRuleGroup = null
            }, close = close)
        } else if (group != null) RulePage("Add rule", close, recipe) {
            fun begin(task: String, route: String? = "block") {
                editing = newRule().withRuleGroup(group).change("task" to task, "route" to route)
            }
            PageColumns(first = {
                Section("Connections")
                Panel {
                    Line("Choose a connection", "Use a VPN, Tailscale or regular internet",
                        Icons.AutoMirrored.Outlined.AltRoute, { begin("targets", null) })
                    Line("Bandwidth and priority", "Limit transfer speeds or favor selected traffic",
                        Icons.Outlined.Speed, { begin("bandwidth", "") })
                    Line("Custom rule", "Combine apps, destinations and conditions", Icons.Outlined.Tune, { begin("") })
                }
                Section("Blocking")
                Panel {
                    Line("Block an app", icon = Icons.Outlined.Block, onClick = { begin("app") })
                    Line("Block a website", icon = Icons.Outlined.Language, onClick = { begin("site") })
                    Line("Block IP addresses", "Single addresses, ranges or subnets", Icons.Outlined.Lan, { begin("ip") })
                    Line("Block a category or company", "Ads, analytics and other services", Icons.Outlined.Category, { begin("category") })
                    Line("Block by country", "Based on the destination IP", Icons.Outlined.Public, { begin("country") })
                }
            }, second = {
                Section("DNS")
                Panel {
                    Line("Change DNS only", "Choose where website names are looked up",
                        Icons.Outlined.Dns, { begin("", "") })
                    Line(LOCAL_ANSWER_LABEL, "Set the IP address for a hostname",
                        Icons.Outlined.Router, {
                            editing = newRule().withRuleGroup(group).change(
                                "task" to LOCAL_ANSWER, "route" to "", "dns" to LOCAL_ANSWER)
                        })
                    Line("Import a hosts file", "Use the addresses in a file for local DNS answers",
                        Icons.Outlined.FileOpen, { importingHosts = true })
                }
            })
        }
    }
}

@Composable
private fun ListsAndGroups(app: NetApplication, cfg: Doc, p: Doc) {
    val docs = LocalDocuments.current
    var edit by rememberMenuState<Doc?>(null)
    var group by rememberMenuState<SharedGroup?>(null)
    var importing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val lists = remember(p) { p.rows("lists") }
    fun importList() {
        docs.read { uri ->
            importing = true
            error = ""
            scope.launch {
                try {
                    edit = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        doc("id" to newId(), "name" to app.fileName(uri), "enabled" to true,
                            "text" to app.readDocument(uri, 4_000_000).decodeToString())
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    error = "Couldn’t read the list. Choose a text file up to 4 MB."
                } finally { importing = false }
            }
        }
    }
    Page {
        PageColumns(first = {
            Section("Filter lists")
            if (lists.isEmpty()) Caption("Allow or block websites and IP addresses in ${p.name}.")
            else Caption("${lists.count { it.optBoolean("enabled") }} of ${lists.size} enabled · ${p.name}")
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val wide = maxWidth >= 300.dp * LocalDensity.current.fontScale
                FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = if (wide) 2 else 1,
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        MainButton("Create a list", icon = if (wide) null else Icons.Outlined.Add) {
                            edit = doc("id" to newId(), "enabled" to true)
                        }
                    }
                    OutlinedButton(::importList, Modifier.weight(1f).heightIn(min = 50.dp),
                        enabled = !importing, shape = MaterialTheme.shapes.medium) {
                        Text(if (importing) "Reading…" else "Import a file")
                    }
                }
            }
            if (error.isNotEmpty()) RuleWarning(error)
            if (lists.isNotEmpty()) Panel {
                lists.forEachIndexed { i, item ->
                    if (i > 0) HorizontalDivider()
                    val mode = if (item.optBoolean("allow")) "Allow exceptions" else "Block matches"
                    Line(item.name, if (item.optBoolean("auto")) "$mode · Updates daily" else mode, onClick = { edit = item }) {
                        Switch(item.optBoolean("enabled"), { enabled ->
                            app.save { it.updateProfile(p.id) { cur -> cur.withPolicyEnabled("lists", item.id, enabled) } }
                        })
                    }
                }
            }
        }, second = {
            Panel { DnsProtectionLine(app, p) }
            Section("Groups and schedules")
            Caption("Reuse these in rules and firewall decisions.")
            Panel {
                for (kind in SharedGroup.entries) {
                    val icon = when (kind) {
                        SharedGroup.APPS -> Icons.Outlined.Widgets
                        SharedGroup.DESTINATIONS -> Icons.Outlined.Language
                        SharedGroup.SERVICES -> Icons.Outlined.Router
                        SharedGroup.NETWORKS -> Icons.Outlined.Wifi
                        SharedGroup.SCHEDULE -> Icons.Outlined.Schedule
                    }
                    val items = p.rows(kind.collection)
                    Line(kind.plural, if (items.isEmpty()) kind.hint else items.joinToString(limit = 3) { it.name },
                        icon, { group = kind })
                }
            }
        })
    }
    group?.let { SharedGroupList(app, p, it, { group = null }) }
    edit?.let { item -> ListEditor(app, cfg, p, item) { edit = null } }
}

@Composable
internal fun ListEditor(app: NetApplication, cfg: Doc, p: Doc, initial: Doc, close: () -> Unit) {
    var draft by remember { mutableStateOf(initial) }
    var remove by remember { mutableStateOf(false) }
    val exists = remember(initial) { p.rows("lists").any { it.id == initial.id } }
    val large = draft.text("text").length >= 12000
    val phase by app.phase.collectAsStateWithLifecycle()
    Sheet(if (exists) "Edit list" else "New filter list", close) {
        Field("List name", draft.name) { draft = draft.change("name" to it) }
        Pick("What to do with matches", if (draft.optBoolean("allow")) "allow" else "block",
            mapOf("block" to "Block", "allow" to "Allow through list filters")) { draft = draft.change("allow" to (it == "allow")) }
        if (draft.optBoolean("allow")) Caption("Overrides other lists. Block rules still apply.")
        if (large) {
            Line("Loaded list", "${draft.text("text").length} characters · Too large to edit here")
        } else {
            Field("Sites or IP addresses", draft.text("text"), 8, trailingIcon = { FilterListHelp() }) {
                draft = draft.change("text" to it)
            }
        }
        Disclosure("Download from a website", "Automatic updates", initiallyOpen = draft.text("url").isNotBlank()) {
            DownloadOptions(cfg, app.liveProfile(cfg, p), phase == Phase.ON, draft) { draft = it }
        }
        val submitted = draft
        SavePolicy(app, p, close, submitted.name.isNotBlank() && submitted.text("text").isNotBlank(), "Save list") { cur ->
            cur.checkPolicyEdit("lists", initial, exists)
            cur.replace("lists", submitted)
        }
        if (exists) TextButton(onClick = { remove = true }) { Text("Remove list", color = MaterialTheme.colorScheme.error) }
    }
    if (remove) HistoryConfirm("Remove ${initial.name}?", "Remove", { remove = false }) {
        app.save { cfg ->
            cfg.updateProfile(p.id) { cur ->
                cur.checkPolicyEdit("lists", initial, exists)
                cur.without("lists", initial.id)
            }
        }
        close()
    }
}
