package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
internal fun Doc.appLabels(): String {
    val apps = packages()
    if (apps.size > 2) return "${apps.size} apps"
    val labels = mutableListOf<String>()
    for (pkg in apps) labels += if (pkg == "?") "Unknown apps" else appDisplayName(pkg)
    return labels.joinToString()
}

@Composable
private fun TargetMatch(draft: Doc, choose: (Boolean) -> Unit) {
    val any = draft.optBoolean("matchAnyTarget")
    val apps = draft.text("apps").isNotBlank() || draft.text("appGroup").isNotEmpty()
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        for ((index, label) in listOf("All lists (AND)", "Any list (OR)").withIndex()) {
            SegmentedButton(index == (if (any) 1 else 0), { choose(index == 1) },
                shape = SegmentedButtonDefaults.itemShape(index, 2)) { Text(label) }
        }
    }
    Caption(when {
        apps && any -> "Selected apps to any destination, plus any app to the listed destinations."
        apps -> "Only selected apps going to the listed destinations. Every list must match."
        any -> "Any destination list can match."
        else -> "Every destination list must match."
    })
    if (any && (draft.hasOperatorScope() || draft.hasDomainScope() || draft.text("countries").isNotEmpty())) {
        Caption("Country, operator, company and category filters still apply.")
    }
}

@Composable
private fun TailDestinationPicker(app: NetApplication, cfg: Doc, p: Doc, choose: (String, String) -> Unit) {
    val networks = rememberTailNetworks(app, cfg, p)
    val options = remember(networks) {
        buildMap {
            put("", "Choose a destination")
            for (network in networks) for (target in network.targets) {
                put(network.id + "|" + target.addresses.joinToString(), network.name + " · " + target.label)
            }
        }
    }
    if (options.size > 1) Pick("Tailscale device or network", "", options) {
        if (it.isNotEmpty()) choose(it.substringBefore("|"), it.substringAfter("|"))
    }
}

@Composable
internal fun RuleApps(
    app: NetApplication, p: Doc?, draft: Doc, labels: String, appRequired: Boolean, choose: () -> Unit,
    set: (String, Any) -> Unit,
) {
    val packages = remember(draft.text("apps")) { draft.packages() }
    if (packages.isEmpty()) {
        Line("Choose apps", when {
            p == null -> "All apps unless you choose specific apps"
            draft.text("appGroup").isNotEmpty() -> "Add individual apps"
            !appRequired -> "All apps unless you choose apps or a group"
            else -> ""
        },
            Icons.Outlined.Widgets, choose)
    } else {
        Line(labels, onClick = choose, leading = {
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                packages.take(3).forEach { AppIcon(it, if (packages.size == 1) 32.dp else 24.dp) }
            }
        }) {
            CompactAction("Edit apps", Icons.Outlined.Edit, onClick = choose)
            if (packages.size == 1) IconButton(onClick = { set("apps", "") }) {
                Icon(Icons.Outlined.Close, "Remove ${packages.first()}")
            }
        }
    }
    if (p != null) SharedGroupPicker(app, p, SharedGroup.APPS, draft.text("appGroup")) { set("appGroup", it) }
    if (draft.text("appGroup").isNotEmpty() && packages.isNotEmpty()) Caption("Includes the group and the apps above.")
    Disclosure("Enter package names") {
        RuleListField(RuleList.APPS, draft.text("apps")) { set("apps", it) }
    }
}

@Composable
private fun RuleConditions(
    app: NetApplication, cfg: Doc, p: Doc, draft: Doc, set: (String, Any) -> Unit, update: (Doc) -> Unit,
) {
    RuleListField(RuleList.PORTS, draft.text("ports")) { set("ports", it) }
    Pick("Protocol", draft.text("protocol"), ruleProtocols) { set("protocol", it) }
    SharedGroupPicker(app, p, SharedGroup.SERVICES, draft.text("serviceGroup")) { set("serviceGroup", it) }
    Pick("Network", draft.text("network"), ruleNetworks) { set("network", it) }
    Field("Wi-Fi name", draft.text("ssid")) { set("ssid", it) }
    NetworkGroupField(app, p, draft, update)
    if (draft.text("ssid").isNotBlank()) {
        if (draft.text("network") !in listOf("", "wifi")) RuleWarning("This Wi-Fi name can’t match the selected network.")
        if (!cfg.optBoolean("readWifi")) RuleWarning("Enable Wi-Fi name access in Settings for this condition.")
    }
    Pick("When the app is", draft.text("phase"), rulePhases) { set("phase", it) }
    if (draft.text("phase").isNotBlank() && !cfg.optBoolean("importance")) RuleWarning("Enable app state access in Settings for this condition.")
    Field("Time of day", draft.text("hours"), trailingIcon = { TimeFormatHelp() }) { set("hours", it) }
    SharedGroupPicker(app, p, SharedGroup.SCHEDULE, draft.text("schedule")) { set("schedule", it) }
    StateConditions(cfg, p, draft, set)
}

@Composable
internal fun RuleEditor(
    app: NetApplication, cfg: Doc, p: Doc, initial: Doc,
    onSaved: ((String) -> Unit)? = null, source: HistoryEntry? = null, close: () -> Unit,
) {
    SheetWindow(close) { RuleEditorPage(app, cfg, p, initial, onSaved, source, close) }
}

@Composable
internal fun RulePage(title: String, close: () -> Unit, visit: SheetVisit? = null, content: @Composable ColumnScope.() -> Unit) {
    SheetPage(title, close, visit) { Page(content) }
}

@Composable
internal fun RuleEditorPage(
    app: NetApplication, cfg: Doc, p: Doc, initial: Doc,
    onSaved: ((String) -> Unit)? = null, source: HistoryEntry? = null, close: () -> Unit,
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
    val task = initial.text("task")
    val appRequired = task in appTasks
    val siteRequired = task == "site"
    val catalogRule = task == "category"
    val prominentScope = catalogRule || initial.hasDomainScope()
    val countryRule = task == "country"
    val showAllTargets = task.isEmpty() || task == "targets"
    val showApps = showAllTargets || appRequired || initial.packages().isNotEmpty() || initial.text("appGroup").isNotBlank()
    val showSites = showAllTargets || siteRequired || initial.text("domains").isNotBlank()
    val showIPs = showAllTargets || task == "ip" || initial.text("ips").isNotBlank()
    val connectionRequired = task in connectionTasks
    val showActionFirst = connectionRequired || task.isEmpty()
    val action = draft.text("route")
    val dnsOnly = action.isEmpty() && !draft.needsAction()
    val connectionOnly = draft.text("countries").isNotBlank() || countryRule || draft.hasOperatorScope()
    val showDns = !connectionOnly || draft.text("dns").isNotBlank() || draft.text("resolver").isNotBlank()
    val hasFailover = action !in listOf("block", "", "default")
    val backup = draft.text("fallback")
    val backupChoices = remember(cfg, action, backup) { cfg.ruleFailureChoices(action, backup) }
    val tailBackup = cfg.tailBackupName(action, backup) != null
    var allTraffic by retain(initial) { mutableStateOf(existing && !initial.hasRuleScope()) }
    var chooseApp by retain { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var add by retain { mutableStateOf(emptySet<String>()) }
    val targets = listOf(action, backup, draft.text("dns"))
    val domainRule = draft.text("domains").isNotBlank()
    val groupId = draft.text("destinationGroup")
    val showGroup = showAllTargets || initial.text("destinationGroup").isNotEmpty()
    val showOperator = showAllTargets || initial.hasOperatorScope()
    val problem = draft.sharedReferenceProblem(p) ?: draft.stateConditionProblem() ?: draft.ruleProblem(allTraffic)
    val labels = draft.appLabels()
    val autoName = remember(cfg, p, draft, labels) { draft.ruleName(cfg, labels, p) }
    val keyCount = ruleConditionFields.count { draft.text(it).isNotBlank() }
    fun update(next: Doc) {
        draft = next
        if (draft.text("stop") == "miss" && ruleConditionFields.none { draft.text(it).isNotBlank() }) {
            draft = draft.change("stop" to null)
        }
        if (draft.hasRuleScope()) allTraffic = false
    }
    fun set(key: String, value: Any) = update(draft.change(key to value))
    val apps: @Composable () -> Unit = {
        RuleApps(app, p, draft, labels, appRequired, { chooseApp = true }, ::set)
    }
    val sites: @Composable () -> Unit = {
        RuleListField(RuleList.SITES, draft.text("domains")) { set("domains", it) }
    }
    val ips: @Composable () -> Unit = {
        RuleListField(RuleList.IPS, draft.text("ips")) { set("ips", it) }
    }
    val groups: @Composable () -> Unit = {
        SharedGroupPicker(app, p, SharedGroup.DESTINATIONS, groupId) { set("destinationGroup", it) }
    }
    val operators: @Composable () -> Unit = {
        OperatorScopeFields(draft, ::update)
    }
    val dnsFields: @Composable () -> Unit = {
        val custom = draft.text("resolver").isNotBlank()
        val choices = cfg.lookupChoices()
        val lookup = draft.text("dns").ifBlank { if (custom) "route" else "" }
        RoutePick(cfg, "Where DNS lookups go", lookup, if (custom) choices else mapOf("" to "Use profile settings") + choices) {
            set("dns", it)
        }
        RouteAdvice(cfg, p, lookup, dns = true)
        Disclosure("Custom DNS server", draft.text("resolver")) {
            ResolverFields(draft.text("resolver")) { set("resolver", it) }
        }
    }
    val actionPanel: @Composable () -> Unit = {
        val options = remember(cfg, connectionOnly) { if (connectionOnly) cfg.ruleChoices() - "" else cfg.ruleChoices() }
        RoutePick(cfg, if (task == "route") "Connection for these apps" else "What should happen?", action, options,
            placeholder = if (draft.needsAction()) "Choose a connection" else null,
            defaultDetail = if (p.awaitingMode()) "Set in Network → Default connection" else cfg.defaultDescription(p)) {
            set("route", it)
            if (it in listOf("block", "", "default", backup) || backup == TAIL_BACKUP && !it.directRoute)
                set("fallback", "")
            if (it == "") set("bypass", false)
        }
        if (dnsOnly) dnsFields()
        if (action == "default") {
            Caption(cfg.accessDescription(p))
            if (p.optBoolean("tailRoutes")) Caption("Automatic Tailscale routing still applies to private devices and shared networks.")
        }
        if (draft.needsAction() && cfg.connections.isEmpty()) Caption("Add a VPN or Tailscale under Network.")
        if (!tailBackup || p.optBoolean("noDirect")) RouteAdvice(cfg, p, action)
        if (hasFailover) {
            RoutePick(cfg, "If that fails", backup, backupChoices) { set("fallback", it) }
            when {
                tailBackup -> if (!p.optBoolean("noDirect")) TailBackupAdvice(cfg, p, backup)
                backup == "direct" && !p.optBoolean("noDirect") -> RuleWarning("These apps can go online without a VPN if this fails.")
                else -> RouteAdvice(cfg, p, backup)
            }
        }
    }
    val title = when {
        existing -> "Edit rule"
        task == "app" && action == "block" -> "Block an app"
        task == "site" && action == "block" -> "Block a website"
        catalogRule && action == "block" -> "Block a category or company"
        countryRule && action == "block" -> "Block by country"
        task == "ip" && action == "block" -> "Block IP addresses"
        dnsOnly -> "DNS rule"
        connectionRequired -> "Choose a connection"
        else -> "New rule"
    }
    RulePage(title, close) {
        val showCountries = countryRule || showAllTargets || initial.text("countries").isNotBlank()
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
            if (prominentScope) Panel { DomainScopeFields(draft, ::set) }
            if (countryRule) RuleCountries(draft, ::set)
            if (showApps) Panel { apps() }
            if (showSites) sites()
            if (showIPs) ips()
            if (showGroup) groups()
            if (draft.targetCount() > 1) TargetMatch(draft) { set("matchAnyTarget", it) }
        }, second = {
            if (showActionFirst) Panel { actionPanel() }
            if (!countryRule && showCountries && (!dnsOnly || draft.text("countries").isNotEmpty())) RuleCountries(draft, ::set)
            if (showOperator && (!dnsOnly || draft.hasOperatorScope())) operators()
            if (!prominentScope && showAllTargets) {
                DomainScopePicker(draft, ::set)
            }
            val restrictions = listOfNotNull(
                p.sharedGroup(SharedGroup.DESTINATIONS, groupId)?.name?.takeUnless { showGroup },
                draft.operatorScope().takeIf { !showOperator && it.isNotEmpty() },
                draft.countryScope().takeIf { !showCountries && it.isNotEmpty() },
                if (!prominentScope && !showAllTargets && draft.hasDomainScope()) draft.domainScope() else null,
                if (keyCount > 0) draft.ruleConditions(p, cfg).ifBlank { "$keyCount set" } else null,
                if (!showIPs && draft.text("ips").isNotBlank()) "IP addresses" else null,
                if (!showSites && domainRule) "Website names" else null,
                if (!showApps) draft.appTargets(labels, p).ifEmpty { null } else null,
            )
            Disclosure("Conditions", restrictions.joinToString(" · ").ifBlank {
                if (showIPs) "Network, time, port, device" else "Network, time, IP, port, device"
            }) {
                Caption("All conditions must match.")
                if (!showApps) apps()
                if (!showSites) sites()
                if (!showIPs) ips()
                if (!showGroup) groups()
                if (!showOperator && (!dnsOnly || draft.hasOperatorScope())) operators()
                if (!showCountries && (!dnsOnly || draft.text("countries").isNotEmpty())) RuleCountries(draft, ::set)
                if (!prominentScope && !showAllTargets) DomainScopePicker(draft, ::set)
                TailDestinationPicker(app, cfg, p) { network, addresses ->
                    set("ips", addresses)
                    if (action != "block" && action != "") {
                        set("route", network)
                        set("fallback", "")
                    }
                }
                RuleConditions(app, cfg, p, draft, ::set, ::update)
            }
            val expires = draft.optLong("expires")
            val expiration = when {
                expires == 0L -> "Never"
                expires <= System.currentTimeMillis() -> "Expired"
                else -> Instant.ofEpochMilli(expires).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MMM d, HH:mm"))
            }
            key(dnsOnly) {
                val summary = if (!showActionFirst) "Action, later rules, time limit" else "Later rules, time limit"
                Disclosure("More options", if (showDns && !dnsOnly) "$summary, DNS" else summary,
                    initiallyOpen = !showActionFirst && dnsOnly || existing && (draft.optBoolean("bypass") ||
                        !dnsOnly && draft.text("dns").isNotEmpty() || expires > 0)) {
                    if (!showActionFirst) actionPanel()
                    LaterRules(draft, keyCount > 0) { set("stop", it) }
                    Pick("Expires", "current", mapOf("current" to expiration, "0" to "Never", "15" to "In 15 minutes",
                        "60" to "In 1 hour", "1440" to "In 24 hours")) {
                        if (it != "current") set("expires", if (it == "0") 0L else System.currentTimeMillis() + it.toLong() * 60000)
                    }
                    if (showDns && !dnsOnly) dnsFields()
                    if (!dnsOnly) Toggle("Skip filter lists", "Block rules still apply.",
                        draft.optBoolean("bypass")) { set("bypass", it) }
                }
            }
            if (task.isEmpty() && !draft.hasRuleScope()) {
                Toggle("Apply to all traffic", "Every app and destination in ${p.name}",
                    allTraffic) { allTraffic = it }
            }
            InactiveConnections(cfg, p, targets, add) { add = it }
            if (problem != null) Caption(problem)
            else Panel {
                Text(cfg.rulePreview(draft, labels, p), style = MaterialTheme.typography.titleMedium)
                draft.ruleStopSummary().takeIf(String::isNotBlank)?.let { Caption(it) }
                draft.dnsSummary(cfg).takeIf(String::isNotBlank)?.let { Caption(it) }
                if (hasFailover && !tailBackup) Caption("If unavailable · ${backupChoices[backup] ?: "Block"}")
                if (draft.optBoolean("bypass") && !dnsOnly) RuleWarning("Filter lists won’t apply.")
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
        SavePolicy(app, p, { if (onSaved != null) onSaved(folder) else close() }, problem == null, "Save rule",
            previewRulesIn = cfg, source = source) { cur ->
            cur.checkPolicyEdit("rules", initial, existing)
            cur.saveRule(submitted.preparedRule(autoName), first = true).connectChosen(activate, targets)
        }
        if (existing) TextButton(onClick = { remove = true }) { Text("Remove rule", color = MaterialTheme.colorScheme.error) }
    }
    if (remove) {
        val proposed: (Doc) -> Doc = { cfg ->
            cfg.updateProfile(p.id) { cur ->
                cur.checkPolicyEdit("rules", initial, existing)
                cur.removeRule(initial.id)
            }
        }
        HistoryConfirm("Remove ${initial.name}?", "Remove", { remove = false }, extra = {
            RulePreviewButton(app, cfg, p, label = "Preview removal", proposed = proposed)
        }) {
            app.save(edit = proposed)
            close()
        }
    }
    if (chooseApp) RuleAppPicker(app, draft.packages(), { chooseApp = false }) { selected ->
        set("apps", selected.joinToString())
        chooseApp = false
    }
}
