package com.lunanet.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

internal fun HistoryEntry.outcomeExplanation(info: Doc? = null): String {
    if (status == "failed") {
        val backup = info?.text("protectedBackup").orEmpty()
        return if (backup.isBlank()) failure else joinFields(failure, "Backup restricted by “$backup”")
    }
    if (status != "blocked") return ""
    return when (val cause = reason.substringBefore(" · ")) {
        "Global protection" -> {
            val title = info?.text("protection").orEmpty()
            val requirement = info?.text("restriction").orEmpty()
            val label = protectionRequirements[requirement] ?: info?.text("requiredName")?.takeIf {
                it.isNotBlank() && it != requirement
            }?.let { "Only $it" } ?: "Specific VPN required"
            if (title.isEmpty()) "Blocked by a global protection." else "Blocked by “$title” · $label"
        }
        "Interactive firewall" -> when (info?.text("interactive")) {
            "temporary" -> "A temporary firewall decision blocked this request."
            "once" -> "You blocked this request once."
            else -> "A saved firewall decision blocked this request."
        }
        "Outside allowlist" -> "This app can only reach approved destinations. No approval matched this request."
        "Approval timed out" -> "The firewall blocked this request because the time to answer ran out."
        "Approval queue full" -> "Too many requests were waiting for approval. Luna blocked this one."
        "Approval cancelled" -> "The request ended or the network changed before approval."
        "Policy changed" -> "The route or firewall settings changed while the request was waiting."
        "Rule" -> if (rule.isEmpty()) "A firewall rule blocked this request." else "Blocked by the rule “$rule”."
        "Filter" -> if (list.isEmpty()) "A filter blocked this request." else "Blocked by the filter list “$list”."
        "Tailnet" -> tailIssue(info?.text("tailBlock").orEmpty()).ifBlank {
            if (dns) "No Tailscale network was allowed to handle this lookup."
            else "No single Tailscale network matched this destination."
        }
        "Network operator data unavailable" -> "Luna couldn’t check the network operator against the local database."
        "Unknown app" -> "Your profile blocks apps Android can’t identify."
        "Local DNS name" -> LOCAL_NAME_BLOCKED
        "Restricted route" -> "Your profile doesn’t allow this route."
        ServiceProtection.STARTUP.reason -> "Luna Net blocked all traffic while loading your profile at startup."
        ServiceProtection.RECOVERY.reason -> "Luna Net blocked all traffic while restoring the VPN connection."
        ServiceProtection.ERROR.reason -> "Luna Net blocked all traffic after a service error to prevent leaks."
        "Default" -> when {
            // Only the built-in block-all policy has neither a profile name
            // nor a network. Even an offline user profile records “offline”.
            network.isEmpty() && route == "block" && info?.text("requestedRoute") == "block" &&
                !info.has("profile") -> "Luna Net blocked all traffic while your profile was unavailable."
            dns -> "Your profile blocks this DNS lookup by default."
            else -> "Your profile blocks this traffic by default."
        }
        else -> deviceDecisionLabel(cause, this) ?: cause.stateIssueDescription() ?: reason
    }
}

internal fun HistoryEntry.decisionFields(showRule: Boolean = true, info: Doc? = null): List<Pair<String, String>> = buildList {
    val cause = reason.substringBefore(" · ")
    val localAnswer = dns && route == LOCAL_ANSWER
    val automatic = cause == "Tailnet" && !localAnswer
    val denied = status == "blocked"
    if (automatic) add("System rule" to TAIL_RULE_TITLE)
    if (showRule && rule.isNotEmpty() && !(denied && cause == "Rule")) {
        add((if (localAnswer || automatic && dns) "DNS rule" else "Rule") to rule)
    }
    if (list.isNotEmpty() && !(denied && cause == "Filter")) add("Filter list" to list)
    if (automatic) {
        // DNS history stores a matching DNS rule both in the rule field and in the reason.
        var extra = reason.substringAfter(" · ", "")
        if (dns && rule.isNotEmpty()) extra = extra.removePrefix("DNS rule $rule").removePrefix(" · ")
        if (extra.isNotEmpty()) add("Decision" to extra)
    } else if (routedByDevice && info != null && info.has("devicePathReason")) {
        add("Path selection" to devicePathReason(info))
    } else if (!localAnswer && !denied && reason.isNotEmpty() &&
        !(reason == "Rule" && rule.isNotBlank() || reason == "Filter" && list.isNotBlank())) {
        add("Decision" to (deviceDecisionLabel(cause) ?: reason))
    }
}

@Composable
internal fun HistoryDetail(
    entry: HistoryEntry,
    source: HistorySource,
    history: ActivityRecords,
    profile: Doc?,
    visit: SheetVisit,
    close: () -> Unit,
    related: (HistoryField, String) -> Unit,
    inspect: (String) -> Unit,
    delete: (() -> Unit)?,
    report: ((ReportSubject) -> Unit)? = null,
    openLibrary: (() -> Unit)? = null,
    onRule: (Doc) -> Unit,
) = with(entry) {
    val daily = source == HistorySource.DAILY
    val appLabel = appDisplayName(app)
    val catalog = if (!daily && domain.isNotBlank()) rememberDomainCatalog() else null
    val match = remember(catalog, domain) { catalog?.lookup(domain) }
    val info = remember(details) { if (details.isBlank()) Doc() else Doc(details) }
    Sheet(if (daily) "Daily total" else if (dns) "DNS lookup" else "Connection", close, visit) {
        var timeline by rememberSaveable { mutableStateOf<TimelineControls?>(null) }
        // Stored records have no inline payload, even before cleanup.
        val capture = if (!daily && hasPayload && !captureRemoved) rememberDetailCapture(entry, info, history) else null
        @Composable fun Actions() {
            DisclosureGroup {
                if (!daily) LinkedActivity(entry, history, inspect, capture)
                Disclosure("Related activity", if (daily) "" else "Find similar events") {
                    if (!daily) Line("Connection timeline", "Nearby activity across all apps", Icons.Outlined.Timeline,
                        onClick = { timeline = TimelineControls() })
                    RelatedLinks(entry, match, appLabel, daily, (info.optJSONArray("matches")?.length() ?: 0) > 1, related)
                    if (!daily) RelatedSummary(entry, history, related)
                }
                if (app.isNotEmpty() || ip.isNotEmpty() || domain.isNotEmpty()) {
                    Disclosure("Create a rule") { NewRuleActions(entry, match, onRule) }
                }
                if (!daily) ExportRecord(entry, history)
            }
            if (status != "active" && delete != null) TextButton(onClick = delete) {
                Text(if (daily) "Delete daily total" else "Delete record", color = MaterialTheme.colorScheme.error)
            }
        }
        PageColumns(first = {
            EntrySummary(entry, source, appLabel, info, report, history, openLibrary)
        }, second = {
            val canLookUp = domain.isNotBlank() || !dns && ip.isNotBlank() || dnsAnswers.isNotEmpty()
            if (!daily && (canLookUp || dns)) {
                DisclosureGroup {
                    if (dns) ResolverDetails(info, capture)
                    else NameEvidence(entry, info, appLabel, history, inspect)
                    if (domain.isNotBlank()) {
                        val summary = match?.let { joinFields(it.service, it.category.title) }.orEmpty()
                        Disclosure("About this domain", if (inferred && summary.isNotBlank()) "≈ $summary" else summary) {
                            if (catalog == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else DomainInfo(domain, match, profile, history, inferred)
                        }
                    }
                    if (canLookUp) Disclosure("DNS and WHOIS") { HistoryLookup(entry) }
                }
            }
            DisclosureGroup {
                if (!daily) RouteDetails(entry, info)
                TechnicalDetails(entry, info, daily)
                if (!daily) TimingDetails(entry, info)
            }
            if (daily) Actions()
        })
        var searching by rememberMenuState(false, id)
        // Packet and payload inspectors use the full page width, even with two columns.
        if (!daily && (capture != null || hasPackets || info.has("packetsSent"))) {
            DisclosureGroup {
                if (hasPackets || info.has("packetsSent")) PacketDetails(entry, info, history)
                if (capture != null) {
                    val controls = rememberSaveableStateHolder()
                    val pages = rememberBytePages()
                    if (canInspectHttp) HttpInspector(entry, capture)
                    if (!dns) Disclosure("Protocol details") {
                        controls.SaveableStateProvider("protocol") { TrafficInspection(capture) }
                    }
                    Disclosure("Request and response data") {
                        capture.parts.Display { parts ->
                            controls.SaveableStateProvider("bytes") { ByteView(parts, up, down, protocol, pages) }
                        }
                    }
                    SearchCapturedData { searching = true }
                }
            }
        }
        if (!daily) Actions()
        if (searching) CaptureSearch(listOf(entry), history) { searching = false }
        timeline?.let { controls ->
            TimelineSheet(history, controls, entry, { timeline = null }) {
                if (it.id == entry.id) timeline = null else inspect(it.id)
            }
        }
    }
}

@Composable
private fun EntrySummary(entry: HistoryEntry, source: HistorySource, appLabel: String, info: Doc,
    report: ((ReportSubject) -> Unit)?, history: ActivityRecords, openLibrary: (() -> Unit)?) = with(entry) {
    val daily = source == HistorySource.DAILY
    val ruleDetails = !daily && (info.has("matches") || info.has("stoppedBy"))
    val blockedByRule = status == "blocked" && reason.substringBefore(" · ") == "Rule" && rule.isNotBlank()
    Panel {
        val openReport = report?.takeIf { app.isNotBlank() }
        Line(appLabel, if (daily) dateText(source) else "Started ${dateText()}", leading = { AppIcon(app) },
            onClick = openReport?.let { show -> { show(ReportSubject(HistoryField.APP, app)) } },
            action = if (daily && openReport == null) null else ({
                if (openReport != null)
                    Icon(Icons.Outlined.Assessment, "Network report for $appLabel", tint = MaterialTheme.colorScheme.primary)
                if (!daily) BookmarkAction(entry, history, openLibrary)
            }))
        if (daily) {
            Caption(joinFields(requestCount(count), "$blocked blocked", "$failed failed"))
        } else {
            SelectionContainer {
                Text(if (dns) domain.ifBlank { "Name unavailable" } else ip.ifBlank { "IP unavailable" },
                    style = MaterialTheme.typography.titleMedium)
            }
            device?.let { saved ->
                DetailField("Saved device", joinFields(saved.name, saved.service))
                if (saved.ip != ip) DetailField("Device IP", saved.ip)
            }
            if (dns) DnsOverview(entry, info) else {
                if (domain.isNotBlank()) DetailField(when {
                    inferred -> "Inferred name"
                    observed -> nameSource
                    else -> "Name"
                }, domain)
                if (inferred) HistoryCaption("≈  Likely match from DNS.")
                NetworkOwner(ip)
                DetailField("Protocol", joinFields(applicationProtocol, protocol.uppercase(),
                    if (destPort > 0) "Port $destPort" else ""))
            }
            DetailField("Status", joinFields(statusLabel, historyDuration(duration)), when (status) {
                "blocked", "failed" -> MaterialTheme.colorScheme.error
                "active" -> MaterialTheme.colorScheme.primary
                else -> LocalContentColor.current
            })
            outcomeExplanation(info).takeIf { it.isNotBlank() && !(ruleDetails && blockedByRule) }?.let {
                Text(it, Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodyMedium)
            }
        }
        val route = activityRouteLabel(connection)
        val networkLabel = joinFields(activityNetworkLabel(network), ssid)
        if (route.isNotBlank() || provider.isNotBlank() || networkLabel.isNotBlank()) {
            HorizontalDivider(Modifier.padding(vertical = 6.dp))
            val routeLabel = when {
                daily || dns || status != "failed" || info.has("openMs") -> "Route"
                info.optInt("attempts", -1) == 0 || device?.attempted == false -> "Requested route"
                info.optInt("attempts") > 1 && !info.has("kind") -> "Requested route"
                info.has("tailAttemptMs") || info.optInt("attempts") > 1 -> "Last attempt"
                else -> "Route"
            }
            val path = device?.takeIf { it.pathCount > 1 && it.route.isNotEmpty() }?.route
            DetailField(routeLabel, joinFields(path ?: route, provider.takeUnless { it == route }.orEmpty()))
            DetailField("Network", networkLabel)
        }
        if (ruleDetails) RuleSummary(entry, info, blockedByRule)
        decisionFields(showRule = !ruleDetails, info = info).forEach { (label, value) -> DetailField(label, value) }
        if (status != "blocked") DetailField("Firewall", when (info.text("interactive")) {
            "once" -> "Allowed once"
            "timeout" -> "Allowed after timeout"
            "saved" -> "Saved approval"
            "temporary" -> "Temporary approval"
            "dns" -> "One-time DNS approval"
            else -> ""
        })
        TrafficOverview(entry)
        if (captureRemoved) HistoryCaption("Captured data removed during cleanup.")
        if (sessionOnly) DetailField("History", "Session only")
    }
}

@Composable
private fun RuleSummary(entry: HistoryEntry, info: Doc, blocked: Boolean) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val matches = remember(info) { info.values("matches").ifEmpty { listOf(entry.rule).filter(String::isNotBlank) } }
    val count = info.optInt("matchCount", matches.size)
    val title = when (count) {
        0 -> "Rules"
        1 -> "Rule"
        else -> "Rules ($count)"
    }
    val summary = when {
        blocked -> "Blocked by ${entry.rule}"
        entry.dns && entry.route == LOCAL_ANSWER && info.text("dnsRule").isNotBlank() -> info.text("dnsRule")
        entry.rule.isNotBlank() -> entry.rule
        matches.isNotEmpty() -> matches.first()
        else -> "No matches"
    }
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
        stateDescription = if (expanded) "Expanded" else "Collapsed"
    }.clickable(role = Role.Button) { expanded = !expanded }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HistoryCaption(title, Modifier.weight(0.4f))
        Row(Modifier.weight(0.6f), verticalAlignment = Alignment.CenterVertically) {
            Text(summary, Modifier.weight(1f), color = colors.primary, style = MaterialTheme.typography.bodyMedium)
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = colors.primary)
        }
    }
    if (expanded) {
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = colors.surfaceContainerLowest) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (matches.isNotEmpty()) ScrollList(Modifier.fillMaxWidth().heightIn(max = 320.dp),
                    contentPadding = PaddingValues(end = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(matches.size) { index ->
                        SelectionContainer {
                            Text("${index + 1}. ${matches[index]}", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                if (count > matches.size) HistoryCaption("${count - matches.size} more matches")
                info.ruleStopReason()?.let { HistoryCaption("Skipped later rules · $it") }
            }
        }
    }
}

@Composable
private fun DnsOverview(entry: HistoryEntry, info: Doc) = with(entry) {
    DetailField("Asked for", when (dnsType) {
        "A" -> "IPv4 address (A)"
        "AAAA" -> "IPv6 address (AAAA)"
        "HTTPS" -> "Service details (HTTPS)"
        else -> dnsType
    })
    val response = requireNotNull(dnsResponse)
    val local = info.optBoolean("dnsLocalReply") || status == "blocked"
    val summary = when {
        response == DnsResponse.REFUSED && local -> "Luna Net refused the request (REFUSED)"
        response == DnsResponse.PENDING || response == DnsResponse.UNKNOWN -> response.meaning
        response == DnsResponse.OTHER_ERROR || response == DnsResponse.OTHER_RESPONSE -> response.meaning
        else -> response.description
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.weight(.4f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            DnsResponseIcon(response, surface = MaterialTheme.colorScheme.surfaceContainerLow)
            HistoryCaption("DNS response")
        }
        SelectionContainer(Modifier.weight(.6f)) { Text(summary, style = MaterialTheme.typography.bodyMedium) }
    }
    if (dnsCode.isNotBlank() && dnsCode != response.name) {
        DetailField(if (local) "Luna Net reply" else "Response code", dnsCode)
    }
    DetailField("Addresses", dnsAnswers.joinToString("\n"))
    AddressLocations("Server locations", dnsAnswers)
}

@Composable
private fun TrafficOverview(entry: HistoryEntry) {
    HorizontalDivider(Modifier.padding(vertical = 6.dp))
    FlowRow(Modifier.fillMaxWidth().padding(bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((label, value) in listOf("Total data" to entry.bytes, "Downloaded" to entry.down, "Uploaded" to entry.up)) {
            Column(Modifier.weight(1f).widthIn(min = 84.dp)) {
                HistoryCaption(label)
                SelectionContainer { Text(trafficBytes(value), style = MaterialTheme.typography.titleSmall) }
            }
        }
    }
}

@Composable
private fun RelatedLinks(entry: HistoryEntry, match: DomainMatch?, appLabel: String, daily: Boolean, multipleRules: Boolean,
    related: (HistoryField, String) -> Unit) = with(entry) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        @Composable
        fun link(label: String, field: HistoryField, value: String, description: String = value) {
            if (value.isBlank()) return
            AssistChip(
                onClick = { related(field, value) }, label = { Text(label) },
                modifier = Modifier.semantics { stateDescription = description },
                leadingIcon = if (field == HistoryField.APP) ({ AppIcon(app, 18.dp) }) else null,
            )
        }
        link("Same app", HistoryField.APP, app, appLabel)
        device?.let { saved ->
            link("Same saved device", HistoryField.DEVICE, saved.id, saved.title)
            link("Same saved service", HistoryField.DEVICE_SERVICE, saved.serviceKey, saved.service)
            link("Same device path", HistoryField.DEVICE_PATH, saved.pathKey, saved.pathTitle)
        }
        link("Same IP address", HistoryField.IP, ip)
        if (!daily && !dns) {
            val code = rememberCountry(ip)
            if (code in countryCodes) link("Same country", HistoryField.COUNTRY, code, countryName(code))
        }
        link("Same domain", HistoryField.DOMAIN, domain)
        if (match != null) {
            link("Same service", HistoryField.SERVICE, match.service)
            link("Same company", HistoryField.COMPANY, match.company)
            link("Same category", HistoryField.CATEGORY, match.category.title)
        }
        link("Same route", HistoryField.TUNNEL, connection, activityRouteLabel(connection))
        if (!daily && destPort > 0) link("Port $destPort", HistoryField.PORT, destPort.toString())
        link(if (multipleRules) "Same primary rule" else "Same rule", HistoryField.RULE, rule)
        if (!daily) link("Same protection", HistoryField.PROTECTION, remember(entry) {
            RouteEvidence().value(entry, HistoryField.PROTECTION)
        })
        link("Same filter list", HistoryField.LIST, list)
        link("Same Wi-Fi network", HistoryField.SSID, ssid)
        for (address in dnsAnswers.distinct()) link(address, HistoryField.IP, address)
    }
}

@Composable
private fun SearchCapturedData(open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(colors.surfaceContainerLow)
        .clickable(role = Role.Button, onClick = open).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Search captured data", style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
            Caption("All pages · Sent and received")
        }
        Icon(Icons.AutoMirrored.Outlined.ManageSearch, null, tint = colors.primary)
    }
}

internal fun HistoryEntry.localAnswerDraft(target: String): Doc? {
    if (!dns || route == LOCAL_ANSWER || status != "closed" || dnsResponse != DnsResponse.NOERROR ||
        (dnsType != "A" && dnsType != "AAAA")) return null
    val host = domain.removeSuffix(".").lowercase()
    if (!host.isHostName()) return null
    val addresses = dnsAnswers.distinct()
    if (addresses.size !in 1..8 || addresses.any { localAnswerAddress(it) == null }) return null
    return newRule().change("task" to LOCAL_ANSWER, "route" to "", "dns" to LOCAL_ANSWER,
        "domains" to host, "answer" to addresses.joinToString(), "apps" to target)
}

@Composable
private fun NewRuleActions(entry: HistoryEntry, match: DomainMatch?, onRule: (Doc) -> Unit) = with(entry) {
    var appOnly by rememberSaveable { mutableStateOf(false) }
    val target = if (appOnly) app else ""
    fun draft(block: Boolean, pkg: String = target) =
        newRule().change("apps" to pkg, "route" to if (block) "block" else "default")
    Panel {
        if (app.isNotEmpty() && (ip.isNotEmpty() || domain.isNotEmpty())) {
            Toggle("Only this app", "", appOnly) { appOnly = it }
        }
        if (domain.isNotEmpty()) {
            RuleButtons("domain") { onRule(draft(it).change("name" to domain, "domains" to domain)) }
            remember(entry, target) { entry.localAnswerDraft(target) }?.let { answer ->
                TextButton(onClick = { onRule(answer) }) { Text("Use as local DNS answer") }
            }
        }
        if (!dns) {
            val mapped = device?.takeIf { ip == it.virtual }
            if (mapped != null && mapped.pathCount > 1) Caption("The virtual IP covers all paths to ${mapped.name}.")
            if (ip.isNotEmpty()) RuleButtons(if (mapped == null) "IP" else "virtual IP") {
                onRule(if (mapped == null) draft(it).change("name" to ip, "ips" to ip)
                    else draft(it).forMappedDevice(entry, service = false))
            }
            if (mapped != null && mapped.service.isNotBlank()) RuleButtons("saved service") {
                onRule(draft(it).forMappedDevice(entry, service = true))
            }
            val code = rememberCountry(ip)
            if (code in countryCodes) RuleButtons(countryName(code)) { onRule(draft(it).change("countries" to code)) }
            rememberNetworkOwner(ip)?.let { owner ->
                if (owner.name != "?" || owner.number != "?") {
                    Disclosure("Network operator rules", joinFields(owner.name.takeUnless { it == "?" }.orEmpty(),
                        owner.number.takeUnless { it == "?" }?.let { "AS$it" }.orEmpty())) {
                        if (owner.name != "?") RuleButtons("operator") { onRule(draft(it).change("operators" to owner.name)) }
                        if (owner.number != "?") RuleButtons("AS${owner.number}") { onRule(draft(it).change("asns" to owner.number)) }
                    }
                }
            }
        }
        if (app.isNotEmpty()) {
            RuleButtons("app") { onRule(draft(it, app)) }
        }
        if (match != null) {
            Disclosure("Category and company rules", joinFields(match.category.title, match.company)) {
                RuleButtons(match.category.title) { onRule(draft(it).change("category" to match.category.key)) }
                if (match.companyId.isNotBlank()) RuleButtons(match.company) {
                    onRule(draft(it).change("company" to match.companyId, "companyName" to match.company))
                }
            }
        }
        if (ip.isNotEmpty() && dns && route != LOCAL_ANSWER && reason.substringBefore(" · ") != "Local DNS name") {
            Disclosure("Rules for the DNS address", ip) {
                Caption("Blocking this DNS server can stop other sites from loading.")
                RuleButtons("DNS address") { onRule(draft(it).change("name" to ip, "ips" to ip)) }
            }
        }
    }
}

@Composable
private fun RuleButtons(label: String, action: (Boolean) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { action(true) }) { Text("Block $label") }
        TextButton(onClick = { action(false) }) { Text("Route $label") }
    }
}

@Composable
internal fun DetailField(title: String, value: String, color: Color = LocalContentColor.current) {
    if (value.isEmpty()) return
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HistoryCaption(title, Modifier.weight(0.4f))
        SelectionContainer(Modifier.weight(0.6f)) { Text(value, style = MaterialTheme.typography.bodyMedium, color = color) }
    }
}
