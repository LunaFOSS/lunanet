package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class RuleCheck(val title: String) {
    SKIPPED("Skipped by an earlier rule"), IMPOSSIBLE("Conflicting conditions"),
    MISSING("Missing connections"), DUPLICATE("Duplicate rules"),
    ROUTES("Competing routes"), DNS("Competing DNS settings"), PRIORITY("Competing traffic priorities"),
    NO_LIMIT("Priority without a speed limit"),
    REDUNDANT("Redundant website names"), DIRECT("Outside the default VPN"), SEPARATE_DNS("Separate DNS routes"),
}

internal data class RuleFinding(val check: RuleCheck, val index: Int, val detail: String, val earlier: Int? = null)

private val listFields = RuleList.entries.map { it.field } + listOf("countries", "exceptDomains")
private val reviewTargets = ruleTargetFields + "exceptDomains"

// Compare whole selectors. A shared app, website or address alone cannot
// establish that a stop covers another rule, especially with OR targets.
private data class ScopeKey(
    val targets: Map<String, String>, val conditions: Map<String, String>, val any: Boolean = false,
)
private val allTraffic = ScopeKey(emptyMap(), emptyMap())

private fun Doc.reviewFields(fields: List<String>) = buildMap {
    for (field in fields) {
        val raw = text(field)
        if (raw.isEmpty()) continue
        if (field == "operators") put(field, operatorNames().map { it.lowercase() }.sorted().joinToString("\n"))
        else if (field == "asns") put(field, networkNumbers().sorted().joinToString(","))
        else if (field !in listFields) put(field, raw)
        else {
            val items = ruleItems(if (field == "domains" || field == "exceptDomains") raw.lowercase() else raw)
            put(field, items.sorted().joinToString(","))
        }
    }
}

private data class DnsAction(val path: String, val server: String, val answer: String, val noFallback: Boolean)

private fun Doc.dnsAction() = DnsAction(text("dns"), text("resolver"), text("answer"), optBoolean("dnsNoFallback"))

private data class ActionKey(
    val route: String, val backup: String, val lookup: DnsAction, val bandwidth: Map<String, String>,
    val stop: String, val bypass: Boolean, val expires: Long, val selection: ServerSelection?,
)

private class EarlierChoices {
    val actions = mutableMapOf<ActionKey, Int>()
    val priorities = mutableMapOf<String, Int>()
    var route: Int? = null
    var dns: Int? = null
    var stop: Int? = null
}

private fun ScopeKey.coveringStops(choices: Map<ScopeKey, EarlierChoices>, stopOnMiss: Boolean) = buildList<Int> {
    choices[allTraffic]?.stop?.let(::add)
    choices[copy(conditions = emptyMap())]?.stop?.let(::add)
    if (!stopOnMiss) choices[this@coveringStops]?.stop?.let(::add)
    // For an AND match each app, IP or website list must match independently.
    // A stop on that entire list therefore covers this narrower rule too.
    if (!any && targets.size > 1) for ((field, value) in targets) {
        if (field in listOf("apps", "ips", "domains", "destinationGroup")) {
            choices[ScopeKey(mapOf(field to value), emptyMap())]?.stop?.let(::add)
        }
    }
}

private fun redundantWebsite(domains: String): String? {
    val items = ruleItems(domains.lowercase())
    if (items.size < 2) return null
    val parents = items.filterNot { it.startsWith("=") || it.startsWith("*.") }
        .mapTo(mutableSetOf()) { it.removePrefix(".").removeSuffix(".") }
    for (item in items) {
        val base = item.removePrefix("=").removePrefix("*.").removePrefix(".").removeSuffix(".")
        var suffix = if (item.startsWith("=") || item.startsWith("*.")) base else base.substringAfter('.', "")
        while (suffix.isNotEmpty()) {
            if (suffix in parents) return "$suffix already includes $item."
            suffix = suffix.substringAfter('.', "")
        }
    }
    return null
}

internal suspend fun reviewRules(cfg: Doc, profile: Doc, rules: List<Doc>, now: Long): List<RuleFinding> =
    withContext(Dispatchers.Default) {
        val findings = mutableListOf<RuleFinding>()
        val seen = mutableMapOf<ScopeKey, EarlierChoices>()
        val routes = cfg.routes()
        val trafficRoutes = cfg.trafficRoutes()
        val hasLimit = rules.speedLimitUntil() > now
        val hasTail = cfg.connections.any { it.isTail }
        val vpnDefault = profile.internet in routes && !profile.internet.directRoute && profile.internet != "block"
        fun missing(target: String) = when (target) {
            "", "route", "default" -> false
            TAIL_BACKUP -> !hasTail
            else -> target !in routes
        }

        for ((index, rule) in rules.withIndex()) {
            if (index % 64 == 0) ensureActive()
            if (!rule.optBoolean("enabled") || rule.ruleExpiry() <= now) continue
            fun add(check: RuleCheck, detail: String, earlier: Int? = null) {
                findings += RuleFinding(check, index, detail, earlier)
            }
            // A group and explicit apps are a union. Compare that whole set before checking stops.
            val expanded = if (rule.text("appGroup").isEmpty()) rule else rule.change(
                "apps" to rule.selectedPackages(profile).joinToString(), "appGroup" to null)
            val scope = ScopeKey(expanded.reviewFields(reviewTargets),
                rule.reviewFields(ruleConditionFields + listOf("exceptNetworkGroup", "exceptTrustedNetwork")),
                rule.optBoolean("matchAnyTarget"))
            val action = ActionKey(rule.text("route"), rule.text("fallback"), rule.dnsAction(),
                rule.reviewFields(bandwidthFields), rule.text("stop"), rule.optBoolean("bypass"), rule.ruleExpiry(),
                rule.selectionOverride)
            val dnsPath = action.lookup.path
            val choices = seen.getOrPut(scope) { EarlierChoices() }
            val duplicate = choices.actions[action]
            if (duplicate != null) {
                add(RuleCheck.DUPLICATE, "Both rules have the same targets, conditions and actions.", duplicate)
                continue
            }
            // A stop on a match does not cover the other rule's stop on a miss.
            // A shorter-lived stop cannot make a longer-lived rule unreachable.
            val stop = scope.coveringStops(seen, action.stop == "miss")
                .filter { rules[it].ruleExpiry() >= action.expires }.minOrNull()
            if (stop != null) {
                add(RuleCheck.SKIPPED, "The first rule stops checking before the second can apply. Review Later rules or change the priority.", stop)
                continue
            }
            val conflict = rule.sharedReferenceProblem(profile, cfg) ?: profile.budget(rule.text("budgetId"))
                ?.takeUnless { it.optBoolean("enabled") }?.let { "The data budget “${it.name}” is off." }
            if (conflict != null || rule.text("ssid").isNotEmpty() && rule.text("network") !in listOf("", "wifi")) {
                val note = if (action.stop == "miss") " This still skips later rules when the targets match." else ""
                add(RuleCheck.IMPOSSIBLE, (conflict ?: "A Wi-Fi name can only match on Wi-Fi.") + note)
                continue
            }
            choices.actions[action] = index
            if (action.stop == "match" && action.expires > (choices.stop?.let { rules[it].ruleExpiry() } ?: 0L)) {
                choices.stop = index
            }
            redundantWebsite(rule.text("domains"))?.let { add(RuleCheck.REDUNDANT, it) }
            val bandwidthRoute = rule.text("bandwidthRoute")
            val missingFields = buildList {
                if (missing(action.route)) add("route")
                if (missing(action.backup)) add("backup")
                if (bandwidthRoute !in trafficRoutes) add("bandwidth controls")
                if (!rule.localAnswer && missing(dnsPath)) add("DNS")
                if (rule.text("tunnelId").isNotEmpty() && cfg.connection(rule.text("tunnelId")) == null) add("VPN status")
            }
            if (missingFields.isNotEmpty()) add(RuleCheck.MISSING, "Choose a saved connection for " + missingFields.joinToString() + ".")
            // Rate limits stack. Only priority competes, after checking the actual route.
            val priority = rule.text("trafficPriority")
            if (priority.isNotEmpty() && bandwidthRoute in trafficRoutes) {
                if (!hasLimit) add(RuleCheck.NO_LIMIT, PRIORITY_NEEDS_LIMIT)
                val previous = choices.priorities[bandwidthRoute] ?: choices.priorities[""]
                if (previous == null) choices.priorities[bandwidthRoute] = index
                else if (rules[previous].text("trafficPriority") != priority)
                    add(RuleCheck.PRIORITY, "These rules set different priorities for the same traffic. The first priority applies. Any matching speed limits still apply.", previous)
            }
            val route = choices.route
            val dns = choices.dns
            if (action.route.isNotEmpty()) {
                if (route == null) choices.route = index
                else if (rules[route].text("route") != action.route || rules[route].text("fallback") != action.backup) {
                    add(RuleCheck.ROUTES, "Same targets and conditions, different routes or backups. The earlier choice has priority. A block wins.", route)
                }
            }
            if (dnsPath.isNotEmpty() || action.lookup.server.isNotEmpty()) {
                if (dns == null) choices.dns = index
                else if (rules[dns].dnsAction() != action.lookup) {
                    add(RuleCheck.DNS, "These rules choose different DNS settings for the same traffic. The earlier choice has priority. A DNS block wins.", dns)
                }
            }
            if (vpnDefault && !profile.optBoolean("noDirect") && action.route != "block") {
                val outside = buildList {
                    if (route == null && action.route.directRoute) add(if (action.route == "lan") "Local access" else "Regular internet")
                    if (route == null && cfg.directRuleBackup(profile, rule) != null) add("Backup")
                    if (dns == null && dnsPath.directRoute) add("DNS")
                }
                if (outside.isNotEmpty()) add(RuleCheck.DIRECT, outside.joinToString(" · ") + " selected outside the VPN.")
            }
            // Compare explicit settings on this rule. Other matches can still
            // control each choice independently on an individual lookup.
            val path = if (action.route == "default") profile.internet else action.route
            if (route == null && dns == null && path in routes && dnsPath in routes &&
                path != "block" && dnsPath != "block" && path != dnsPath &&
                !(profile.optBoolean("noDirect") && (path.directRoute || dnsPath.directRoute))) {
                add(RuleCheck.SEPARATE_DNS, "This rule selects ${routes[path]} for traffic and ${routes[dnsPath]} for DNS.")
            }
        }
        findings
    }

@Composable
internal fun RuleReview(cfg: Doc, profile: Doc, rules: List<Doc>, edit: (Doc) -> Unit) {
    val list = rememberLazyListState()
    var filter by rememberSaveable { mutableStateOf<RuleCheck?>(null) }
    var groups by remember(cfg, profile) { mutableStateOf<Map<RuleCheck, List<RuleFinding>>?>(null) }
    var checked by remember(cfg, profile) { mutableIntStateOf(0) }
    LaunchedEffect(cfg, profile) {
        while (true) {
            val now = System.currentTimeMillis()
            checked = rules.count { it.optBoolean("enabled") && it.ruleExpiry() > now }
            groups = reviewRules(cfg, profile, rules, now).groupBy { it.check }
            val next = rules.asSequence().filter { it.optBoolean("enabled") }.map { it.optLong("expires") }
                .filter { it > now }.minOrNull() ?: break
            delay(next - System.currentTimeMillis())
        }
    }
    val results = groups
    if (results == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val selected = filter?.takeIf { it in results && results.size > 1 }
    ScrollList(Modifier.widthIn(max = pageWidth()).fillMaxSize(), state = list,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Line("$checked of ${rules.size} rules checked", "Enabled and unexpired · All folders") {
                HelpButton("What Review checks") {
                    Line("Rule priority", "Checks for duplicates, conflicting choices with the same targets and conditions, and earlier stops that always skip another rule.")
                    Line("Traffic priority", "Flags competing priorities or a priority with no enabled speed limits anywhere in this profile.")
                    Line("Connections", "Checks for missing routes and backups, direct exceptions to a default VPN and conflicting Wi-Fi settings.")
                    Line("Website names", "Flags names already included by a broader website entry.")
                    Caption("Partial overlaps may still matter. Open a rule and choose Preview changes to test it against History.")
                }
            }
            if (results.isEmpty()) Section(when {
                rules.isEmpty() -> "No rules yet"
                checked == 0 -> "No active rules to check"
                else -> "No issues found in these checks"
            })
            if (results.size > 1) {
                val choices = buildMap {
                    put("", "All findings")
                    for (check in RuleCheck.entries) {
                        val count = results[check]?.size ?: continue
                        put(check.name, "${check.title} ($count)")
                    }
                }
                Pick("Show", selected?.name.orEmpty(), choices) { name ->
                    filter = RuleCheck.entries.find { it.name == name }
                }
            }
        }
        for (check in RuleCheck.entries) {
            if (selected != null && check != selected) continue
            val findings = results[check] ?: continue
            item { Section("${check.title} · ${findings.size}") }
            items(findings, key = { "${check.name}/${rules[it.index].id}" }) { finding ->
                Panel {
                    Caption(finding.detail)
                    for (position in listOfNotNull(finding.earlier, finding.index)) {
                        val rule = rules[position]
                        RuleLine(cfg, profile, rule, position + 1, { edit(rule) }, compact = true)
                    }
                }
            }
        }
    }
}
