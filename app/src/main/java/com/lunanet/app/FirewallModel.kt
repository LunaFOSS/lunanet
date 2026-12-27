package com.lunanet.app

import org.json.JSONArray

internal val Doc.interactive: Doc get() = optJSONObject("interactive") ?: Doc()
internal fun Doc.withInteractive(value: Doc) = change("interactive" to value)

internal val Doc.asksForTraffic: Boolean get() = text("mode") == "ask" || rows("watches").any { it.text("mode") == "ask" }

internal fun Doc.watchMode(pkg: String) = rows("watches").lastOrNull { it.text("app") == pkg }?.text("mode").orEmpty()

internal fun Doc.watchedApps(): Set<String> {
    val policy = interactive
    return policy.values("apps").toSet() + policy.groupApps(this)
}

internal fun Doc.appliesToApp(profile: Doc, pkg: String) = when {
    text("appGroup").isNotEmpty() -> pkg in groupApps(profile)
    else -> text("app").let { it.isEmpty() || it == pkg }
}

internal fun Doc.withWatch(pkg: String, mode: String): Doc {
    val watches = rows("watches").filterNot { it.text("app") == pkg }.toMutableList()
    if (mode.isNotEmpty()) watches += doc("app" to pkg, "mode" to mode)
    return change("watches" to JSONArray(watches))
}

internal fun Doc.editFirewall(profile: Doc, edit: (Doc) -> Doc): Doc = updateProfile(profile.id) { current ->
    if (current !== profile) throw InvalidSettings("This profile changed. Reopen the firewall and try again.")
    current.withInteractive(edit(current.interactive))
}

// Only intentional constraints may cross from a request into a persistent decision.
internal val firewallKeys = listOf("app", "domain", "ip", "company", "operator", "asn",
    "network", "ssid", "protocol", "port", "exceptNetworkGroup", "trustedNetwork", "exceptTrustedNetwork") +
    SharedGroup.entries.map { it.field }

internal fun Doc.firewallScope() = Doc().also { scope ->
    for (key in firewallKeys) {
        val value = text(key).trim()
        if (value.isEmpty()) continue
        if (key == "exceptNetworkGroup" || key == "exceptTrustedNetwork") {
            val target = if (key == "exceptNetworkGroup") "networkGroup" else "trustedNetwork"
            if (optBoolean(key) && text(target).isNotEmpty()) scope.put(key, true)
        } else if (key == "domain" || key == "ip") {
            val host = parseLookupTarget(value)
            if (host == null || host.reverse != (key == "ip")) throw InvalidSettings(
                if (key == "ip") "Enter one IP address." else "Enter an exact website name.")
            scope.put(key, host.value)
        } else if (key == "port") {
            val port = value.toIntOrNull()?.takeIf { it in 1..65535 } ?: throw InvalidSettings("Enter a port from 1 to 65535.")
            scope.put(key, port)
        } else scope.put(key, if (key == "ssid") text(key) else value)
    }
    if (scope.has("app") && scope.has("appGroup")) throw InvalidSettings("Choose one app or an app group.")
    if (!scope.hasFirewallTarget()) throw InvalidSettings("Choose an app, destination or network.")
}

private val accessTargets = firewallKeys - setOf("port", "protocol", "serviceGroup", "schedule", "exceptNetworkGroup", "exceptTrustedNetwork")
internal fun Doc.hasFirewallTarget() = accessTargets.any { text(it).isNotBlank() }

// Use the readings captured with the request. Opening Luna can change
// visibility of Wi-Fi information after the request was made.
internal fun Doc.requestOnTrusted(id: String): Boolean? = when (optJSONObject("trusted")?.text(id)) {
    "match" -> true.takeIf { text("network") == "wifi" }
    "away" -> false
    else -> null
}

internal fun Doc.requestOnGroup(group: Doc): Boolean? {
    val names = group.values("ssids")
    val ssid = text("ssid")
    var unknown = names.isNotEmpty() && when (text("network")) {
        "wifi" -> ssid.isEmpty() || ssid == UNKNOWN_WIFI_NAME
        "mobile", "ethernet", "other" -> false
        else -> true
    }
    if (text("network") == "wifi" && ssid in names) return true
    for (id in group.values(TRUSTED)) when (requestOnTrusted(id)) {
        true -> return true
        null -> unknown = true
        false -> Unit
    }
    return if (unknown) null else false
}

private fun Boolean.networkLabel(name: String) = if (this) "On “$name”" else "Outside “$name”"

internal fun Doc.requestTrustedNetworks(cfg: Doc): Map<String, String> = buildMap {
    for (network in cfg.rows(TRUSTED)) {
        val on = requestOnTrusted(network.id) ?: continue
        put(network.id, on.networkLabel(network.name))
    }
}

// A remembered decision must cover the waiting request. Offer only the
// applicable side of each Wi-Fi group, including on mobile data.
internal fun Doc.requestGroups(profile: Doc, kind: SharedGroup): Map<String, String> = buildMap {
    for (group in profile.rows(kind.collection)) {
        val name = when (kind) {
            SharedGroup.APPS -> if (text("app").ifEmpty { "?" } in group.packages()) group.name else continue
            SharedGroup.NETWORKS -> requestOnGroup(group)?.networkLabel(group.name) ?: continue
            SharedGroup.SERVICES -> if (serviceProblem(group) == null) group.name else continue
            else -> group.name
        }
        put(group.id, name)
    }
}

internal fun Doc.requestScope(): Doc {
    val domain = text("domain")
    return doc("app" to text("app").ifEmpty { "?" },
        "domain" to domain.ifEmpty { null }, "ip" to text("ip").takeIf { domain.isEmpty() && it.isNotBlank() })
}

internal fun Doc.withGrant(scope: Doc, action: String, id: String): Doc {
    val grant = scope.firewallScope().change("id" to id, "action" to action)
    val duplicate = rows("grants").firstOrNull { other ->
        other.id != id && firewallKeys.all { key -> grant.text(key) == other.text(key) }
    }
    if (duplicate != null) throw InvalidSettings("This scope already has a saved decision. Edit it in Saved decisions.")
    return replace("grants", grant)
}

internal fun Doc.firewallDestination(profile: Doc, companyName: String = text("company")): String =
    joinFields(text("domain"), text("ip"), companyName, text("operator"),
        text("asn").let { if (it.isEmpty()) "" else "AS$it" },
        groupLabel(SharedGroup.DESTINATIONS, profile))
        .ifEmpty { "All destinations" }

internal fun Doc.firewallConditions(profile: Doc, cfg: Doc?): String = joinFields(
    activityNetworkLabel(text("network")), text("ssid"), trustedCondition(cfg), text("protocol").uppercase(),
    text("port").let { if (it.isBlank() || it == "0") "" else "Port $it" },
    sharedConditions(profile))

internal fun Doc.firewallRoute(cfg: Doc?): String {
    val route = text("planned").ifBlank { text("route") }
    val tunnel = text("tunnel")
    val name = when {
        route.directRoute || route == "block" -> activityRouteLabel(route)
        tunnel.isNotBlank() && tunnel != route -> tunnel
        else -> cfg?.connection(route)?.name ?: activityRouteLabel(route)
    }
    return joinFields(name, text("provider").takeUnless { it == name }.orEmpty()).ifBlank { "Profile default" }
}

internal fun Doc.firewallTarget(): String = joinFields(text("domain"), text("ip"), text("otherName"))

internal fun Doc.firewallService(): String = joinFields(if (optBoolean("dns")) "DNS" else "",
    listOf(text("protocol").uppercase(), text("port")).filter { it.isNotEmpty() }.joinToString(" "))

internal fun Doc.firewallCountdown(now: Long): Int =
    ((optLong("expires") - now + 999) / 1000).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
