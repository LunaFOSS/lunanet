package com.lunanet.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal enum class RuleStatus(val title: String) { ENABLED("Enabled"), DISABLED("Disabled"), EXPIRED("Expired") }

internal enum class RuleScope(val title: String) {
    APPS("Selected apps"), DOMAINS("Websites"), IPS("IP addresses"), COUNTRIES("Countries"),
    GROUPS("Destination groups"), APP_GROUPS("App groups"), SERVICES("Service groups"), WIFI("Wi-Fi groups"),
    TRUSTED("Trusted networks"), SCHEDULES("Schedules"), STATE("App, device or connection state"), OPERATORS("Operators or AS numbers"),
    CATALOG("Category or company"), USAGE("App traffic or budget"), CONDITIONS("Conditions"), ALL("All traffic")
}

internal data class RuleQuery(
    val search: String = "", val status: RuleStatus? = null, val scope: RuleScope? = null,
    val action: String? = null, val folder: String? = null, val app: String? = null,
) {
    val filtered get() = status != null || scope != null || action != null || folder != null || app != null
    val active get() = filtered || search.isNotBlank()

    fun filter(rules: List<IndexedValue<Doc>>, profile: Doc, now: Long): List<IndexedValue<Doc>> {
        val destinations = when (scope) {
            RuleScope.DOMAINS, RuleScope.IPS -> profile.rows("destinationGroups").associateBy { it.id }
            else -> emptyMap()
        }
        val appGroups = if (app == null) emptySet() else profile.rows("appGroups").asSequence()
            .filter { app in it.packages() }.mapTo(hashSetOf()) { it.id }
        val trustedGroups = if (scope != RuleScope.TRUSTED) emptySet() else profile.rows("networkGroups").asSequence()
            .filter { it.values(TRUSTED).isNotEmpty() }.mapTo(hashSetOf()) { it.id }
        return rules.filter { (_, rule) ->
            accepts(rule, now, destinations[rule.text("destinationGroup")], appGroups, trustedGroups)
        }
    }

    private fun accepts(rule: Doc, now: Long, group: Doc?, appGroups: Set<String>, trustedGroups: Set<String>): Boolean {
        val matchesStatus = when (status) {
            null -> true
            RuleStatus.ENABLED -> rule.optBoolean("enabled")
            RuleStatus.DISABLED -> !rule.optBoolean("enabled")
            RuleStatus.EXPIRED -> rule.optLong("expires") in 1..now
        }
        if (!matchesStatus || folder != null && folder != rule.ruleGroup) return false
        val matchesAction = when (action) {
            null -> true
            LOCAL_ANSWER -> rule.localAnswer
            "bandwidth" -> rule.hasBandwidth()
            "" -> rule.text("route").isEmpty() && !rule.hasBandwidth()
            else -> action == rule.text("route")
        }
        if (!matchesAction) return false
        if (app != null && rule.text("appGroup") !in appGroups && app !in rule.packages()) return false
        return when (scope) {
            null -> true
            RuleScope.APPS -> rule.text("apps").isNotBlank() || rule.text("appGroup").isNotEmpty()
            RuleScope.APP_GROUPS -> rule.text("appGroup").isNotEmpty()
            RuleScope.SERVICES -> rule.text("serviceGroup").isNotEmpty()
            RuleScope.WIFI -> rule.text("networkGroup").isNotEmpty()
            RuleScope.TRUSTED -> rule.text("trustedNetwork").isNotEmpty() || rule.text("networkGroup") in trustedGroups
            RuleScope.SCHEDULES -> rule.text("schedule").isNotEmpty()
            RuleScope.STATE -> rule.text("phase").isNotEmpty() || stateConditionFields.any { rule.text(it).isNotBlank() }
            RuleScope.USAGE -> rule.text("trafficMetric").isNotBlank() || rule.text("budgetId").isNotBlank()
            RuleScope.DOMAINS -> rule.text("domains").isNotBlank() || !group?.text("domains").isNullOrBlank()
            RuleScope.IPS -> rule.text("ips").isNotBlank() || !group?.text("ips").isNullOrBlank()
            RuleScope.GROUPS -> rule.text("destinationGroup").isNotBlank()
            RuleScope.OPERATORS -> rule.hasOperatorScope()
            RuleScope.COUNTRIES -> rule.text("countries").isNotBlank()
            RuleScope.CATALOG -> rule.hasDomainScope()
            RuleScope.CONDITIONS -> ruleConditionFields.any { rule.text(it).isNotBlank() }
            RuleScope.ALL -> !rule.hasRuleScope()
        }
    }
}

// Keep search text, app names and folder selections in the visit, outside Android's saved state.
internal class RuleView {
    class Request(val section: RuleSection, val addRule: Boolean)
    var request by mutableStateOf<Request?>(null)

    fun open(section: RuleSection, addRule: Boolean = false) {
        request = Request(if (addRule) RuleSection.USER else section, addRule)
    }

    val expandedFolders = mutableStateOf(emptySet<String>())
    var query by mutableStateOf(RuleQuery())
    var searching by mutableStateOf(false)
    var filtering by mutableStateOf(false)

    fun clear() {
        query = RuleQuery()
        searching = false
        filtering = false
    }
}

@Composable
internal fun filteredRules(cfg: Doc, profile: Doc, indexed: List<IndexedValue<Doc>>, query: RuleQuery): List<IndexedValue<Doc>> {
    val searched = matchingRules(cfg, profile, indexed, query.search.trim())
    if (!query.filtered) return searched
    var now by remember(searched, query) { mutableLongStateOf(System.currentTimeMillis()) }
    if (query.status == RuleStatus.EXPIRED) LaunchedEffect(searched, now) {
        val next = searched.asSequence().map { it.value.optLong("expires") }.filter { it > now }.minOrNull()
            ?: return@LaunchedEffect
        delay(next - now)
        now = System.currentTimeMillis()
    }
    return remember(searched, query, now, profile) { query.filter(searched, profile, now) }
}

@Composable
internal fun RuleSearch(query: RuleQuery, change: (RuleQuery) -> Unit) {
    Field("Search rules", query.search, trailingIcon = {
        if (query.search.isNotEmpty()) CompactAction("Clear search", Icons.Outlined.Clear) {
            change(query.copy(search = ""))
        }
    }) { change(query.copy(search = it)) }
}

@Composable
internal fun RuleFilters(
    cfg: Doc, profile: Doc, rules: List<Doc>, groups: List<String>, count: Int, view: RuleView,
    inlineSearch: Boolean, change: (RuleQuery) -> Unit,
) {
    val query = view.query
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp)) {
        if (view.searching && !inlineSearch) RuleSearch(query, change)
        if (view.filtering || query.active) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Caption("$count of ${rules.size}")
            CompactAction("Clear filters", Icons.Outlined.FilterAltOff, enabled = query.active) { change(RuleQuery()) }
            if (view.filtering || query.filtered) {
                val scroll = rememberScrollState()
                Row(Modifier.weight(1f).scrollbar(scroll, horizontal = true).horizontalScroll(scroll).padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (view.filtering || query.status != null)
                        RuleChoice("Status", query.status, RuleStatus.entries.associateWith { it.title }) {
                            change(query.copy(status = it))
                        }
                    if (view.filtering || query.action != null) {
                        val actions = remember(cfg, rules) {
                            val labels = cfg.ruleChoices()
                            buildMap {
                                if (rules.any { it.localAnswer }) put(LOCAL_ANSWER, LOCAL_ANSWER_LABEL)
                                for (rule in rules) {
                                    val route = rule.text("route")
                                    if (rule.hasBandwidth()) put("bandwidth", "Bandwidth and priority")
                                    if (route.isNotEmpty()) put(route, labels[route] ?: "Unavailable")
                                    else if (!rule.hasBandwidth()) put("", "Change DNS only")
                                }
                            }
                        }
                        RuleChoice("Action", query.action, actions) { change(query.copy(action = it)) }
                    }
                    if (view.filtering || query.scope != null)
                        RuleChoice("Scope", query.scope, RuleScope.entries.associateWith { it.title }) {
                            change(query.copy(scope = it))
                        }
                    if (view.filtering && groups.isNotEmpty() || query.folder != null)
                        RuleChoice("Folder", query.folder, (groups + "").associateWith { it.ifEmpty { "Ungrouped" } }) {
                            change(query.copy(folder = it))
                        }
                    if (view.filtering || query.app != null) {
                        val packages = remember(rules, profile) { rules.flatMap { it.selectedPackages(profile) }.toSet() }
                        val labels = rememberAppNames(packages)
                        val apps = remember(packages, labels) {
                            val names = packages.associateWith { if (it == "?") "Unknown apps" else labels[it] ?: it }
                            val counts = names.values.groupingBy { it }.eachCount()
                            packages.sortedBy { names[it] }.associateWith {
                                val name = names.getValue(it)
                                if (counts.getValue(name) > 1) "$name · $it" else name
                            }
                        }
                        if (apps.isNotEmpty() || query.app != null)
                            RuleChoice("App", query.app, apps, icon = { AppIcon(it, 22.dp) }) { change(query.copy(app = it)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun <T : Any> RuleChoice(
    title: String, value: T?, options: Map<T, String>, icon: (@Composable (T) -> Unit)? = null, select: (T?) -> Unit,
) {
    var open by rememberMenuState(false)
    val label = if (value == null) title else options[value] ?: "Unavailable"
    fun pick(next: T?) {
        open = false
        select(next)
    }
    Box {
        FilterChip(value != null, { open = true },
            label = { Text(label, Modifier.widthIn(max = 180.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = if (value != null && icon != null) ({ icon(value) }) else null,
            trailingIcon = { Icon(Icons.Outlined.ArrowDropDown, null, Modifier.size(18.dp)) })
        if (!open) return@Box
        if (options.size <= 8) {
            DialogBack { open = false }
            DropdownMenu(true, { open = false }) {
                if (value != null) DropdownMenuItem(text = { Text("Clear $title") }, onClick = { pick(null) })
                for ((id, name) in options) DropdownMenuItem(text = { Text(name) },
                    leadingIcon = if (icon == null) null else ({ icon(id) }),
                    trailingIcon = if (id == value) ({ Icon(Icons.Outlined.Check, null) }) else null,
                    onClick = { pick(id) })
            }
        } else SheetFrame(title, { open = false }) {
            var search by remember { mutableStateOf("") }
            val matches = remember(options, search) { options.entries.filter { it.value.contains(search.trim(), true) } }
            Column(Modifier.padding(horizontal = 18.dp)) {
                Field("Search", search) { search = it }
                if (value != null) TextButton(onClick = { pick(null) }) { Text("Clear $title") }
                if (matches.isEmpty()) Caption("No matches")
            }
            key(search) {
                SheetList {
                    items(matches) { (id, name) ->
                        Line(name, onClick = { pick(id) }, leading = if (icon == null) null else ({ icon(id) })) {
                            RadioButton(id == value, onClick = null)
                        }
                    }
                }
            }
        }
    }
}

private val searchableFields = listOf("name", "description", "apps", "domains", "ips", "countries", "operators", "asns", "ruleGroup", "ports",
    "category", "companyName", "exceptDomains", "protocol", "network", "ssid", "hours", "resolver", "phase", "observedApp", "observedPhase",
    "route", "fallback", "dns", "answer")

@Composable
internal fun matchingRules(cfg: Doc, profile: Doc, indexed: List<IndexedValue<Doc>>, term: String): List<IndexedValue<Doc>> {
    if (term.isBlank()) return indexed
    val labels = rememberAppNames(remember(indexed, profile) {
        indexed.flatMap { it.value.selectedPackages(profile) + it.value.text("observedApp") }.toSet() - ""
    })
    val choices = remember(cfg) { cfg.lookupChoices() + cfg.ruleChoices() + (TAIL_BACKUP to TAIL_BACKUP_LABEL) +
        (LOCAL_ANSWER to LOCAL_ANSWER_LABEL) }
    val groups = remember(profile, cfg, term) {
        SharedGroup.entries.associate { kind ->
            kind.field to profile.rows(kind.collection).filter { kind.matches(it, term, cfg) }.mapTo(hashSetOf()) { it.id }
        }
    }
    return remember(indexed, term, labels, choices, groups, cfg, profile) {
        indexed.filter { (_, rule) ->
            searchableFields.any { rule.text(it).contains(term, ignoreCase = true) } ||
                labels[rule.text("observedApp")]?.contains(term, ignoreCase = true) == true ||
                rule.selectedPackages(profile).any { labels[it]?.contains(term, ignoreCase = true) == true } ||
                ruleItems(rule.text("countries")).any { countryName(it).contains(term, ignoreCase = true) } ||
                groups.any { (field, ids) -> rule.text(field) in ids } || rule.operatorScope().contains(term, true) ||
                term.startsWith("AS", true) && rule.networkNumbers().any { "AS$it".contains(term, true) } ||
                rule.domainScope().contains(term, ignoreCase = true) ||
                rule.ruleConditions(profile, cfg).contains(term, ignoreCase = true) ||
                rule.hasBandwidth() && ("Bandwidth".contains(term, true) || rule.bandwidthSummary(cfg).contains(term, true)) ||
                rule.selectionOverride?.let { "Server selection · ${it.summary}".contains(term, true) } == true ||
                rule.ruleStopSummary().contains(term, ignoreCase = true) ||
                listOf("route", "fallback", "dns").any { field ->
                    val value = rule.text(field)
                    if (field == "route" && value.isEmpty()) !rule.hasBandwidth() && "Change DNS only".contains(term, true)
                    else value.isNotBlank() && choices[value]?.contains(term, ignoreCase = true) == true
                }
        }
    }
}
