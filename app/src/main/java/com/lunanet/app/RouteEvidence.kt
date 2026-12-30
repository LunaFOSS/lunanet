package com.lunanet.app

// The requested route may be a group, a backup may never be tried, and a
// successful backup owns the bytes. Keep those distinctions in the filters
// too, so a saved alert uses the same evidence as the report it came from.
internal enum class DirectState(val title: String) {
    USED("Outside the VPN"), ATTEMPT("Attempts only"),
}

internal enum class DirectReason(val title: String) {
    LOCAL("Local network"), LOCAL_BACKUP("Local network · backup"), LOCAL_DEVICE("Local network · saved device"),
    RULE("Public IP · routing rule"), DEFAULT("Public IP · profile default"),
    DNS_RULE("Public IP · DNS rule"), DNS_PROFILE("Public IP · profile DNS"),
    BACKUP("Public IP · direct backup"), OTHER("Private or reserved address"),
    UNSPECIFIED("Public IP · reason not recorded"), UNAVAILABLE("Address unavailable"),
}

internal enum class DnsAttempt(val title: String) {
    FIRST("First choice"), RETRY("Retried within the primary route"),
    BACKUP("Configured DNS backup"), UNSPECIFIED("Another server or route"),
    MAGIC("MagicDNS"), ANSWER(LOCAL_ANSWER_LABEL), LOCAL("No upstream request"), UNKNOWN("No server recorded"),
}

internal const val LOCAL_NAME_BLOCKED = "No DNS rule matched this local name. Luna kept it on this device."

internal fun dnsSourceLabel(source: String) = when (source) {
    LOCAL_ANSWER -> LOCAL_ANSWER_LABEL
    "reserved" -> "Local name protected"
    "route" -> "Follow app route"
    "rule" -> "DNS rule"
    "profile" -> "Profile DNS"
    "private" -> "Private tailnet name"
    "block" -> "DNS blocked"
    "denied" -> "Traffic blocked"
    "protection" -> "Global protection"
    "budget" -> "Data budget"
    else -> ""
}

internal fun HistoryEntry.dnsSource(info: Doc): String {
    val source = info.text("dnsSource")
    return if (status == "blocked" && source == "route" && !info.has("dnsResolver")) "denied" else source
}

internal fun dnsTransportLabel(transport: String) = when (transport) {
    LOCAL_ANSWER -> "On device"
    "tls" -> "DNS over TLS"
    "https" -> "DNS over HTTPS"
    "quic" -> "DNS over QUIC"
    "magic" -> "Tailscale MagicDNS"
    "local" -> "Luna Net"
    else -> transport.uppercase()
}

internal fun Doc.dnsAttempt() = when {
    text("dnsTransport") == LOCAL_ANSWER -> DnsAttempt.ANSWER
    text("dnsTransport") == "magic" -> DnsAttempt.MAGIC
    text("dnsTransport") == "local" -> DnsAttempt.LOCAL
    text("dnsResolver").isEmpty() -> DnsAttempt.UNKNOWN
    optBoolean("dnsBackupRoute") -> DnsAttempt.BACKUP
    has("dnsBackupRoute") -> DnsAttempt.RETRY
    optBoolean("backupUsed") || optInt("attempts") > 1 -> DnsAttempt.UNSPECIFIED
    else -> DnsAttempt.FIRST
}

private val HistoryEntry.direct get() = route == "direct" || route == "lan"

internal val HistoryEntry.routedByDevice get() =
    device != null && !dns && (primaryReason == "Saved device" ||
        stoppedByBudget && detailFields("routeBeforeBudget")?.text("routeBeforeBudget") == "Saved device")

// Most records need no JSON parsing to decide whether to include them.
// A locally generated DNS error can still follow a real resolver attempt.
private fun HistoryEntry.directState(info: () -> Doc): DirectState? {
    // Approval for a backup can be denied after a real LAN attempt failed.
    if (status == "blocked" && !stoppedByBudget || status == "failed" && device?.attempted == false) {
        if (dns && (reason == "Data budget" || refusedAnswer)) {
            if (direct && (refusedAnswer || info().optBoolean("budgetQuerySent"))) return DirectState.USED
            if (info().optBoolean("directResolverMiss")) return DirectState.ATTEMPT
        }
        return if ("deviceDirectIP" in diagnostics && info().text("deviceDirectIP").isNotEmpty())
            DirectState.ATTEMPT else null
    }
    if (direct && (status == "active" || status == "closed" || stoppedByBudget)) {
        if (!dns) return DirectState.USED
        if (info().text("dnsResolver").isNotBlank()) {
            return if (status == "closed") DirectState.USED else DirectState.ATTEMPT
        }
    }
    if (direct && status == "failed" && (if (dns) info().has("dnsResolver") else info().optInt("attempts") > 0))
        return DirectState.ATTEMPT
    val details = diagnostics
    if ("directFailure" in details && info().has("directFailure") ||
        "directResolverMiss" in details && info().optBoolean("directResolverMiss")) return DirectState.ATTEMPT
    return null
}

private fun HistoryEntry.directIp(info: Doc) = when {
    !dns -> info.text("deviceDirectIP").ifBlank { device?.ip ?: ip }
    direct -> info.text("dnsResolver")
    else -> info.rows("dnsPrevious").firstOrNull {
        it.text("route") == "direct" || it.text("route") == "lan"
    }?.text("server").orEmpty().substringBefore('#')
}

internal fun HistoryEntry.directReason(info: Doc): DirectReason {
    val address = destinationAddress(directIp(info)) ?: return DirectReason.UNAVAILABLE
    val backup = if (dns) direct && info.optBoolean("dnsBackupRoute")
        else info.optBoolean("directBackupAttempt") || direct && info.optBoolean("backupUsed")
    val dnsOverride = dns && !info.optBoolean("dnsFollowsApp")
    return when {
        address.localAddress() -> when {
            backup -> DirectReason.LOCAL_BACKUP
            routedByDevice -> DirectReason.LOCAL_DEVICE
            else -> DirectReason.LOCAL
        }
        !address.address.publicIP() -> DirectReason.OTHER
        backup -> DirectReason.BACKUP
        dnsOverride && info.text("dnsSource") == "rule" -> DirectReason.DNS_RULE
        dnsOverride && info.text("dnsSource") == "profile" -> DirectReason.DNS_PROFILE
        dns && !info.has("dnsSource") -> DirectReason.UNSPECIFIED
        info.optBoolean("routePinned") -> DirectReason.RULE
        info.has("routePinned") -> DirectReason.DEFAULT
        else -> DirectReason.UNSPECIFIED
    }
}

// Reuse the decoded details for consecutive filters and grouping on the same
// row. Never retain a decoded document for each entry of a large history.
internal class RouteEvidence {
    private var last: HistoryEntry? = null
    private var parsed: Doc? = null

    fun value(row: HistoryEntry, field: HistoryField): String = with(row) {
        fun info(): Doc {
            if (last !== row) {
                parsed = row.detailFields() ?: Doc()
                last = row
            }
            return requireNotNull(parsed)
        }
        when (field) {
            HistoryField.PROFILE -> info().text("profile")
            HistoryField.PROTECTION -> info().text("protection").ifBlank { info().text("protectedBackup") }
            HistoryField.DIRECT_STATE -> directState(::info)?.name.orEmpty()
            HistoryField.DIRECT_IP -> directState(::info)?.let { directIp(info()) }.orEmpty()
            HistoryField.DIRECT_REASON -> directState(::info)?.let { directReason(info()).name }.orEmpty()
            else -> if (!dns) "" else when (field) {
                HistoryField.DNS_RESOLVER -> info().text("dnsResolver")
                HistoryField.DNS_TRANSPORT -> info().text("dnsTransport")
                HistoryField.DNS_SOURCE -> dnsSource(info())
                HistoryField.DNS_RULE -> info().text("dnsRule")
                HistoryField.DNS_ATTEMPT -> info().dnsAttempt().name
                HistoryField.DNS_PATH -> when (info().dnsAttempt()) {
                    DnsAttempt.ANSWER -> LOCAL_ANSWER
                    DnsAttempt.LOCAL -> "local"
                    DnsAttempt.UNKNOWN -> "unknown"
                    DnsAttempt.MAGIC -> "magic:$connection"
                    // Resolver addresses are numeric. A slash in a VPN's name
                    // must remain part of the name when displaying the path.
                    else -> info().text("dnsResolver") + "/" + info().text("dnsTransport") + "/" + connection
                }
                else -> error("Not a route field")
            }
        }
    }
}

internal fun dnsPathLabel(value: String) = when {
    value == LOCAL_ANSWER -> LOCAL_ANSWER_LABEL
    value == "local" -> DnsAttempt.LOCAL.title
    value == "unknown" -> DnsAttempt.UNKNOWN.title
    value.startsWith("magic:") -> joinFields("MagicDNS", value.removePrefix("magic:"))
    '/' in value -> {
        val rest = value.substringAfter('/')
        joinFields(activityRouteLabel(rest.substringAfter('/')), value.substringBefore('/'),
            dnsTransportLabel(rest.substringBefore('/')))
    }
    else -> ""
}

internal fun HistoryEntry.routeNote(): String {
    val info = detailFields() ?: Doc()
    val route = device?.takeIf { it.pathCount > 1 && it.route.isNotEmpty() }?.route ?: activityRouteLabel(connection)
    val missedDirect = !direct && (info.optBoolean("directResolverMiss") || info.has("directFailure"))
    val via = when {
        missedDirect -> joinFields("Attempt outside the VPN failed", directIp(info), "Final route")
        info.has("devicePathReason") -> devicePathReason(info)
        info.optBoolean("backupUsed") || info.optBoolean("directBackupAttempt") -> "Backup"
        else -> ""
    }
    if (routedByDevice) {
        val path = if (missedDirect) joinFields(via, route) else joinFields(route, via)
        return joinFields(path, "Saved device", rule)
    }
    if (!dns) return joinFields(via, route, rule.ifBlank { primaryReason })
    val dnsRule = info.text("dnsRule")
    val source = when {
        info.text("dnsSource") == LOCAL_ANSWER -> dnsRule
        dnsRule.isNotEmpty() && info.text("dnsSource") in listOf("rule", "block") -> "DNS rule · $dnsRule"
        else -> dnsSourceLabel(dnsSource(info))
    }
    val how = when (info.dnsAttempt()) {
        DnsAttempt.ANSWER -> LOCAL_ANSWER_LABEL
        DnsAttempt.LOCAL -> "Local reply"
        DnsAttempt.MAGIC -> joinFields("MagicDNS", route)
        DnsAttempt.UNKNOWN -> DnsAttempt.UNKNOWN.title
        DnsAttempt.RETRY -> joinFields("Retry", route)
        else -> route
    }
    return joinFields(via, how, info.text("dnsResolver"), source, rule.takeUnless { it == dnsRule }.orEmpty())
}
