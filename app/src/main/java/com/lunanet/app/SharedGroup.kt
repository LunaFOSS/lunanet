package com.lunanet.app

import org.json.JSONArray
import java.util.UUID

internal enum class SharedGroup(
    val field: String, val collection: String, val title: String, val plural: String, val hint: String,
) {
    APPS("appGroup", "appGroups", "App group", "App groups", "Apps that share rules, budgets, decisions or Activity filters"),
    DESTINATIONS("destinationGroup", "destinationGroups", "Destination group", "Destination groups", "Websites, IP addresses and ranges"),
    SERVICES("serviceGroup", "serviceGroups", "Service group", "Service groups", "Ports and protocols"),
    NETWORKS("networkGroup", "networkGroups", "Wi-Fi group", "Wi-Fi groups", "Trusted networks or exact Wi-Fi names"),
    SCHEDULE("schedule", "schedules", "Schedule", "Schedules", "Days and times, including overnight hours");

    val noun get() = if (this == SCHEDULE) "schedule" else "group"
    val shortTitle get() = if (this == NETWORKS) title else title.lowercase()

    fun summary(group: Doc, cfg: Doc? = null): String = when (this) {
        APPS -> RuleList.APPS.summary(group.text("apps"))
        DESTINATIONS -> joinFields(RuleList.SITES.summary(group.text("domains")), RuleList.IPS.summary(group.text("ips")))
        NETWORKS -> (group.trustedLabels(cfg) + group.values("ssids")).joinToString(limit = 3)
        SERVICES -> group.rows("services").joinToString(" · ", limit = 3) {
            it.text("protocol").uppercase().ifEmpty { "TCP/UDP" } + " " +
                RuleList.PORTS.summary(it.text("ports")).ifEmpty { "all ports" }
        }
        SCHEDULE -> group.rows("windows").joinToString(" · ", limit = 2) {
            val days = it.days()
            val label = when (days) {
                everyDay -> "Daily"
                weekdays -> "Weekdays"
                else -> days.joinToString(", ") { n -> dayNames.getOrNull(n - 1).orEmpty() }
            }
            "$label ${it.text("hours").ifBlank { "all day" }}"
        }
    }

    fun matches(group: Doc, term: String, cfg: Doc? = null): Boolean = group.name.contains(term, true) || when (this) {
        APPS -> group.text("apps").contains(term, true)
        DESTINATIONS -> group.text("domains").contains(term, true) || group.text("ips").contains(term, true)
        NETWORKS -> (group.trustedLabels(cfg) + group.values("ssids")).any { it.contains(term, true) }
        SERVICES -> group.rows("services").any { it.text("protocol").contains(term, true) || it.text("ports").contains(term, true) }
        SCHEDULE -> summary(group).contains(term, true) || group.rows("windows").any { it.text("hours").contains(term, true) }
    }
}

private fun Doc.trustedLabels(cfg: Doc?) = values(TRUSTED).map { cfg?.trustedName(it) ?: "Trusted network" }

internal val dayNames = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
internal val everyDay = (1..7).toSet()
internal val weekdays = (1..5).toSet()
internal fun Doc.days() = getJSONArray("days").let { a -> List(a.length()) { a.getInt(it) }.toSortedSet() }
internal fun newWindow() = doc("days" to JSONArray(everyDay), "hours" to "")
private val hoursPattern = Regex("([01][0-9]|2[0-3]):[0-5][0-9]-([01][0-9]|2[0-3]):[0-5][0-9]")
internal fun String.validHours() = isEmpty() || matches(hoursPattern) && take(5) != takeLast(5)

internal fun Doc.sharedGroup(kind: SharedGroup, id: String) =
    if (id.isEmpty()) null else rows(kind.collection).firstOrNull { it.id == id }

internal fun Doc.appGroup(id: String) = sharedGroup(SharedGroup.APPS, id)

internal fun Doc.groupLabel(kind: SharedGroup, profile: Doc) = text(kind.field).let { id ->
    if (id.isEmpty()) "" else profile.sharedGroup(kind, id)?.name ?: "Missing ${kind.noun}"
}

internal fun Doc.groupApps(profile: Doc) = profile.appGroup(text("appGroup"))?.packages().orEmpty()
internal fun Doc.selectedPackages(profile: Doc) = (packages() + groupApps(profile)).distinct()

// Generated titles and group renames must use exactly the same tokens.
internal fun Doc.groupPhrase(kind: SharedGroup, name: String): String {
    val prefix = when (kind) {
        SharedGroup.APPS -> "app group"
        SharedGroup.DESTINATIONS -> "group"
        SharedGroup.SERVICES -> "Services"
        SharedGroup.NETWORKS -> if (optBoolean("exceptNetworkGroup")) "Outside" else "On"
        SharedGroup.SCHEDULE -> "During"
    }
    return "$prefix “$name”"
}

internal fun Doc.sharedConditions(profile: Doc) = buildList {
    for (kind in listOf(SharedGroup.SERVICES, SharedGroup.NETWORKS, SharedGroup.SCHEDULE)) {
        val label = groupLabel(kind, profile)
        if (label.isNotEmpty()) add(groupPhrase(kind, label))
    }
}.joinToString(" · ")

internal fun Doc.sharedUses(kind: SharedGroup, id: String): List<Doc> {
    val policy = interactive
    val budgets = if (kind == SharedGroup.APPS) rows(BUDGETS) else emptyList()
    return (rows("rules") + policy.rows("grants") + policy + budgets).filter { it.text(kind.field) == id }
}

internal fun Doc.sharedProblem(kind: SharedGroup, group: Doc): String? {
    if (group.name.isBlank()) return "Enter a name."
    if (rows(kind.collection).any { it.id != group.id && it.name.trim().equals(group.name.trim(), true) })
        return "That name is taken."
    return kind.contentProblem(group)
}

private fun SharedGroup.contentProblem(group: Doc): String? {
    return when (this) {
        SharedGroup.APPS -> if (group.packages().isEmpty()) "Choose at least one app." else null
        SharedGroup.DESTINATIONS -> if (group.text("domains").isBlank() && group.text("ips").isBlank())
            "Add a website or IP address." else null
        SharedGroup.NETWORKS -> {
            val names = group.values("ssids")
            val networks = group.values(TRUSTED)
            when {
                names.isEmpty() && networks.isEmpty() -> "Choose a trusted network or enter a Wi-Fi name."
                names.any { it.isBlank() || it == UNKNOWN_WIFI_NAME || '\n' in it } -> "Enter each Wi-Fi name."
                names.distinct().size != names.size -> "Remove duplicate Wi-Fi names."
                networks.distinct().size != networks.size || networks.any { it.isBlank() } -> "Choose each trusted network once."
                else -> null
            }
        }
        SharedGroup.SERVICES -> {
            val services = group.rows("services")
            when {
                services.isEmpty() -> "Add a service."
                services.any { it.text("protocol") !in ruleProtocols } -> "Choose a protocol."
                services.any { it.text("protocol").isEmpty() && it.text("ports").isBlank() } ->
                    "Enter ports or choose a single protocol."
                services.any { it.text("ports").isNotEmpty() && it.servicePorts() == null } ->
                    "Use ports from 1 to 65535, with the lower port first."
                else -> null
            }
        }
        SharedGroup.SCHEDULE -> {
            val windows = group.rows("windows")
            when {
                windows.isEmpty() -> "Add a time window."
                windows.any { row -> row.days().let { it.isEmpty() || !everyDay.containsAll(it) } } -> "Choose at least one day per window."
                windows.any { !it.text("hours").validHours() } -> "Use two different times, such as 22:00-07:00."
                else -> null
            }
        }
    }
}

// A protocol with no ports deliberately covers every port. Invalid input
// must never become an empty list and quietly broaden that scope.
private fun Doc.servicePorts(): List<IntRange>? {
    val ports = ruleItems(text("ports"))
    if (ports.isEmpty()) return null
    return ports.map { port ->
        val low = port.substringBefore('-').toIntOrNull() ?: return null
        val high = port.substringAfter('-').toIntOrNull() ?: return null
        if (low !in 1..65535 || high !in low..65535) return null
        low..high
    }
}

internal fun Doc.checkSharedGroups() {
    val consumers = rows("rules") + interactive.rows("grants") + interactive + rows(BUDGETS)
    for (kind in SharedGroup.entries) {
        val groups = rows(kind.collection)
        val ids = groups.mapTo(hashSetOf()) { it.id }
        require(ids.size == groups.size && ids.all { UUID.fromString(it).toString() == it })
        val names = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        for (group in groups) {
            require(group.name.isNotBlank() && names.add(group.name.trim()) && kind.contentProblem(group) == null)
        }
        for (row in consumers) require(row.text(kind.field).let { it.isEmpty() || it in ids })
    }
}

internal fun Doc.removeSharedGroup(kind: SharedGroup, id: String): Doc {
    if (sharedUses(kind, id).isNotEmpty()) throw InvalidSettings("Remove references before deleting this ${kind.noun}.")
    return without(kind.collection, id)
}

internal fun Doc.saveSharedGroup(kind: SharedGroup, before: Doc?, group: Doc): Doc {
    if (sharedGroup(kind, group.id) !== before) throw InvalidSettings("This ${kind.noun} changed. Reopen it to edit.")
    sharedProblem(kind, group)?.let { throw InvalidSettings(it) }
    val saved = replace(kind.collection, group)
    if (before == null || before.name == group.name) return saved
    return saved.change("rules" to JSONArray(rows("rules").map { rule ->
        rule.refreshGroupName(kind, before, group)
    }))
}

internal fun Doc.refreshGroupName(kind: SharedGroup, before: Doc, group: Doc): Doc {
    if (text(kind.field) != group.id || !optBoolean("generatedName") || before.name == group.name) return this
    val token = groupPhrase(kind, before.name)
    // An app group can have the same name as the destination group. The
    // destination always comes last in the generated rule title.
    val index = if (kind == SharedGroup.DESTINATIONS) name.lastIndexOf(token) else name.indexOf(token)
    if (index < 0) return this
    return change("name" to name.replaceRange(index, index + token.length, groupPhrase(kind, group.name)))
}

internal fun Doc.sharedReferenceProblem(profile: Doc, cfg: Doc? = null): String? {
    if (text("budgetId").isNotEmpty() && profile.budget(text("budgetId")) == null)
        return "Choose a data budget in this profile or clear the budget condition."
    for (kind in SharedGroup.entries) {
        val id = text(kind.field)
        if (id.isNotEmpty() && profile.sharedGroup(kind, id) == null) return "Choose an available ${kind.shortTitle}."
    }
    if (localAnswer && text("destinationGroup").isNotEmpty() &&
        profile.sharedGroup(SharedGroup.DESTINATIONS, text("destinationGroup"))?.text("domains").isNullOrBlank()) {
        return "Choose a destination group with at least one website name."
    }
    val group = profile.sharedGroup(SharedGroup.NETWORKS, text("networkGroup"))
    val trusted = text("trustedNetwork")
    val onTrusted = trusted.isNotEmpty() && !optBoolean("exceptTrustedNetwork")
    if (onTrusted && text("network") !in listOf("", "wifi")) return "A trusted network can only match on Wi-Fi."
    if (trusted.isNotEmpty() && cfg != null) {
        val saved = cfg.rows(TRUSTED).firstOrNull { it.id == trusted }
            ?: return "Choose an available trusted network."
        val names = saved.values("ssids")
        if (onTrusted && names.isNotEmpty() && text("ssid").isNotEmpty() && text("ssid") !in names)
            return "This Wi-Fi name isn’t part of the trusted network."
    }
    if (group != null) {
        val outside = optBoolean("exceptNetworkGroup")
        if (!outside && text("network") !in listOf("", "wifi")) return "A Wi-Fi group can only match on Wi-Fi."
        val names = group.values("ssids")
        val networks = group.values(TRUSTED)
        if (text("ssid").isNotEmpty() && (text("ssid") in names) == outside && (outside || networks.isEmpty()))
            return "The Wi-Fi name and group can’t match together."
        if (trusted in networks && onTrusted == outside && (outside || names.isEmpty() && networks.size == 1))
            return "The trusted network and Wi-Fi group can’t match together."
    }
    val services = profile.sharedGroup(SharedGroup.SERVICES, text("serviceGroup"))
    return if (services == null) null else serviceProblem(services)
}

internal fun Doc.serviceProblem(services: Doc): String? {
    val protocol = text("protocol")
    val candidates = services.rows("services").filter {
        protocol.isEmpty() || it.text("protocol").isEmpty() || it.text("protocol") == protocol
    }
    if (candidates.isEmpty()) return "The selected protocol isn’t in this service group."
    val ports = servicePorts() ?: optInt("port").takeIf { it > 0 }?.let { listOf(it..it) }
    if (ports != null && candidates.none { service ->
        service.text("ports").isEmpty() || service.servicePorts().orEmpty().any { a ->
            ports.any { b -> a.first <= b.last && b.first <= a.last }
        }
    }) return "The selected ports and protocol can’t match this service group."
    return null
}
