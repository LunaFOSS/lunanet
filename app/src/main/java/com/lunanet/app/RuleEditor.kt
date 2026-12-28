package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
private fun LaterRules(draft: Doc, hasConditions: Boolean, choose: (String) -> Unit) {
    val options = buildMap {
        put("", "Keep checking")
        put("match", "Skip when this rule matches")
        if (hasConditions) put("miss", "Skip when a condition fails")
    }
    val hint = buildString {
        if (ruleTargetFields.any { draft.text(it).isNotBlank() })
            append("Only requests that match the app and destination settings can skip rules. ")
        append("Luna skips later blocks too.")
        if (!hasConditions) append(" Add a condition to skip when it fails.")
    }
    Pick("Later rules", draft.text("stop"), options, hint, choose = choose)
}

@Composable
private fun RuleConditions(
    app: NetApplication, cfg: Doc, p: Doc, draft: Doc, amount: TrafficAmount, set: (String, Any) -> Unit, update: (Doc) -> Unit,
) {
    Caption("All selected conditions must match.")
    Section("Network and Wi-Fi")
    Pick("Network", draft.text("network"), ruleNetworks) { set("network", it) }
    Field("Wi-Fi name", draft.text("ssid")) { set("ssid", it) }
    NetworkGroupField(app, cfg, p, draft, update)
    if (draft.text("ssid").isNotBlank() && draft.text("network") !in listOf("", "wifi"))
        RuleWarning("This Wi-Fi name can’t match the selected network.")
    HorizontalDivider()
    Section("Services")
    RuleListField(RuleList.PORTS, draft.text("ports")) { set("ports", it) }
    Pick("Protocol", draft.text("protocol"), ruleProtocols) { set("protocol", it) }
    SharedGroupPicker(app, p, SharedGroup.SERVICES, draft.text("serviceGroup")) { set("serviceGroup", it) }
    HorizontalDivider()
    Section("App activity and time")
    Pick("App making the connection", draft.text("phase"), rulePhases) { set("phase", it) }
    if (draft.text("phase").isNotBlank() && !cfg.optBoolean("importance")) RuleWarning("Enable app state access in Settings for this condition.")
    OtherAppCondition(app, cfg, draft, set)
    Field("Time of day", draft.text("hours"), trailingIcon = { TimeFormatHelp() }) { set("hours", it) }
    SharedGroupPicker(app, p, SharedGroup.SCHEDULE, draft.text("schedule")) { set("schedule", it) }
    HorizontalDivider()
    TrafficConditions(app, cfg, p, draft, amount, update)
    StateConditions(cfg, p, draft, set)
}

@Composable
private fun PriorityWarning(profile: Doc, draft: Doc) {
    if (draft.text("trafficPriority").isEmpty() || !draft.optBoolean("enabled") || draft.hasSpeedLimit()) return
    val limitUntil = remember(profile, draft.id) { profile.rows("rules").speedLimitUntil(draft.id) }
    val priorityUntil = draft.ruleExpiry()
    if (priorityUntil <= limitUntil) return
    val now by produceState(System.currentTimeMillis(), limitUntil, priorityUntil) {
        for (boundary in listOf(limitUntil, priorityUntil)) {
            if (boundary == Long.MAX_VALUE) break
            delay(boundary - System.currentTimeMillis())
            value = System.currentTimeMillis()
        }
    }
    if (now in limitUntil until priorityUntil) RuleWarning(PRIORITY_NEEDS_LIMIT)
}

@Composable
internal fun RuleEditor(
    app: NetApplication, cfg: Doc, p: Doc, initial: Doc,
    onSaved: ((String) -> Unit)? = null, sourceId: String? = null, close: () -> Unit,
) {
    SheetWindow(close) { RuleEditorPage(app, cfg, p, initial, onSaved, sourceId, close) }
}

@Composable
internal fun RulePage(title: String, close: () -> Unit, visit: SheetVisit? = null, content: @Composable ColumnScope.() -> Unit) {
    SheetPage(title, close, visit) { Page(content) }
}

@Composable
internal fun RuleEditorPage(
    app: NetApplication, cfg: Doc, p: Doc, initial: Doc,
    onSaved: ((String) -> Unit)? = null, sourceId: String? = null, close: () -> Unit,
) {
    val profileId = retain(initial) { p.id }
    if (profileId != p.id) {
        RulePage("Profile changed", close) {
            Caption("Switched to ${p.name}. Reopen this rule in its original profile.")
            MainButton("Close editor", onClick = close)
        }
        return
    }
    var draft by retain(initial) {
        mutableStateOf(if (initial.optBoolean("generatedName")) initial.change("name" to "") else initial)
    }
    val existing = retain(initial) { p.rows("rules").any { it.id == initial.id } }
    val duplicate = initial.optBoolean("duplicate")
    val task = initial.text("task")
    val shortcut = task == LOCAL_ANSWER
    val bandwidthTask = task == "bandwidth"
    val local = draft.localAnswer
    val countryRule = task == "country"
    val connectionRequired = task in connectionTasks
    val showActionFirst = local || connectionRequired || task.isEmpty()
    val routes = rememberRuleRouteOptions(cfg, draft)
    val pools = draft.rulePools(p, routes.deviceTarget)
    val action = routes.action
    val noRoute = action.isEmpty() && !draft.needsAction()
    val connectionOnly = draft.text("countries").isNotBlank() || countryRule || draft.hasOperatorScope()
    val hasDns = draft.text("dns").isNotBlank() || draft.text("resolver").isNotBlank()
    val showDns = !connectionOnly || hasDns
    val dnsOnly = noRoute && !bandwidthTask && !draft.hasBandwidth() && hasDns
    val primaryDns = local || noRoute && showDns && !bandwidthTask && !initial.hasBandwidth()
    var allTraffic by retain(initial) { mutableStateOf((existing || duplicate) && !initial.hasRuleScope()) }
    val amount = retain(initial) { TrafficAmount(initial) }
    val bandwidth = retain(initial) { BandwidthEditor(initial) }
    var remove by remember(initial) { mutableStateOf(false) }
    var add by retain(initial) { mutableStateOf(emptyMap<String, Int>()) }
    val targets = listOf(action, routes.backup, draft.text("dns"))
    val problem = bandwidth.problem ?: draft.sharedReferenceProblem(p, cfg) ?: draft.stateConditionProblem()
        ?: draft.bandwidthRouteProblem(cfg) ?: draft.ruleProblem(allTraffic)
    val labels = draft.appLabels()
    val autoName = remember(cfg, p, draft, labels) { draft.ruleName(cfg, labels, p) }
    val keyCount = ruleConditionFields.count { draft.text(it).isNotBlank() }
    fun update(next: Doc) {
        val missingCondition = next.text("stop") == "miss" && ruleConditionFields.none { next.text(it).isNotBlank() }
        draft = if (missingCondition) next.change("stop" to null) else next
        if (next.hasRuleScope()) allTraffic = false
    }
    fun set(key: String, value: Any) = update(draft.change(key to value))
    val actionPanel: @Composable () -> Unit = { routes.Fields(app, p, draft, primaryDns, ::update) }
    val title = when {
        existing -> "Edit rule"
        duplicate -> "Duplicate rule"
        shortcut -> LOCAL_ANSWER_LABEL
        bandwidthTask -> "New bandwidth rule"
        task == "app" && action == "block" -> "Block an app"
        task == "site" && action == "block" -> "Block a website"
        task == "category" && action == "block" -> "Block a category or company"
        countryRule && action == "block" -> "Block by country"
        task == "ip" && action == "block" -> "Block IP addresses"
        dnsOnly || noRoute && task.isEmpty() && initial.text("route").isEmpty() && !draft.hasBandwidth() -> "DNS rule"
        connectionRequired -> "Choose a connection"
        else -> "New rule"
    }
    RulePage(title, close) {
        PageColumns(first = {
            Field("Rule name (optional)", draft.name, placeholder = if (problem == null) autoName else "Automatic") {
                set("name", it)
            }
            Disclosure("Description, icon and folder", draft.ruleGroup) {
                Field("Description (optional)", draft.text("description"), 5) { set("description", it) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RuleIconField(app, p, draft) { draft = draft.change("icon" to it?.key) }
                    RuleGroupField(p, draft.ruleGroup) { draft = draft.withRuleGroup(it) }
                }
            }
            RuleTargets(app, cfg, p, initial, draft, labels, dnsOnly, ::set, ::update)
        }, second = {
            if (showActionFirst) Panel { actionPanel() }
            if (pools.isNotEmpty() || draft.has("serverSelection") && draft.selectionTargets(routes.deviceTarget).isNotEmpty())
                RuleSelectionField(cfg, p, draft, pools, ::update)
            val conditions = if (keyCount > 0) draft.ruleConditions(p, cfg).ifBlank { "$keyCount set" } else null
            val expires = draft.optLong("expires")
            val expiration = when {
                expires == 0L -> "Never"
                expires <= System.currentTimeMillis() -> "Expired"
                else -> Instant.ofEpochMilli(expires).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MMM d, HH:mm"))
            }
            DisclosureGroup {
                Disclosure("Conditions", conditions ?: "Network, ports, time, app traffic, budgets and device state") {
                    RuleConditions(app, cfg, p, draft, amount, ::set, ::update)
                }
                val controls = bandwidth.problem ?: draft.bandwidthSummary(cfg).ifBlank { "Speed limits and traffic priority" }
                Disclosure("Bandwidth and priority", controls, initiallyOpen = bandwidthTask || initial.hasBandwidth()) {
                    if (action == "block") Caption("Block stops transfers. Choose Keep existing routing rules to limit speed without changing the route.")
                    bandwidth.Fields(cfg, draft, ::update)
                }
                key(noRoute && !bandwidthTask) {
                    val summary = if (!showActionFirst) "Action, later rules, time limit" else "Later rules, time limit"
                    val extraDns = showDns && !primaryDns
                    Disclosure("More options", if (extraDns) "$summary, DNS" else summary,
                        initiallyOpen = !showActionFirst && noRoute && !bandwidthTask || (existing || duplicate) && (draft.optBoolean("bypass") ||
                            extraDns && hasDns || expires > 0)) {
                        if (!showActionFirst) actionPanel()
                        LaterRules(draft, keyCount > 0) { set("stop", it) }
                        Pick("Expires", "current", mapOf("current" to expiration, "0" to "Never", "15" to "In 15 minutes",
                            "60" to "In 1 hour", "1440" to "In 24 hours")) {
                            if (it != "current") set("expires", if (it == "0") 0L else System.currentTimeMillis() + it.toLong() * 60000)
                        }
                        if (extraDns) RuleDnsFields(app, cfg, p, draft, ::update)
                        if (!noRoute) Toggle("Skip filter lists", "Block rules still apply.",
                            draft.optBoolean("bypass")) { set("bypass", it) }
                    }
                }
            }
            if ((task.isEmpty() || bandwidthTask) && !draft.hasRuleScope() && !local) {
                Toggle("Apply to all traffic", "Every app and destination in ${p.name}",
                    allTraffic) { allTraffic = it }
            }
            InactiveConnections(cfg, p, targets, add) { add = it }
            if (problem != null) Caption(problem)
            else Panel {
                Text(cfg.rulePreview(draft, labels, p), style = MaterialTheme.typography.titleMedium)
                if (conditions != null) Caption("Conditions · $conditions")
                draft.ruleStopSummary().takeIf(String::isNotBlank)?.let { Caption(it) }
                draft.dnsSummary(cfg).takeIf(String::isNotBlank)?.let { Caption(it) }
                draft.bandwidthSummary(cfg).takeIf(String::isNotBlank)?.let { Caption(it) }
                if (pools.isNotEmpty()) draft.selectionOverride?.let { Caption("Server selection · ${it.summary}") }
                if (noRoute && draft.hasBandwidth()) Caption("Your profile and other rules still decide which connections are allowed and where they go.")
                routes.backupSummary?.let { Caption(it) }
                if (draft.optBoolean("bypass") && !noRoute) RuleWarning("Filter lists won’t apply.")
                if (action == "block" && p.internet == "block" && draft.hasRuleScope() && !p.awaitingMode() && !p.optBoolean("tailRoutes")) {
                    RuleWarning("This profile already blocks traffic by default.")
                }
                if (expires != 0L) Caption("Expires · $expiration")
                if (!existing && draft.optBoolean("enabled") && p.rows("rules").isNotEmpty()) Caption("Runs first")
            }
            Toggle("Enabled after saving", "", draft.optBoolean("enabled")) { set("enabled", it) }
        })
        val submitted = draft
        val activate = add
        val folder = submitted.ruleGroup
        if (problem == null) PriorityWarning(p, submitted)
        PolicySubmit(app, p, { if (onSaved != null) onSaved(folder) else close() }, problem == null, "Save rule",
            previewRulesIn = cfg, sourceId = sourceId) { latest ->
            submitted.bandwidthRouteProblem(latest)?.let { throw InvalidSettings(it) }
            latest.updateProfile(p.id) { cur ->
                cur.checkPolicyEdit("rules", initial, existing)
                val rule = submitted.preparedRule(autoName, routes.deviceTarget)
                val cleaned = if (rule.optJSONObject("serverSelection")?.has("weights") == true)
                    rule.pruneRuleWeights(latest.connections.associateBy { it.id }) else rule
                cur.saveRule(cleaned, first = true).connectChosen(activate, targets)
            }
        }
        if (existing) TextButton(onClick = { remove = true }) { Text("Remove rule", color = MaterialTheme.colorScheme.error) }
    }
    if (remove) RemoveRuleDialog(app, cfg, p, initial, { remove = false }, close)
}

@Composable
internal fun RemoveRuleDialog(
    app: NetApplication, cfg: Doc, p: Doc, rule: Doc, dismiss: () -> Unit, removed: () -> Unit = dismiss,
) {
    val proposed: (Doc) -> Doc = { latest ->
        latest.updateProfile(p.id) { cur ->
            cur.checkPolicyEdit("rules", rule, existing = true)
            cur.removeRule(rule.id)
        }
    }
    HistoryConfirm("Remove ${rule.name}?", "Remove", dismiss, extra = {
        RulePreviewButton(app, cfg, p, label = "Preview removal", proposed = proposed)
    }) {
        app.save(edit = proposed)
        removed()
    }
}
