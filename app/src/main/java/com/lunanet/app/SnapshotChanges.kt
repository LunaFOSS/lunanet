package com.lunanet.app

import java.net.URI

internal class SnapshotField(
    val label: String, val before: String = "", val after: String = "",
    val removed: List<String> = emptyList(), val added: List<String> = emptyList(), val apps: Boolean = false,
)

internal enum class SnapshotStatus(val title: String) { ADDED("Added"), REMOVED("Removed"), CHANGED("Changed") }

internal class SnapshotChange(
    val title: String, val kind: String, val profile: String, val status: SnapshotStatus,
    val fields: List<SnapshotField>, val target: RestoreTarget? = null, val icon: RuleIcon? = null,
    val children: String = "",
)

private class Names(
    val profiles: Map<String, String>, val routes: Map<String, String>, val trusted: Map<String, String>,
    val groups: Map<SharedGroup, Map<String, String>> = emptyMap(),
    val budgets: Map<String, String> = emptyMap(),
) {
    constructor(cfg: Doc) : this(cfg.profiles.associate { it.id to it.name }, cfg.lookupChoices(), cfg.rows(TRUSTED).associate { it.id to it.name })

    fun inProfile(profile: Doc?) = if (profile == null) this else Names(profiles, routes, trusted,
        SharedGroup.entries.associateWith { kind -> profile.rows(kind.collection).associate { it.id to it.name } },
        profile.rows(BUDGETS).associate { it.id to it.name })

    fun trafficRoute(id: String) = when {
        id.isEmpty() -> "All routes"
        id == "direct" -> "Direct, including local traffic"
        id.startsWith("group:") -> "Folder · ${id.removePrefix("group:")}"
        else -> route(id)
    }

    fun route(id: String) = when (id) {
        "" -> ""
        "default" -> DEFAULT_CONNECTION_LABEL
        LOCAL_ANSWER -> LOCAL_ANSWER_LABEL
        TAIL_BACKUP -> TAIL_BACKUP_LABEL
        else -> routes[id] ?: "Unavailable"
    }
}

private class Pairing(val before: Doc?, val after: Doc?, val from: Names, val to: Names) {
    val row get() = requireNotNull(after ?: before)
    val both = before != null && after != null
    val fields = mutableListOf<SnapshotField>()

    fun change(title: String, kind: String, profile: String = "", target: RestoreTarget? = null,
        icon: RuleIcon? = null, children: String = ""): SnapshotChange? {
        if (both && fields.isEmpty() && children.isEmpty()) return null
        val status = when {
            before == null -> SnapshotStatus.ADDED
            after == null -> SnapshotStatus.REMOVED
            else -> SnapshotStatus.CHANGED
        }
        return SnapshotChange(title.take(180), kind, profile.take(100), status, fields, target, icon, children)
    }

    // Only format known fields. A raw VPN configuration, subscription URL or
    // unrecognized object must never become a row, search result or tooltip.
    fun value(label: String, key: String, default: String = "", format: Names.(String) -> String = { it }) {
        if (!both && !row.has(key) && default.isEmpty()) return
        val a = before?.text(key, default)
        val b = after?.text(key, default)
        if (a == b || !both && row.text(key, default).isEmpty() && key != "route") return
        val left = a?.let { from.format(it) }.orEmpty().take(500)
        val right = b?.let { to.format(it) }.orEmpty().take(500)
        if (left == right) fields += SnapshotField("$label changed")
        else fields += SnapshotField(label, left, right)
    }

    fun toggle(label: String, key: String, yes: String = "On", no: String = "Off") {
        if (!both && !row.has(key)) return
        val a = before?.optBoolean(key)
        val b = after?.optBoolean(key)
        if (a != b) fields += SnapshotField(label,
            a?.let { if (it) yes else no }.orEmpty(), b?.let { if (it) yes else no }.orEmpty())
    }

    fun members(label: String, key: String, apps: Boolean = false,
        read: Doc.() -> List<String> = { values(key) }, format: Names.(String) -> String = { it },
    ) {
        if (before?.opt(key) == after?.opt(key)) return
        val old = before?.read().orEmpty().toSet()
        val next = after?.read().orEmpty().toSet()
        if (old != next) fields += SnapshotField(label, removed = (old - next).map { from.format(it).take(500) },
            added = (next - old).map { to.format(it).take(500) }, apps = apps)
    }

    fun trustedCondition() {
        value("Trusted network", "trustedNetwork") { trusted[it] ?: "Unavailable" }
        toggle("Trusted network match", "exceptTrustedNetwork", "Outside", "On")
    }

    fun targets() {
        trustedCondition()
        for (kind in SharedGroup.entries) value(kind.title, kind.field) { id ->
            if (id.isEmpty()) "" else groups[kind]?.get(id) ?: "Missing ${kind.noun}"
        }
        toggle("Wi-Fi group match", "exceptNetworkGroup", "Outside", "On")
        value("Network", "network") { activityNetworkLabel(it) }
        value("Wi-Fi name", "ssid")
        value("Protocol", "protocol") { it.uppercase() }
    }

    fun routing(rule: Boolean) {
        value(if (rule) "Action" else "Default connection", "route", if (rule) "" else "block") {
            if (rule && it.isEmpty()) "Keep existing routing rules" else route(it)
        }
        value("Backup connection", "fallback") { route(it).ifEmpty { "Block until available" } }
        value("DNS route", "dns", if (rule) "" else "route") { route(it) }
        value("Custom DNS server", "resolver") { it.resolverLabel() }
        if (rule) {
            value("Download limit", "downloadRate") { it.toLongOrNull()?.let(::bandwidthRateLabel) ?: "Unlimited" }
            value("Upload limit", "uploadRate") { it.toLongOrNull()?.let(::bandwidthRateLabel) ?: "Unlimited" }
            value("Traffic priority", "trafficPriority") { bandwidthPriorities[it].orEmpty() }
            value("Bandwidth route", "bandwidthRoute") { trafficRoute(it) }
            value("DNS answer", "answer")
            toggle("Skip profile DNS backup", "dnsNoFallback")
        } else {
            value("DNS backup", "dnsFallback") { route(it).ifEmpty { "Block until available" } }
            value("Backup DNS server", "backupResolver") { it.resolverLabel() }
            members("Enabled connections", "enabled") { route(it) }
            toggle(TAIL_RULE_TITLE, "tailRoutes")
        }
    }

    fun conditions() {
        for (field in listOf("apps", "domains", "ips", "ports", "exceptDomains")) {
            val title = when (field) {
                "apps" -> "Apps"
                "domains" -> "Website names"
                "ips" -> "IP addresses or ranges"
                "ports" -> "Ports"
                else -> "Website exceptions"
            }
            members(title, field, apps = field == "apps", read = { ruleItems(text(field)) })
        }
        members("Countries", "countries", read = { ruleItems(text("countries")) }) { countryLabel(it) }
        members("Network operators", "operators", read = { operatorNames() })
        members("Network numbers", "asns", read = { networkNumbers() }) { if (it == "?") "Unknown" else "AS$it" }
        value("Domain category", "category") { DomainCategory.find(it)?.title.orEmpty() }
        if (before?.text("companyName").orEmpty() != after?.text("companyName").orEmpty())
            value("Company", "companyName")
        else value("Company", "company")
        value("App activity", "phase") { rulePhases[it].orEmpty() }
        value("App to check", "observedApp")
        value("Last observed activity", "observedPhase") { rulePhases[it].orEmpty() }
        value("Hours", "hours")
        value("Budget exhausted", "budgetId") { if (it.isEmpty()) "" else budgets[it] ?: "Missing budget" }
        val prior = before?.trafficSummary().orEmpty()
        val next = after?.trafficSummary().orEmpty()
        if (prior != next) fields += SnapshotField("App traffic", prior, next)
        targets()
        if (stateConditionFields.any { before?.text(it).orEmpty() != after?.text(it).orEmpty() }) {
            value("Power", "charging") { stateChoice(it, "Charging or full", "Not charging") }
            value("Screen", "screenOn") { stateChoice(it, "On", "Off or dozing") }
            value("Device lock", "locked") { stateChoice(it, "Locked", "Unlocked") }
            value("Network cost", "metered") { stateChoice(it, "Metered", "Unmetered") }
            value("Roaming", "roaming") { stateChoice(it, "Roaming", "Not roaming") }
            value("Minimum battery (%)", "batteryMin")
            value("Maximum battery (%)", "batteryMax")
            value("VPN to check", "tunnelId") { route(it) }
            value("VPN status", "tunnelState") {
                when (it) {
                    "up" -> "Confirmed"
                    "down" -> "Off or unconfirmed"
                    else -> ""
                }
            }
        }
    }
}

private fun stateChoice(value: String, yes: String, no: String) = when (value) {
    "yes" -> yes
    "no" -> no
    else -> "Any"
}

// Inserting a rule shifts every later position. Compare the relative order of
// surviving items so the insertion does not look like dozens of priority edits.
private fun <T : Any> Pairing.collection(
    key: String, ordered: Boolean = false, identity: (Doc) -> String = { it.id },
    difference: Pairing.() -> T?,
): List<T> {
    if (before?.opt(key) === after?.opt(key)) return emptyList()
    val old = before?.rows(key).orEmpty().associateBy(identity)
    val next = after?.rows(key).orEmpty().associateBy(identity)
    fun Set<String>.positions() = withIndex().associate { it.value to it.index + 1 }
    val positions = if (ordered) old.keys.positions() else emptyMap()
    val surviving = if (ordered) old.keys.intersect(next.keys).positions() else emptyMap()
    var rank = 0
    return (next.keys + old.keys).mapIndexedNotNull { index, id ->
        val pair = Pairing(old[id], next[id], from, to)
        if (ordered && pair.both) rank++
        if (ordered && (!pair.both || surviving[id] != rank)) {
            val a = positions[id]?.toString().orEmpty()
            val b = if (id in next) (index + 1).toString() else ""
            pair.fields += if (a == b) SnapshotField("Order relative to other entries changed")
                else SnapshotField("Priority", a, b)
        }
        if (pair.fields.isEmpty() && pair.before === pair.after) null else pair.difference()
    }
}

private fun Pairing.ruleChange(profile: String, profileId: String?): SnapshotChange? {
    toggle("Enabled", "enabled")
    routing(rule = true)
    selectionFields("Server selection", before?.selectionOverride, after?.selectionOverride)
    toggle("Targets", "matchAnyTarget", "Match any", "Match all")
    toggle("Skip filter lists", "bypass")
    value("Stop later rules", "stop") {
        when (it) {
            "match" -> "On match"
            "miss" -> "If a condition fails"
            else -> "Never"
        }
    }
    conditions()
    value("Expires", "expires") { it.toLongOrNull()?.takeIf { time -> time > 0 }?.let(::timestamp) ?: "Never" }
    value("Rule folder", "ruleGroup")
    value("Description", "description")
    value("Icon", "icon") {
        when (val icon = it.customIcon()) {
            is RuleIcon.Symbol -> icon.label
            is RuleIcon.App -> icon.pkg
            null -> "Automatic"
        }
    }
    toggle("Automatic name", "generatedName")
    if (both) value("Rule name", "name")
    val icon = row.text("icon").customIcon() ?: row.text("apps").takeIf { it.isNotEmpty() }
        ?.substringBefore(',')?.substringBefore(' ')?.let { RuleIcon.App(it) }
    return change(row.name.ifEmpty { "Unnamed rule" }, "Rule", profile,
        profileId?.let { RestoreTarget(RestoreKind.RULE, it, row.id) }, icon)
}

private fun Pairing.groupChange(kind: SharedGroup, profile: String, profileId: String?): SnapshotChange? {
    if (both) value("Name", "name")
    when (kind) {
        SharedGroup.APPS -> members("Apps", "apps", apps = true, read = { packages() })
        SharedGroup.NETWORKS -> {
            members("Wi-Fi names", "ssids")
            members("Trusted networks", TRUSTED) { trusted[it] ?: "Unavailable" }
        }
        SharedGroup.DESTINATIONS -> {
            members("Website names", "domains", read = { ruleItems(text("domains")) })
            members("IP addresses or ranges", "ips", read = { ruleItems(text("ips")) })
        }
        SharedGroup.SERVICES -> members("Services", "services", read = {
            rows("services").map { service ->
                val protocol = ruleProtocols[service.text("protocol")].orEmpty()
                joinFields(protocol, service.text("ports").ifEmpty { "All ports" })
            }
        })
        SharedGroup.SCHEDULE -> members("Time windows", "windows", read = {
            rows("windows").map { window ->
                val days = window.days().joinToString { dayNames[it - 1] }
                joinFields(days, window.text("hours").ifEmpty { "All day" })
            }
        })
    }
    return change(row.name, kind.title, profile, profileId?.let { RestoreTarget(RestoreKind.GROUP, it, row.id) })
}

private fun Pairing.budgetChange(profile: String, profileId: String?): SnapshotChange? {
    if (both) value("Name", "name")
    toggle("Enabled", "enabled")
    value("Allowance", "limit") { byteAmountLabel(it.toLong()) }
    fun Doc.schedule() = when (text("period")) {
        "week" -> "Weekly · ${dayNames[optInt("day") - 1]}"
        "month" -> "Monthly · Day ${optInt("day")}"
        else -> "Daily"
    }
    val prior = before?.schedule().orEmpty()
    val next = after?.schedule().orEmpty()
    if (prior != next) fields += SnapshotField("Reset schedule", prior, next)
    value("Warning", "warn") { if (it == "0") "Off" else "$it%" }
    toggle("Block at limit", "block")
    members("Apps", "apps", apps = true, read = { packages() })
    value("App group", "appGroup") { if (it.isEmpty()) "" else groups[SharedGroup.APPS]?.get(it) ?: "Missing group" }
    value("Network", "network") { budgetNetworks[it].orEmpty() }
    value("Connection", "route") { trafficRoute(it) }
    return change(row.name, "Data budget", profile, profileId?.let { RestoreTarget(RestoreKind.BUDGET, it, row.id) })
}

private fun Pairing.dnsExceptionChange(profile: String, profileId: String?): SnapshotChange? {
    value("Check", "kind") { dnsExceptionKinds[it].orEmpty() }
    value("Requested name", "domain")
    value("CNAME target", "alias")
    fun Doc.scope() = text("app").ifEmpty { "All apps" }.take(500)
    if (before?.scope() != after?.scope()) fields += SnapshotField("App", before?.scope().orEmpty(), after?.scope().orEmpty())
    value("Expires", "expires") { if (it == "0") "Never" else timestamp(it.toLong()) }
    return change(row.text("domain"), "DNS exception", profile,
        profileId?.let { RestoreTarget(RestoreKind.DNS_EXCEPTION, it, row.id) })
}

private fun Pairing.listChange(profile: String): SnapshotChange? {
    if (both) value("List name", "name")
    toggle("Enabled", "enabled")
    toggle("Matches", "allow", "Allow through filter lists", "Block")
    value("List contents", "text") { "${it.length} characters" }
    value("Download address", "url") { site ->
        if (site.isBlank()) "" else runCatching { URI(site.take(2048)).host }.getOrNull() ?: "Custom address"
    }
    value("Download through", "via") { route(it) }
    toggle("Update daily", "auto")
    value("Last updated", "updated") { it.toLongOrNull()?.takeIf { time -> time > 0 }?.let(::timestamp) ?: "Never" }
    return change(row.name, "Filter list", profile)
}

private fun Pairing.firewallChanges(profile: String) = buildList {
    value("Unfamiliar traffic", "mode", "off") { firewallModes[it].orEmpty() }
    value("App group", "appGroup") { if (it.isBlank()) "" else groups[SharedGroup.APPS]?.get(it) ?: "Missing group" }
    members("Apps", "apps", apps = true)
    value("Wait for an answer", "timeout", "30") { "$it seconds" }
    value("If you don’t answer", "expiry", "block") { if (it == "allow") "Allow once" else "Block" }
    change("Firewall", "Default settings", profile)?.let { add(it) }
    addAll(collection("watches", identity = { it.text("app") }) {
        value("Unfamiliar traffic", "mode") { firewallModes[it].orEmpty() }
        change(row.text("app"), "App override", profile, icon = RuleIcon.App(row.text("app")))
    })
    addAll(collection("grants") {
        value("Decision", "action") { if (it == "allow") "Allow" else "Block" }
        value("App", "app")
        value("Domain", "domain")
        value("IP address", "ip")
        value("Company", "company")
        value("Operator", "operator")
        value("Network number", "asn")
        value("Port", "port")
        targets()
        val app = row.text("app")
        val title = joinFields(app, row.text("domain"), row.text("ip"), row.text("operator"), row.text("company"))
        change(title.ifEmpty { "Firewall" }, "Saved decision", profile, icon = app.takeIf { it.isNotEmpty() }?.let { RuleIcon.App(it) })
    })
}

private fun Pairing.selectionFields(label: String, a: ServerSelection?, b: ServerSelection?) {
    if (a == b) return
    if (a?.summary != b?.summary) fields += SnapshotField(label, a?.summary.orEmpty(), b?.summary.orEmpty())
    for (id in a?.weights.orEmpty().keys + b?.weights.orEmpty().keys) {
        val left = a?.weights?.get(id) ?: 1
        val right = b?.weights?.get(id) ?: 1
        if (left == right) continue
        val name = if (right == 1) from.route(id) else to.route(id)
        fields += SnapshotField("$label · Weight · $name", left.toString(), right.toString())
    }
}

private fun Pairing.profileChanges(): List<SnapshotChange> {
    val profile = row.name
    val id = row.id.takeIf { both }
    val old = from.inProfile(before)
    val next = to.inProfile(after)
    val section = Pairing(before, after, old, next)
    val children = buildList {
        addAll(section.collection("rules", ordered = true) { ruleChange(profile, id) })
        addAll(section.collection(BUDGETS) { budgetChange(profile, id) })
        for (kind in SharedGroup.entries) {
            addAll(section.collection(kind.collection) { groupChange(kind, profile, id) })
        }
        addAll(section.collection("lists") { listChange(profile) })
        addAll(section.collection(DNS_EXCEPTIONS) { dnsExceptionChange(profile, id) })
        val a = before?.interactive ?: Doc()
        val b = after?.interactive ?: Doc()
        if (a !== b) addAll(Pairing(a, b, old, next).firewallChanges(profile))
        if (before?.opt("customPlan") !== after?.opt("customPlan")) {
            val custom = Pairing(before?.optJSONObject("customPlan"), after?.optJSONObject("customPlan"), old, next)
            custom.routing(rule = false)
            custom.change("Saved custom mode", "Connections", profile)?.let { add(it) }
        }
    }
    if (both) value("Profile name", "name")
    routing(rule = false)
    for ((key, label) in dnsAnswerChecks) {
        if (both || row.has(key)) value("DNS · $label", key, "off") { dnsCheckChoices[it].orEmpty() }
    }
    if (before?.opt(ON_DEMAND) !== after?.opt(ON_DEMAND)) {
        fun Int.idleLabel() = if (this == 0) "Off" else timeoutLabel(this * 60)
        val ids = before?.onDemandIds().orEmpty() + after?.onDemandIds().orEmpty()
        for (vpn in ids.distinct()) {
            val a = before?.savedIdleMinutes(vpn) ?: 0
            val b = after?.savedIdleMinutes(vpn) ?: 0
            val name = if (b == 0) from.route(vpn) else to.route(vpn)
            if (a != b) fields += SnapshotField("On demand · $name", a.idleLabel(), b.idleLabel())
        }
    }
    if (before?.opt("serverSelection") !== after?.opt("serverSelection")) {
        selectionFields("Server selection", before?.serverSelection, after?.serverSelection)
    }
    if (before?.opt(POOL_SELECTIONS) !== after?.opt(POOL_SELECTIONS)) {
        val oldPools = before?.poolSelections.orEmpty()
        val newPools = after?.poolSelections.orEmpty()
        for (pool in oldPools.keys + newPools.keys) {
            selectionFields(poolTitle(pool), oldPools[pool], newPools[pool])
        }
    }
    toggle("Block traffic outside the VPN", "noDirect")
    toggle("Require a known app", "requireOwner")
    toggle("Isolate DNS by app", ISOLATE_DNS)
    toggle("Default connection chosen", "explicitRoute")
    value("Network trigger", "trigger") { activityNetworkLabel(it) }
    value("Wi-Fi trigger", "wifi")
    trustedCondition()
    value("Time trigger", "hours")
    value("Foreground app trigger", "foreground")
    value("Last VPN", "lastVpn") { route(it) }
    members("Last Tailscale networks", "lastTails") { route(it) }
    toggle("Private traffic only", "privateOnly")
    members("Rule folders", "ruleFolders")
    val counts = children.groupingBy { it.kind }.eachCount().entries.joinToString(" · ") { (category, n) ->
        when (category) {
            "Default settings" -> "Firewall settings"
            "Connections" -> "Saved custom mode"
            "DNS exception" -> if (n == 1) "1 DNS exception" else "$n DNS exceptions"
            else -> "$n ${category.replaceFirstChar { it.lowercase() }}${if (n == 1) "" else "s"}"
        }
    }
    val parent = change(profile, "Profile", target = RestoreTarget(RestoreKind.PROFILE, row.id), children = counts)
    return listOfNotNull(parent) + children
}

internal fun snapshotDifferences(before: Doc, after: Doc): List<SnapshotChange> {
    val comparison = Pairing(before, after, Names(before), Names(after))
    return with(comparison) {
        value("Default profile", "selected") { profiles[it] ?: "Unavailable" }
        value("Manual override", "manualProfile") { profiles[it].orEmpty() }
        toggle("Switch automatically", "automatic")
        members("VPN folders", "vpnFolders")
        buildList {
            change("Network setup", "Settings")?.let { add(it) }
            addAll(collection("profiles", ordered = true) { profileChanges() }.flatten())
            addAll(collection(TRUSTED) {
                if (both) value("Name", "name")
                for ((key, label) in trustFields) members(label, key)
                change(row.name, "Trusted network")
            })
            addAll(collection(AUTOMATIONS, ordered = true) {
                if (both) value("Name", "name")
                toggle("Enabled", "enabled")
                value("Action", "action") { automationActions[it].orEmpty() }
                value("Profile", "profileId") { profiles[it] ?: "Any profile" }
                value("Target", "target") { profiles[it] ?: routes[it] ?: "Selected rule" }
                value("Network", "trigger") { triggerNetworks[it].orEmpty() }
                value("Wi-Fi", "wifi")
                trustedCondition()
                value("App", "foreground")
                value("Hours", "hours")
                for ((key, labels) in triggerStates) value(labels.first(), key) {
                    when (it) { "yes" -> labels[1]; "no" -> labels[2]; else -> "Any" }
                }
                value("Start delay", "delay", "0") { timeoutLabel(it.toInt()) }
                value("Closing delay", "hold", "0") { timeoutLabel(it.toInt()) }
                value("Time limit", "duration", "0") { if (it == "0") "Until conditions end" else timeoutLabel(it.toInt()) }
                change(row.name, "Automation")
            })
            addAll(collection("connections") {
                if (both) value("Name", "name")
                value("Folder", "group")
                value("Provider", "provider")
                value("Country or region", "country")
                value("City", "city")
                toggle("Favorite", "favorite")
                value("Endpoint", "endpoint")
                members("Addresses", "addresses")
                members("Allowed IPs", "allowed")
                members("DNS servers", "dns")
                value("Device name", "host")
                value("Exit node", "exit") { if (it.isEmpty()) "Off" else "Selected" }
                if (both && this.before?.text("config") != this.after?.text("config"))
                    fields += SnapshotField("WireGuard configuration changed")
                if (!sameContent(this.before?.opt("hops"), this.after?.opt("hops")))
                    fields += SnapshotField("Hop order",
                        this.before?.values("hops").orEmpty().joinToString(" → ", transform = from::route),
                        this.after?.values("hops").orEmpty().joinToString(" → ", transform = to::route))
                change(row.name, when {
                    row.isTail -> "Tailscale"
                    row.isChain -> "WireGuard chain"
                    else -> "WireGuard"
                })
            })
        }
    }
}
