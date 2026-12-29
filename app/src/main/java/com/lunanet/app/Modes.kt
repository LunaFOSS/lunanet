package com.lunanet.app

import org.json.JSONArray

internal enum class NetMode(val title: String, val vpn: Boolean = false, val tailscale: Boolean = false) {
    FIREWALL("Firewall only"),
    VPN("VPN", vpn = true),
    TAILSCALE("Tailscale", tailscale = true),
    BOTH("VPN + Tailscale", vpn = true, tailscale = true),
    CUSTOM("Custom"),
}

// A draft lives only in Home. A mode never overrides firewall rules or collection preferences.
internal data class ModeChoice(
    val mode: NetMode,
    val vpnId: String = "",
    val tails: List<String> = emptyList(),
    val blockOther: Boolean = false,
) {
    val complete get() = (!mode.vpn || vpnId.isNotEmpty()) && (!mode.tailscale || tails.isNotEmpty())
}

// A user can add rules before picking a mode. Only routing choices indicate a configured default.
internal fun Doc.awaitingMode() = internet == "block" && !optBoolean("explicitRoute") && activeIds.isEmpty() &&
    text("fallback").isBlank() && !optBoolean("tailRoutes") && text("dns", "route") == "route" &&
    text("resolver").isBlank() && text("dnsFallback").isBlank() && !optBoolean("noDirect") && !optBoolean("requireOwner")

internal fun Doc.modeOf(p: Doc): NetMode {
    val ids = p.activeIds
    val selected = ids.toSet()
    val enabled = connections.filter { it.id in selected }
    val tail = enabled.any { it.isTail }
    val vpn = enabled.filter { it.isVpn }
    if (p.text("dns", "route") != "route" || p.text("resolver").isNotBlank() ||
        p.text("dnsFallback").isNotBlank() || p.text("fallback").isNotBlank() ||
        tail && !p.optBoolean("tailRoutes") || enabled.size != ids.size) return NetMode.CUSTOM
    return when {
        vpn.singleOrNull()?.id == p.internet -> if (tail) NetMode.BOTH else NetMode.VPN
        vpn.isNotEmpty() -> NetMode.CUSTOM
        tail && p.internet in listOf("direct", "block") -> NetMode.TAILSCALE
        !tail && p.internet == "direct" -> NetMode.FIREWALL
        else -> NetMode.CUSTOM
    }
}

internal fun Doc.homeChoice(p: Doc): ModeChoice {
    val mode = if (p.awaitingMode()) NetMode.VPN else modeOf(p)
    val vpn = connection(p.internet)?.takeIf { it.isVpn }
        ?: connection(p.text("lastVpn"))?.takeIf { it.isVpn }
        ?: connections.filter { it.isVpn }.singleOrNull()
    val networks = connections.filter { it.isTail }
    val tails = networks.filter { it.id in p.activeIds }.ifEmpty {
        networks.filter { it.id in p.values("lastTails") }
    }.ifEmpty { listOfNotNull(networks.singleOrNull()) }
    return ModeChoice(mode, vpn?.id.orEmpty(), tails.map { it.id },
        p.optBoolean("noDirect") || if (mode == NetMode.TAILSCALE) p.internet == "block" else p.optBoolean("privateOnly"))
}

internal fun Doc.routingChoices() = doc(
    "route" to internet, "enabled" to JSONArray(activeIds), "tailRoutes" to optBoolean("tailRoutes"),
    "dns" to text("dns", "route"), "resolver" to text("resolver"), "backupResolver" to text("backupResolver"),
    "fallback" to text("fallback"), "dnsFallback" to text("dnsFallback"),
)

internal fun Doc.planFor(p: Doc, choice: ModeChoice): Doc {
    val mode = choice.mode
    if (mode == NetMode.CUSTOM) {
        if (modeOf(p) == NetMode.CUSTOM && !p.awaitingMode()) return p
        val prior = p.optJSONObject("customPlan") ?: throw InvalidSettings("No custom setup saved.")
        // Read only route fields from the saved snapshot, never global policy or recording choices.
        val plan = prior.routingChoices()
        val restored = p.change(*plan.keys().asSequence().map { it to plan.get(it) }.toList().toTypedArray())
        return if (p.optBoolean("tailRoutes") && plan.activeIds.none { connection(it)?.isTail == true })
            restored.change("tailRoutes" to true) else restored
    }
    val vpn = choice.vpnId.takeIf { mode.vpn && connection(it)?.isVpn == true }
    val tails = if (mode.tailscale) choice.tails.distinct().filter { connection(it)?.isTail == true } else emptyList()
    if (mode.vpn && vpn == null || mode.tailscale && (tails.isEmpty() || tails.size != choice.tails.size))
        throw InvalidSettings("Choose a saved connection for this mode.")
    val route = vpn ?: if (mode.tailscale && choice.blockOther) "block" else "direct"
    val enabled = listOfNotNull(vpn) + tails
    var next = p.change(
        "route" to route, "explicitRoute" to true, "enabled" to JSONArray(enabled),
        "dns" to "route", "resolver" to "", "fallback" to "", "dnsFallback" to "", "backupResolver" to null,
        // Keep known private destinations guarded after disconnecting the last tailnet.
        "tailRoutes" to (mode.tailscale || p.optBoolean("tailRoutes")),
    )
    if (!p.awaitingMode() && modeOf(p) == NetMode.CUSTOM) next = next.change("customPlan" to p.routingChoices())
    val oldVpn = connection(p.internet)?.takeIf { it.isVpn }
    (vpn ?: oldVpn?.id)?.let { next = next.change("lastVpn" to it) }
    val previousTails = p.activeIds.filter { connection(it)?.isTail == true }
    val rememberTails = tails.ifEmpty { previousTails }
    if (rememberTails.isNotEmpty()) next = next.change("lastTails" to JSONArray(rememberTails))
    if (mode == NetMode.TAILSCALE) next = next.change("privateOnly" to choice.blockOther)
    else if (modeOf(p) == NetMode.TAILSCALE) next = next.change("privateOnly" to (p.internet == "block"))
    return next
}

internal fun Doc.commitMode(p: Doc, choice: ModeChoice): Doc {
    if (profiles.none { it === p }) throw InvalidSettings("Your profile changed. Review the mode and try again.")
    val plan = planFor(p, choice)
    if (plan.internet in listOf("direct", "lan") && plan.optBoolean("noDirect"))
        throw InvalidSettings("Traffic outside the VPN is blocked in Network → Extra protection.")
    val next = withProfile(plan)
    val vpn = connection(plan.internet)?.takeIf { it.isVpn } ?: return next
    return next.replace("connections", vpn.change("recent" to System.currentTimeMillis()))
}

// Exceptions remain in force across mode changes. Flag both disabled routes and explicit bypasses.
internal fun Doc.modeEffects(before: Doc, after: Doc): List<String> = buildList {
    val disabled = connections.filter { it.id in before.activeIds && it.id !in after.activeIds }
    if (disabled.isNotEmpty()) {
        val names = disabled.take(3).joinToString { it.name } +
            if (disabled.size > 3) " and ${disabled.size - 3} more" else ""
        if (disabled.any { isWireHop(it.id) })
            add("This mode turns off $names as separate routes. WireGuard chains can still use them as hops.")
        else add("This mode won’t use $names.")
        if (disabled.any { hasDeviceOn(it.id) }) add("Saved devices need another enabled path to stay reachable.")
        if (disabled.any { it.isTail && hasWakeRelayOn(it.id) }) add("Wake-on-LAN relays on disabled networks will be unavailable.")
    }
    if (modeOf(before) == NetMode.CUSTOM && !before.awaitingMode() && modeOf(after) != NetMode.CUSTOM)
        add("Custom keeps your previous connections, DNS and backups.")
    val rules = after.rows("rules").filter { it.optBoolean("enabled") }
    if (disabled.any { after.refersTo(it) })
        add("Affected rules will block traffic or use a backup. Downloads through the server will pause.")
    if (!after.optBoolean("noDirect") && rules.any { rule ->
            listOf("route", "fallback", "dns").any { rule.text(it) in listOf("direct", "lan") }
        }) add("Some rules allow traffic or DNS outside the VPN.")
    if (after.internet != "direct" && !after.optBoolean("noDirect") &&
        listOf("dns", "fallback", "dnsFallback").any { after.text(it) in listOf("direct", "lan") })
        add("Your custom DNS or backup can use your regular network.")
}

internal class ModeRequest(
    val config: Doc, val profile: Doc, val choice: ModeChoice, val live: Boolean,
) {
    val next = config.planFor(profile, choice)
    val direct = next.internet == "direct" && (profile.internet != "direct" || !profile.optBoolean("explicitRoute"))
    val warning = config.planWarning(next)
    val effects = config.modeEffects(profile, next)
    val needsReview = direct || warning != null || effects.isNotEmpty() && profile.routingChoices().toString() != next.routingChoices().toString()
}
