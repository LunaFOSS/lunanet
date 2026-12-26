package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private fun LearnedDestination.summary() = joinFields(
    when (connections) {
        0 -> when {
            lookups > 0 -> ""
            paired.isNotEmpty() -> "Linked DNS name"
            else -> "Added manually"
        }
        1 -> "1 connection"
        else -> "$connections connections"
    },
    when (lookups) {
        0 -> ""
        1 -> "1 DNS lookup"
        else -> "$lookups DNS lookups"
    },
    if (frequency > 0) trafficBytes(bytes) else "",
    if (last > 0) learningTime(last) else "",
)

private fun List<LearnedDestination>.groupOptions(
    all: String, groups: (LearnedDestination) -> Iterable<String>,
): Map<String, String> {
    val counts = mutableMapOf<String, Int>()
    for (row in this) for (group in groups(row)) if (group.isNotBlank()) counts[group] = (counts[group] ?: 0) + 1
    return buildMap {
        put("", all)
        for ((label, count) in counts.entries.sortedByDescending { it.value }) put(label, "$label ($count)")
    }
}

@Composable
internal fun LearningReview(
    app: NetApplication, profile: Doc, window: LearningWindow, close: () -> Unit, done: () -> Unit,
) {
    var rows by remember { mutableStateOf<List<LearnedDestination>?>(null) }
    var error by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptySet<LookupTarget>()) }
    var search by remember { mutableStateOf("") }
    var company by remember { mutableStateOf("") }
    var operator by remember { mutableStateOf("") }
    var selectedOnly by remember { mutableStateOf(false) }
    var adding by rememberMenuState(false)
    var approving by rememberMenuState(false)
    val original = remember(window) { profile }
    val previous = remember(original, window) { original.interactive.exactDecisions(window.app) }
    // Take one snapshot per review. Avoid rescanning large histories on every
    // packet update or reordering the list under a user's finger.
    LaunchedEffect(window) {
        try {
            val history = app.history.state.first { it.ready || it.error != null }
            if (!history.ready) {
                error = "History is unavailable."
                return@LaunchedEffect
            }
            val session = history.sessionStart
            rows = withContext(Dispatchers.Default) {
                val values = ActivityLookups(app.ipDatabases.value, ActivityTrackers { app.noBackupFilesDir }).snapshot()
                window.suggestions(history.events, DomainCatalog.bundled, values)
            }
            app.history.state.first { !it.ready || it.sessionStart != session }
            close()
        } catch (e: Exception) {
            ensureActive()
            error = "Couldn’t read History. Close and try again."
        }
    }

    FilterSheet("Choose destinations", close, actions = {
        TextButton(onClick = { adding = true }, enabled = rows != null) {
            Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
            Text("Add")
        }
        Spacer(Modifier.weight(1f))
        Button(onClick = { approving = true }, enabled = selected.isNotEmpty()) { Text("Review (${selected.size})") }
    }) {
        val all = rows
        when {
            error.isNotEmpty() -> RuleWarning(error)
            all == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> {
                val companies = remember(all) { all.groupOptions("All companies") { listOf(it.company) } }
                val operators = remember(all) { all.groupOptions("All network operators") { it.operators } }
                val term = search.trim()
                val matches = remember(all, term, company, operator) {
                    all.filter { (company.isEmpty() || company == it.company) &&
                        (operator.isEmpty() || operator in it.operators) && it.matches(term) }
                }
                val available = remember(matches, previous) { matches.map { it.target }.filterNot { previous[it] == "block" }.toSet() }
                val visible = if (selectedOnly) matches.filter { it.target in selected } else matches
                Column(Modifier.fillMaxSize()) {
                    SheetList {
                        item {
                            Line(appDisplayName(window.app), window.app, leading = { AppIcon(window.app) })
                            if (all.isNotEmpty()) {
                                Field("Search destinations", search, trailingIcon = {
                                    if (search.isNotEmpty()) CompactAction("Clear search", Icons.Outlined.Close) { search = "" }
                                }) { search = it }
                                if (companies.size > 1 || operators.size > 1) {
                                    Disclosure("Filter by organization", joinFields(company, operator)) {
                                        if (companies.size > 1) Pick("Company", company, companies) { company = it }
                                        if (operators.size > 1) Pick("Network operator", operator, operators) { operator = it }
                                    }
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    FilterChip(selectedOnly, { selectedOnly = !selectedOnly }, label = { Text("Selected") })
                                    if (!selectedOnly) TextButton(onClick = { selected += available },
                                        enabled = available.any { it !in selected }) { Text("Select matches") }
                                    TextButton(onClick = { selected -= available },
                                        enabled = available.any { it in selected }) { Text("Clear") }
                                }
                            }
                            if (visible.isEmpty()) Caption(when {
                                all.isEmpty() -> "No successful activity in this period. Try a longer period or add a destination."
                                else -> "No matches"
                            })
                        }
                        items(visible, key = { it.target.value }) { row ->
                            val checked = row.target in selected
                            val decision = previous[row.target]
                            Row(Modifier.fillMaxWidth().toggleable(checked, enabled = decision != "block", role = Role.Checkbox) {
                                selected = if (it) selected + row.target else selected - row.target
                            }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(row.target.value)
                                    Caption(row.summary())
                                    val owner = joinFields(row.company, row.operators.joinToString(limit = 2))
                                    if (owner.isNotEmpty()) Caption(owner)
                                    if (row.paired.isNotEmpty()) Caption("Also needs approval for ${row.paired.joinToString(limit = 2)}")
                                    if (decision != null) Caption(if (decision == "block") "Blocked in Saved decisions" else "Already allowed")
                                }
                                Checkbox(checked, onCheckedChange = null, enabled = decision != "block")
                            }
                        }
                    }
                }
            }
        }
        if (adding) Sheet("Add a destination", { adding = false }) {
            var input by remember { mutableStateOf("") }
            val target = remember(input) { parseLookupTarget(input) }
            Field("Exact domain or IP address", input) { input = it }
            val blocked = target != null && previous[target] == "block"
            if (blocked) Caption("Edit the block in Saved decisions first.")
            else if (input.isNotBlank() && target == null) Caption("Enter one hostname or IP without a port.")
            MainButton("Add to selection", target != null && !blocked) {
                if (target != null) {
                    if (rows.orEmpty().none { it.target == target }) rows = listOf(LearnedDestination(target)) + rows.orEmpty()
                    selected += target
                    search = ""
                    company = ""
                    operator = ""
                    adding = false
                }
            }
        }
        if (approving) ApproveLearning(app, original, window, selected, { approving = false }, done)
    }
}

@Composable
private fun ApproveLearning(
    app: NetApplication, profile: Doc, window: LearningWindow, selected: Set<LookupTarget>,
    close: () -> Unit, done: () -> Unit,
) {
    val cfg by app.settings.collectAsStateWithLifecycle()
    val policy = profile.interactive
    val warning = remember(profile, selected) { profile.otherApprovals(window.app, selected) }
    var mode by remember { mutableStateOf(profile.learningMode(window.app)) }
    val selectedMode = mode
    val label = appDisplayName(window.app)
    Sheet("Review allowlist", close) {
        Panel {
            Line(label, "Profile · ${profile.name}", leading = { AppIcon(window.app) })
            val title = if (selected.size == 1) "Allow 1 exact destination" else "Allow ${selected.size} exact destinations"
            Disclosure(title, "All networks and ports") {
                val sorted = remember(selected) { selected.sortedBy { it.value } }
                CaptureList { items(sorted) { Text(it.value, Modifier.padding(vertical = 4.dp)) } }
            }
            if (selected.any { it.reverse }) Caption("An IP can host several sites. IP approvals don’t include DNS lookups.")
            Pick("Other destinations", mode, mapOf("ask" to "Ask me", "block" to "Block")) { mode = it }
            if (mode == "ask") {
                val action = if (policy.text("expiry") == "allow") "allow" else "block"
                Caption("If you don’t answer in ${policy.optInt("timeout", 30)} seconds, Luna will $action the request.")
                FirewallNotificationSettings()
            }
        }
        if (warning != null) RuleWarning(warning)
        Caption("Routing rules and blocks still apply.")
        if (window in profile.learningWindows()) Caption("Approving ends this observation.")
        PolicySubmit(app, profile, done, true, "Apply allowlist", cfg) { current ->
            current.changeLearning(profile) { it.approveLearning(window, selected, selectedMode) }
        }
    }
}
