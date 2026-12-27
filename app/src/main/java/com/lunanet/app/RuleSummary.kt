package com.lunanet.app

internal fun Doc.ruleStopSummary() = when (text("stop")) {
    "match" -> "Skip later rules on match"
    "miss" -> "Skip later rules if a condition fails"
    else -> ""
}

private fun Doc.ruleAction(rule: Doc) = when (val target = rule.text("route")) {
    "" -> "Change DNS only"
    "default" -> "Use the default connection"
    "direct" -> "Use internet without VPN"
    "block" -> "Block"
    "lan" -> "Allow local network only"
    else -> "Use ${routeName(target)}"
}

internal fun Doc.ruleConditions(profile: Doc, cfg: Doc): String = buildList {
    if (text("ports").isNotBlank()) {
        val ports = ruleItems(text("ports"))
        add(if (ports.size > 2) "${ports.size} port entries" else "Ports ${ports.joinToString()}")
    }
    if (text("protocol").isNotBlank()) add(text("protocol").uppercase())
    if (text("network").isNotBlank()) add(ruleNetworks[text("network")] ?: text("network"))
    if (text("ssid").isNotEmpty()) add(text("ssid"))
    if (text("phase").isNotBlank()) add(rulePhases[text("phase")] ?: text("phase"))
    if (text("hours").isNotBlank()) add(text("hours"))
    sharedConditions(profile).takeIf { it.isNotEmpty() }?.let(::add)
    stateConditionSummary(cfg).takeIf { it.isNotEmpty() }?.let(::add)
}.joinToString(" · ")

internal fun Doc.dnsSummary(cfg: Doc): String {
    val resolver = text("resolver")
    val route = text("dns")
    if (route.isBlank() && resolver.isBlank()) return ""
    val path = cfg.lookupChoices()[route.ifBlank { "route" }] ?: "Unavailable"
    return joinFields("DNS", resolver, path)
}

private fun Doc.destinations(profile: Doc): String = listOfNotNull(
    RuleList.SITES.summary(text("domains")), RuleList.IPS.summary(text("ips")),
    profile.sharedGroup(SharedGroup.DESTINATIONS, text("destinationGroup"))?.let { groupPhrase(SharedGroup.DESTINATIONS, it.name) },
).filter(String::isNotBlank).joinToString(if (optBoolean("matchAnyTarget")) " or " else " and ")

internal fun Doc.rulePreview(rule: Doc, appNames: String, p: Doc): String {
    val destination = rule.destinations(p)
    val from = rule.appTargets(appNames, p).ifBlank { "all apps" }
    val base = when {
        destination.isBlank() -> "connections from $from"
        rule.optBoolean("matchAnyTarget") && (appNames.isNotBlank() || rule.text("appGroup").isNotBlank()) ->
            "connections from $from or from any app to $destination"
        else -> "connections from $from to $destination"
    }
    val scope = joinFields(listOf(rule.domainScope(), rule.countryScope()).filter(String::isNotEmpty).joinToString(" in "),
        rule.operatorScope())
    val traffic = when {
        scope.isEmpty() -> base
        destination.isBlank() -> "$base to $scope"
        else -> "$base, limited to $scope"
    }
    return when (val route = rule.text("route")) {
        "block" -> "Block $traffic."
        "direct", "lan" -> {
            val backup = tailBackupName(route, rule.text("fallback"))
            when {
                p.optBoolean("noDirect") -> "This profile blocks $traffic because traffic outside the VPN is off."
                backup != null && route == "lan" -> "Allow only local $traffic, with $backup as backup."
                backup != null -> "Send $traffic directly when possible, otherwise via $backup."
                route == "direct" -> "Send $traffic outside the VPN."
                else -> "Allow $traffic only on the local network."
            }
        }
        "default" -> "Use the default connection for $traffic."
        "" -> "Change only DNS lookups for $traffic."
        else -> "Use ${routeName(route)} for $traffic."
    }
}

internal fun Doc.appTargets(appNames: String, profile: Doc): String {
    val group = groupLabel(SharedGroup.APPS, profile)
    if (group.isEmpty()) return appNames
    return listOf(groupPhrase(SharedGroup.APPS, group), appNames).filter(String::isNotBlank).joinToString(" or ")
}

internal fun Doc.ruleName(cfg: Doc, appNames: String, profile: Doc): String {
    val lists = listOf(appTargets(appNames, profile), destinations(profile)).filter(String::isNotBlank)
        .joinToString(if (optBoolean("matchAnyTarget")) " or " else " to ")
    val target = listOf(lists, domainScope(), countryScope(), operatorScope()).filter(String::isNotBlank).joinToString(" · ")
    return if (text("route") == "block" && target.isNotBlank()) "Block $target"
    else "${cfg.ruleAction(this)} · ${target.ifBlank { ruleConditions(profile, cfg).ifBlank { "All apps and destinations" } }}"
}
