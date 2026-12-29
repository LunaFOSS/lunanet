package com.lunanet.app

import org.json.JSONArray

internal val String.isServerPool get() = startsWith("provider:") || startsWith("group:")

// Only WireGuard connections participate in provider and group selection.
internal fun Doc.matchesConnection(route: String): Boolean = when {
    route.isBlank() -> false
    route == id -> true
    route == TAIL_BACKUP -> isTail
    !isVpn -> false
    route.startsWith("provider:") -> text("provider").isNotBlank() && route == "provider:" + text("provider")
    route.startsWith("group:") -> text("group").isNotBlank() && route == "group:" + text("group")
    else -> false
}

private class ConnectionUse(p: Doc, c: Doc) {
    val default = c.matchesConnection(p.internet)
    val privateDevices = c.isTail && p.optBoolean("tailRoutes")
    val dns = c.matchesConnection(p.text("dns"))
    val backup = c.matchesConnection(p.text("fallback"))
    val dnsBackup = c.matchesConnection(p.text("dnsFallback"))
    val updates = p.rows("lists").any {
        it.optBoolean("enabled") && it.text("via") == c.id && it.text("url").startsWith("https://")
    }
    private val now = System.currentTimeMillis()
    val budgets = p.rows(BUDGETS).count { it.optBoolean("enabled") && c.matchesConnection(it.text("route")) }
    private val activeRules = p.rows("rules").filter { rule ->
        val expiry = rule.optLong("expires")
        rule.optBoolean("enabled") && (expiry == 0L || expiry > now)
    }
    val bandwidth = activeRules.any { c.matchesConnection(it.text("bandwidthRoute")) }
    val rules = activeRules.filter { rule ->
        c.matchesConnection(rule.text("route")) || c.matchesConnection(rule.text("dns")) ||
            c.matchesConnection(rule.text("fallback")) || c.id == rule.text("tunnelId")
    }
    val ruleCount get() = if (rules.size == 1) "1 rule" else "${rules.size} rules"
}

internal fun Doc.connectionUse(p: Doc, c: Doc): String = with(ConnectionUse(p, c)) {
    buildList {
        if (default) add(if (p.internet == c.id) "Default" else "Default group")
        if (isWireHop(c.id)) add("Chain hop")
        if (privateDevices) add("Private devices")
        if (hasDeviceOn(c.id)) add("Saved devices")
        if (c.isTail && hasWakeRelayOn(c.id)) add("Wake-on-LAN")
        if (dns) add("DNS")
        if (backup) add("Backup")
        if (dnsBackup) add("DNS backup")
        if (rules.isNotEmpty()) add(ruleCount)
        if (bandwidth) add("Bandwidth controls")
        if (budgets > 0) add(if (budgets == 1) "1 budget" else "$budgets budgets")
        if (updates) add("List updates")
    }.joinToString(" · ")
}

internal fun Doc.disconnectWarning(p: Doc, c: Doc, running: Boolean): String? {
    val use = ConnectionUse(p, c)
    val remaining = p.activeIds.toSet() - c.id
    val alternatives = connections.filter { it.id in remaining }
    fun available(route: String) = when (route) {
        "direct", "lan" -> !p.optBoolean("noDirect")
        "", "block" -> false
        else -> alternatives.any { it.matchesConnection(route) }
    }
    val lostDefault = use.default && !available(p.internet)
    val dns = p.text("dns", "route")
    val fallback = p.text("fallback")
    val dnsFallback = p.text("dnsFallback")
    val effects = buildList {
        if (rows("protections").any { it.optBoolean("enabled") && it.text("requirement") == c.id })
            add("Global protections that require this network will keep matching traffic blocked while it’s off.")
        if (isWireHop(c.id))
            add("This VPN can still start as a hop in a WireGuard chain. Turning it off only disables it as a separate route.")
        if (use.default) add(when {
            !lostDefault -> "Luna will try another selected server in the default group."
            !available(fallback) -> "Internet access will be blocked unless a rule allows it."
            fallback == "direct" -> "Apps using the default connection may go online without a VPN."
            fallback == "lan" -> "The backup only allows local traffic outside the VPN."
            else -> "Apps using the default connection will try ${routeName(fallback)}."
        })
        if (hasDeviceOn(c.id)) add("Saved devices need another path while this network is off.")
        else if (use.privateDevices) add("Private devices on ${c.name} may become unreachable.")
        if (c.isTail && hasWakeRelayOn(c.id)) add("Wake-on-LAN relays on this network will be unavailable.")
        // DNS has its own fallback even when it follows the default connection.
        val followsDefault = dns == "route" && lostDefault
        val magic = c.isTail && p.text("resolver").isEmpty()
        val ruleDnsBackup = available(dnsFallback) && use.rules.any { rule ->
            if (rule.optBoolean("dnsNoFallback") || rule.localAnswer) return@any false
            val inheritsDns = rule.text("dns").isEmpty() && rule.text("resolver").isEmpty()
            val lookup = if (inheritsDns) dns else rule.text("dns").ifBlank { "route" }
            val target = if (lookup == "route") rule.text("route") else lookup
            val ruleMagic = if (inheritsDns) magic else c.isTail && rule.text("resolver").isEmpty()
            !ruleMagic && c.matchesConnection(target) && !available(target)
        }
        if (use.dns || ruleDnsBackup || followsDefault && (available(fallback) || available(dnsFallback))) add(when {
            use.dns && available(dns) && !ruleDnsBackup -> "DNS lookups can use another selected server in the group."
            magic && !ruleDnsBackup -> "MagicDNS lookups on this network will fail."
            !available(dnsFallback) -> "DNS lookups using this connection may fail."
            dnsFallback == "direct" || dnsFallback == "lan" -> "DNS lookups may go outside the VPN."
            else -> "DNS lookups will try ${routeName(dnsFallback)}."
        })
        if (use.backup || use.dnsBackup) add("This connection won’t be available as a backup.")
        if (use.rules.isNotEmpty()) {
            val direct = !p.optBoolean("noDirect") && use.rules.any {
                c.matchesConnection(it.text("route")) && directRuleBackup(p, it) != null
            }
            val effect = if (direct) "Some traffic may go outside the VPN."
                else "Affected traffic may stop or use a backup."
            add("${use.ruleCount} ${if (use.rules.size == 1) "uses" else "use"} this connection. $effect")
        }
        if (use.updates) add("Filter lists using this connection won’t update.")
    }
    if (effects.isEmpty()) return null
    return effects.joinToString(" ", postfix = if (running) "" else " This applies the next time Luna Net starts.")
}

internal fun Doc.removalDetails(profile: Doc, c: Doc, disconnect: Boolean, signingIn: Boolean): String {
    val action = when {
        signingIn -> "Cancel sign-in and remove this network"
        disconnect -> "Disconnect and remove this ${if (c.isTail) "network" else "VPN"}"
        else -> "Remove this ${if (c.isTail) "network" else "VPN"}"
    }
    val scope = if (profiles.size > 1) "from all profiles" else "from Luna Net"
    val data = if (c.isChain) "The individual VPNs will stay in your library."
        else if (c.isTail) "This deletes its Tailscale sign-in from this phone."
        else "Saved configuration snapshots and backups can still contain its WireGuard keys."
    val impact = if (c.id in profile.activeIds) disconnectWarning(profile, c, running = disconnect) else null
    val status = profiles.any { p -> p.rows("rules").any { it.text("tunnelId") == c.id } }
    val bandwidth = profiles.any { p -> p.rows("rules").any { it.text("bandwidthRoute") == c.id } }
    val budget = profiles.any { p -> p.rows(BUDGETS).any { it.text("route") == c.id } }
    return listOfNotNull("$action $scope? $data", impact,
        if (impact == null && hasDeviceOn(c.id))
            "Saved devices lose this path. Devices with no other path stay blocked." else null,
        if (impact == null && c.isTail && hasWakeRelayOn(c.id))
            "Choose a new relay in the affected devices’ Wake-on-LAN settings." else null,
        if (rows("protections").any { it.text("requirement") == c.id })
            "Global protections keep this requirement. Choose a replacement in Rules → Firewall → Global protections." else null,
        if (status) "Rules that check its status will block matching traffic until you change or remove the condition." else null,
        if (bandwidth) "Bandwidth controls for this connection will stop applying. Choose a replacement in Rules." else null,
        if (budget) "Data budgets for this connection will stop counting new traffic. Choose a replacement in the budget settings." else null,
        if (impact == null && profiles.any { c.matchesConnection(it.internet) || it.refersTo(c) })
            "Routes that need it will use their configured backup or block traffic." else null
    ).joinToString("\n\n")
}

// Never replace an unavailable route with direct access. Keep rule, DNS and
// fallback targets so the engine continues enforcing the user's failure policy.
internal fun Doc.removeConnection(c: Doc): Doc {
    if (connection(c.id) !== c) throw InvalidSettings("This entry changed. Reopen it and try again.")
    wireRemovalProblem(c.id)?.let { throw InvalidSettings(it) }
    val updated = profiles.map { p ->
        var next = if (c.id in p.activeIds) p.toggleLink(c.id, false) else p
        p.optJSONObject("customPlan")?.takeIf { c.id in it.activeIds }?.let {
            next = next.change("customPlan" to it.toggleLink(c.id, false))
        }
        if (p.text("lastVpn") == c.id) next = next.change("lastVpn" to null)
        if (c.id in p.values("lastTails")) next = next.change("lastTails" to JSONArray(p.values("lastTails") - c.id))
        next.withIdleMinutes(c.id, 0)
    }
    return without("connections", c.id).change("profiles" to JSONArray(updated)).pruneServerWeights()
}
