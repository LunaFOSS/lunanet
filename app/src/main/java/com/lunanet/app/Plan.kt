package com.lunanet.app

internal val Doc.isTail get() = text("kind") == "tail"
internal val Doc.isVpn get() = text("kind") == "wg"
internal val Doc.internet get() = text("route", "block")

internal fun Doc.connection(id: String) = connections.firstOrNull { it.id == id }
internal fun List<Doc>.status(id: String) = firstOrNull { it.text("ID") == id }
internal fun Doc.canCarryInternet(): Boolean {
    val allowed = values("allowed")
    // IPv6-only and split routes still work as explicit choices.
    return values("addresses").any { ':' !in it } && ("0.0.0.0/0" in allowed ||
        ("0.0.0.0/1" in allowed && "128.0.0.0/1" in allowed))
}
internal fun Doc.hasProviderDns() = values("dns").any { ip ->
    values("addresses").any { (':' in it) == (':' in ip) }
}
internal val Doc.readyForQuickConnect get() = isVpn && canCarryInternet() && hasProviderDns()
internal fun Doc.untouched() = awaitingMode() && rows("rules").isEmpty() && rows("lists").isEmpty() && rows(BUDGETS).isEmpty()

internal fun Doc.afterImport(p: Doc, added: List<Doc>, stopped: Boolean): Doc {
    val next = change("connections" to org.json.JSONArray(connections + added))
    val first = added.singleOrNull() ?: return next
    if (!stopped || optBoolean("automatic") || profiles.size != 1 || connections.isNotEmpty() || !p.untouched() || !first.readyForQuickConnect) return next
    return next.withProfile(p.toggleLink(first.id, true).change("route" to first.id))
}

internal fun Doc.refersTo(c: Doc): Boolean {
    return listOf("dns", "fallback", "dnsFallback").any { c.matchesConnection(text(it)) } ||
        rows("rules").any { r -> listOf("route", "dns", "fallback", "tunnelId").any { c.matchesConnection(r.text(it)) } } ||
        rows("lists").any { c.matchesConnection(it.text("via")) }
}

internal fun Doc.withDefault(route: String): Doc = change(
    "route" to route, "explicitRoute" to true,
    "fallback" to text("fallback").takeUnless { route == "block" || it == route }.orEmpty(),
)

internal fun Doc.hasDeviceOn(route: String) = rows("devices").any { device ->
    device.devicePaths().any { it.text("route") == route }
}

internal fun Doc.hasWakeRelayOn(route: String) = rows("devices").any { it.optJSONObject("wake")?.text("route") == route }

internal fun Doc.canRelease(profile: Doc, previous: Doc) =
    previous.isVpn && !previous.matchesConnection(profile.internet) && !profile.refersTo(previous) && !hasDeviceOn(previous.id)

internal fun Doc.chooseServer(profileId: String, server: String, keepPrevious: Boolean): Doc {
    val c = connection(server) ?: throw InvalidSettings("That connection has been removed.")
    return replace("connections", c.change("recent" to System.currentTimeMillis())).updateProfile(profileId) { old ->
        val previous = connection(old.internet)
        val next = old.toggleLink(server, true).withDefault(server)
        if (!keepPrevious && previous != null && canRelease(next, previous)) next.toggleLink(previous.id, false)
        else next
    }
}

internal fun Doc.hasSelectedServer(p: Doc, route: String): Boolean {
    val ids = p.activeIds.toSet()
    return connections.any { it.id in ids && it.matchesConnection(route) }
}

internal fun Doc.routeWithStartup(profile: Doc, id: String): String {
    val path = connection(id)?.takeIf { it.isChain }?.let { wireServerLabel(it) } ?: routeName(id)
    return if (profile.onDemandMinutes(id) > 0) "$path · On demand" else path
}

internal fun Doc.defaultFailure(p: Doc): String = when (val backup = p.text("fallback")) {
    "", "block" -> "Block affected traffic"
    "direct", "lan" -> when {
        p.optBoolean("noDirect") -> "Block affected traffic"
        backup == "direct" -> "Use regular internet without a VPN"
        else -> "Allow local traffic only"
    }
    else -> if (hasSelectedServer(p, backup)) "Try ${routeWithStartup(p, backup)}" else "Block affected traffic · Backup off"
}

internal fun Doc.defaultDescription(p: Doc, includeFailure: Boolean = true): String {
    if (p.awaitingMode()) return "Choose a connection"
    if (p.internet in listOf("block", "direct", "lan")) return routeDescription(p)
    val c = connection(p.internet)
    if (!hasSelectedServer(p, p.internet)) {
        val label = if (c != null) "${c.name} is off" else "${routeName(p.internet)} · No servers on"
        return if (includeFailure) "$label · ${defaultFailure(p)}" else label
    }
    return if (c?.isVpn == true) wireServerLabel(c) else routeDescription(p)
}

internal fun Doc.routeDescription(p: Doc): String = when (val route = p.internet) {
    "direct" -> if (p.optBoolean("noDirect")) "Blocked by Extra protection" else "Your regular internet connection"
    "lan" -> if (p.optBoolean("noDirect")) "Blocked by Extra protection" else "Local network only"
    "block" -> "Blocked unless a rule allows it"
    else -> connection(route)?.let { c ->
        when {
            route !in p.activeIds -> "${c.name} is turned off"
            c.isTail && c.text("exit").isEmpty() -> "${c.name} devices only"
            else -> c.name
        }
    } ?: routeName(route)
}

internal fun Doc.dnsDescription(p: Doc): String {
    val dns = p.text("dns", "route")
    val id = if (dns == "route") p.internet else dns
    val c = connection(id)
    return when {
        id == "block" && usesMagicDns(p) -> "Tailscale device names only"
        id == "block" -> "Only where a rule allows it"
        p.text("resolver").isNotBlank() -> p.text("resolver").resolverLabel()
        id == "direct" || id == "lan" -> "Your network’s DNS servers"
        c?.isTail == true -> "Tailscale device names"
        c?.isVpn == true -> if (c.values("dns").isEmpty()) "No DNS server in this file" else "Provided by ${c.text("provider").ifBlank { c.name }}"
        else -> if (dns == "route") "Same as your internet connection" else routeName(id)
    }
}

internal fun Doc.planWarning(p: Doc): String? {
    val c = connection(p.internet)
    val dns = p.text("dns", "route").let { if (it == "route") p.internet else it }
    val resolver = connection(dns)
    return when {
        p.internet in listOf("direct", "lan") && p.optBoolean("noDirect") ->
            "Traffic outside the VPN is blocked. Choose a VPN or review Network → Extra protection."
        p.internet == "block" -> if (p.activeIds.any { connection(it)?.isTail == true } && p.optBoolean("tailRoutes"))
            "Only Tailscale traffic and exceptions are allowed."
            else "Internet blocked unless a rule allows it."
        p.internet == "lan" -> "Only local traffic and exceptions are allowed."
        c != null && c.id !in p.activeIds -> "${c.name} is off. Turn it on in Network or choose another server."
        c == null && p.internet != "direct" && !hasSelectedServer(p, p.internet) -> "No matching server. Choose one in Network."
        c?.isTail == true && c.text("exit").isBlank() ->
            "No Tailscale exit node. Most internet traffic will be blocked."
        c?.isVpn == true && !c.canCarryInternet() ->
            "This VPN only covers some addresses. Some sites may not load."
        dns == "block" -> "DNS is blocked. Most sites and apps won’t work."
        dns in listOf("direct", "lan") && p.optBoolean("noDirect") ->
            "Direct DNS is blocked. Choose another connection in Network → DNS."
        !dns.directRoute && resolver == null && !hasSelectedServer(p, dns) -> "DNS connection unavailable. Check Network → DNS."
        resolver != null && resolver.id !in p.activeIds -> "DNS connection is off. Check Network → DNS."
        resolver?.isVpn == true && resolver.values("dns").isEmpty() && p.text("resolver").isEmpty() ->
            "No DNS server. Choose one in Network → DNS."
        resolver?.isVpn == true && !resolver.hasProviderDns() && p.text("resolver").isEmpty() ->
            "DNS and VPN use different IP versions. Open Network → DNS."
        resolver?.isTail == true && p.text("resolver").isEmpty() ->
            "Tailscale only resolves device names. Choose a resolver for public sites in Network → DNS."
        p.internet == "direct" && p.activeIds.any { connection(it)?.isTail == true } && !p.optBoolean("tailRoutes") ->
            "Only traffic selected in Rules will use Tailscale."
        else -> null
    }
}

internal fun Doc.linkState(): String = when (text("State")) {
    "Handshake", "Running" -> "Connected"
    "Sleeping" -> "Waiting for traffic"
    "StartFailed" -> "Couldn’t start"
    "Starting", "Waiting" -> "Connecting…"
    "NeedsLogin", "NoState" -> "Sign in required"
    "NeedsMachineAuth" -> "Waiting for device approval"
    "Retrying" -> "Couldn’t connect. Retrying…"
    "Unconfirmed" -> "No recent response"
    "Stopped" -> "Off"
    else -> if (optJSONObject("Tail")?.text("URL").isNullOrEmpty()) "Check connection" else "Sign in required"
}
internal fun Doc.needsLogin() = !optJSONObject("Tail")?.text("URL").isNullOrEmpty()
internal val Doc.sleeping get() = text("State") == "Sleeping"
internal fun Doc.isReady() = text("State") == "Handshake" || text("State") == "Running"
internal fun Doc.isConnecting() = text("State") == "Starting" || text("State") == "Waiting"

internal enum class LinkHealth { NORMAL, CONNECTING, ATTENTION }

// An on-demand VPN can be idle while Luna is fully operational. A status
// from the previous profile may still be visible while a change takes effect.
internal fun Doc.linkHealth(links: List<Doc>): LinkHealth {
    val pending = activeIds.toMutableSet()
    for (link in links) {
        val id = link.text("ID")
        if (id !in pending) continue
        when {
            link.isReady() -> pending.remove(id)
            link.sleeping -> if (id != internet && savedIdleMinutes(id) > 0) pending.remove(id)
            !link.isConnecting() -> return LinkHealth.ATTENTION
        }
    }
    return if (pending.isEmpty()) LinkHealth.NORMAL else LinkHealth.CONNECTING
}
