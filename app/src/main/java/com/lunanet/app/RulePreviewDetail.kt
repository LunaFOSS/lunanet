package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.ensureActive

@Composable
internal fun DecisionComparison(plan: RulePreviewPlan, event: HistoryEntry, configuration: Boolean = false) {
    // Only the open record needs a full trace, which can include every rule in the profile.
    val detail by produceState<Doc?>(null, plan, event.id) {
        value = try {
            plan.previewRuleDetails(event)
        } catch (e: Exception) {
            ensureActive()
            doc("error" to e.previewMessage())
        }
    }
    Panel {
        Line(appDisplayName(event.app), event.dateText(), leading = { AppIcon(event.app) })
        val address = if (event.dns) event.domain else event.ip
        if (address.isNotEmpty()) SelectionContainer { Text(address, style = MaterialTheme.typography.titleMedium) }
        DetailField(if (event.dns) "DNS lookup" else "Protocol", joinFields(event.dnsType,
            event.protocol.uppercase(), if (event.destPort > 0) "Port ${event.destPort}" else ""))
        DetailField("Network", joinFields(activityNetworkLabel(event.network), event.ssid))
    }
    val result = detail
    when {
        result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        result.has("error") -> RuleWarning(result.text("error"))
        result.text("unknown").isNotBlank() -> Panel { Line("Unknown", result.text("unknown")) }
        else -> {
            Section(previewOutcome(result.values("changes")))
            if (result.has("expectation")) Caption(result.text("expectation").expectationLabel())
            CompareFields(plan, configuration, event.dns, result.getJSONObject("current"), result.getJSONObject("proposed"))
        }
    }
    Disclosure("Recorded event") {
        DetailField("Package", event.app)
        DetailField("App activity", when (event.background) {
            true -> "Background"
            false -> "Foreground"
            null -> "Unknown"
        })
        val info = remember(event.details) { event.detailFields() }
        val readings = info?.stateDetails().orEmpty()
        readings.forEach { (name, value) -> DetailField(name, value) }
        if (event.dns) DetailField("Destination IP", event.ip) else DetailField(event.nameSource, event.domain)
        DetailField("Status", activityStatus(event.status))
        DetailField("Route", joinFields(activityRouteLabel(event.connection), event.provider))
        info?.recordedWirePath()?.takeIf { it.isNotBlank() }?.let { DetailField("WireGuard chain", it) }
        DetailField("Rule", event.rule)
        DetailField("Filter list", event.list)
    }
}

private fun Doc.routingReason() = when (val cause = text("reason")) {
    "Default" -> "Profile default"
    "Rule" -> text("rule")
    "Filter" -> "Filter · " + text("list")
    "Tailnet" -> TAIL_RULE_TITLE
    "Restricted route" -> "Profile restriction"
    "Global protection" -> "Global protection · ${text("protection")}"
    "Data budget" -> budgetBlockExplanation()
    "Unknown app" -> "Unidentified apps blocked"
    else -> deviceDecisionLabel(cause) ?: cause
}

private fun Doc.selectedServers(profile: Doc, route: String, path: (String) -> String): String? {
    if (route.isBlank() || route.directRoute || route == "block" || route == LOCAL_ANSWER) return null
    val enabled = profile.activeIds.toSet()
    val servers = connections.filter { it.id in enabled && it.matchesConnection(route) }
    return when {
        servers.isEmpty() -> "None enabled"
        servers.first().id != route -> servers.joinToString(limit = 5, truncated = "…") { path(it.id) }
        servers.first().isTail -> servers.first().text("exit").takeIf { it.isNotEmpty() }?.let { "Exit node · $it" }
            ?: "Private devices only"
        else -> "Enabled"
    }
}

internal fun Doc.previewDecisionFields(cfg: Doc, dns: Boolean, profile: Doc? = null, showServers: Boolean = true) = buildMap {
    val route = text("route")
    val blocked = route == "block"
    val local = dns && route == LOCAL_ANSWER
    // A pool can contain hundreds of candidates. Build each index at most once per side.
    val names by lazy { cfg.routes() }
    val servers by lazy { cfg.connections.associateBy { it.id } }
    fun routeLabel(id: String) = when (id) {
        "block" -> "Blocked"
        "direct" -> "Direct (no VPN)"
        TAIL_BACKUP -> TAIL_BACKUP_LABEL
        LOCAL_ANSWER -> LOCAL_ANSWER_LABEL
        else -> names[id] ?: "Unavailable"
    }
    fun path(id: String): String {
        val label = routeLabel(id)
        val hops = servers.wirePathLabel(id)
        return if (hops.isEmpty() || hops == label) label else joinFields(label, hops)
    }
    val outcome = optJSONObject("outcome")
    val selectionRule = text("selectionRule")
    val custom by lazy { profile?.rows("rules")?.find { it.id == selectionRule }?.selectionOverride }
    fun selection(pool: String, backup: Boolean = false) {
        if (profile == null || !pool.isServerPool) return
        val rule = if (dns && backup || selectionRule.isEmpty()) null else custom
        val settings = rule ?: profile.selectionFor(pool)
        val weights = settings.weights.entries.asSequence().filter { servers[it.key]?.matchesConnection(pool) == true }
            .joinToString(limit = 5, truncated = "…") { (id, weight) -> "${routeLabel(id)} × $weight" }
        put(if (backup) "Backup strategy" else "Server strategy",
            joinFields(if (rule == null) "" else "Rule override", settings.summary, weights))
    }
    val checks = rows("dnsChecks")
    if (outcome != null) {
        val selected = outcome.text("dnsRoute").ifBlank { outcome.text("route") }
        put("Test result", when {
            checks.refusedAnswer() -> "DNS answer refused"
            selected.isEmpty() -> if (dns) "DNS lookup fails" else "No available connection"
            outcome.optBoolean("backup") -> "Backup · ${path(selected)}"
            else -> path(selected)
        })
        if (outcome.text("dnsRoute").isNotEmpty() && selected != route)
            put(if (outcome.optBoolean("backup")) "Backup DNS route" else "Selected DNS route", path(selected))
        if (outcome.values("skipped").isNotEmpty())
            put("DNS timeouts", outcome.values("skipped").joinToString(" → ", transform = ::displayResolver))
        if (!local && outcome.text("server").isNotEmpty()) put("Selected server", displayResolver(outcome.text("server")))
        if (outcome.optBoolean("directEligible") && !selected.directRoute) put("Direct backup", "Eligible")
        if (outcome.values("candidates").size > 1)
            put("Eligible paths", outcome.values("candidates").joinToString { path(it) })
    }
    if (text("protection").isNotEmpty()) {
        put("Requirement", cfg.protectionLabel(text("restriction")))
        if (text("deniedRoute").isNotEmpty()) put("Denied route", routeLabel(text("deniedRoute")))
    }
    if (text("protectedBackup").isNotEmpty()) put("Backup restricted by", text("protectedBackup"))
    put(if (dns) "DNS route" else "Route", path(route))
    putAll(checks.dnsCheckSummaries())
    if (has("deviceName")) {
        put("Saved device", text("deviceName"))
        if (text("route") in listOf("block", LOCAL_ANSWER)) put("Virtual IP", text("deviceVirtual"))
        else put("Virtual IP → Device IP", text("deviceVirtual") + " → " + text("deviceIP"))
    }
    if (showServers && profile != null && outcome == null) cfg.selectedServers(profile, route, ::path)?.let { put("VPN selection", it) }
    selection(route)
    if (dns && !blocked && values("answers").isNotEmpty()) put("Addresses", values("answers").joinToString("\n"))
    if (dns && !blocked && !local && outcome == null) put("DNS server", when {
        optBoolean("magicDNS") -> "MagicDNS"
        text("resolver").isNotEmpty() -> text("resolver").resolverLabel()
        else -> "From connection"
    })
    if (!blocked && !local && !optBoolean("magicDNS")) {
        if (dns && optBoolean("dnsNoFallback")) put("DNS backup", "Disabled by rule")
        else put("If unavailable", text("fallback").takeUnless { it.isBlank() || it == "block" }
            ?.let { backupPathLabel(path(it)) } ?: "Block")
        if (dns && !optBoolean("dnsNoFallback") && text("backupResolver").isNotEmpty())
            put("Backup DNS server", text("backupResolver").resolverLabel())
        if (showServers && profile != null && outcome == null) cfg.selectedServers(profile, text("fallback"), ::path)?.let { put("Backup selection", it) }
        selection(text("fallback"), backup = true)
    }
    val dnsRule = text("dnsRule")
    val routingRule = text("rule")
    val reason = when (text("dnsDecision")) {
        "block" -> dnsRule.ifBlank { "Profile blocks DNS" }
        "rule", LOCAL_ANSWER -> dnsRule
        "private" -> TAIL_RULE_TITLE
        "profile" -> "Profile DNS settings"
        else -> routingReason()
    }
    put("Decision", when {
        text("interactive") == "block" -> routingReason()
        text("reason") == "Local DNS name" -> LOCAL_NAME_BLOCKED
        else -> reason
    })
    putAll(usageDetails())
    putAll(bandwidthDetails())
    when (text("interactive")) {
        "ask" -> put("Firewall", "Ask before forwarding")
        "allow" -> put("Firewall", "Saved approval")
        "block" -> put("Firewall", if (text("reason") == "Outside allowlist") "No matching approval" else "Saved block")
    }
    if (routingRule.isNotBlank() && routingRule != reason) put("Routing rule", routingRule)
    if (dnsRule.isNotBlank() && dnsRule != reason && dnsRule != routingRule) put("Matched DNS rule", dnsRule)
    if (optBoolean("bypass")) put("Filter lists", "Skipped")
    ruleStopReason()?.let { put("Stopped checking rules", it) }
    if (!dns) {
        val name = text("domain")
        val source = when (text("websiteSource")) {
            "http" -> "HTTP Host"
            "tls" -> "TLS"
            "outer" -> "Outer TLS"
            "quic" -> "QUIC"
            else -> "DNS match"
        }
        put("Name at opening", if (name.isEmpty()) "None" else "$name · $source")
    }
    if (text("otherName").isNotEmpty()) put("Also checked via DNS", text("otherName"))
    if (text("country").isNotEmpty()) put("Destination country", countryLabel(text("country")))
}

@Composable
private fun CompareFields(plan: RulePreviewPlan, configuration: Boolean, dns: Boolean, current: Doc, proposed: Doc) {
    val left = remember(current) { current.previewDecisionFields(plan.cfg, dns, plan.profile, configuration) }
    val right = remember(proposed) { proposed.previewDecisionFields(plan.proposed, dns, plan.draft, configuration) }
    val before = remember(current) { current.values("matches") }
    val after = remember(proposed) { proposed.values("matches") }
    val headings = when {
        plan.scenario.active -> "Before" to "Simulated"
        configuration -> "Before" to "After"
        else -> "Current" to "Proposed"
    }
    val stacked = with(LocalDensity.current) { 260.dp * fontScale }
    Panel {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val narrow = maxWidth < stacked
            Column {
                if (!narrow) PairOfValues(headings, null, narrow = false)
                if (configuration) {
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    HistoryCaption("Profile")
                    PairOfValues(headings, plan.profile.name to plan.draft.name, narrow)
                }
                for (label in left.keys + right.keys) {
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    HistoryCaption(label)
                    PairOfValues(headings, (left[label] ?: "—") to (right[label] ?: "—"), narrow)
                }
            }
        }
    }
    val length = maxOf(before.size, after.size)
    if (length > 0) Disclosure("Matching rules", "${before.size} ${headings.first.lowercase()} · ${after.size} ${headings.second.lowercase()}") {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val narrow = maxWidth < stacked
            Column {
                if (!narrow) PairOfValues(headings, null, narrow = false)
                CaptureList {
                    items(length) { index ->
                        if (index > 0) HorizontalDivider()
                        PairOfValues(headings, (before.getOrNull(index) ?: "—") to (after.getOrNull(index) ?: "—"), narrow)
                    }
                }
            }
        }
    }
}

@Composable
private fun PairOfValues(headings: Pair<String, String>, values: Pair<String, String>?, narrow: Boolean) {
    val (left, right) = values ?: headings
    if (narrow) {
        DetailField(headings.first, left)
        DetailField(headings.second, right)
    } else Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val style = if (values == null) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium
        Text(left, Modifier.weight(1f), style = style)
        Text(right, Modifier.weight(1f), style = style, color = if (values == null || left != right)
            MaterialTheme.colorScheme.primary else LocalContentColor.current)
    }
}
