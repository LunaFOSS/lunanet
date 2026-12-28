package com.lunanet.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class AuditGroup(val title: String) {
    DIRECT("Rules that skip the VPN"), DNS("DNS overrides"), BACKUP("Rules with backups"), ALL("All enabled rules"),
}

internal data class AuditedRule(
    val rule: Doc,
    val index: Int,
    val backup: String,
    val direct: List<String>,
    val findings: List<RuleFinding>,
) {
    val hasDns get() = rule.text("dns").isNotBlank() || rule.text("resolver").isNotBlank()
}

internal data class ProtectionAuditResult(
    val groups: Map<AuditGroup, List<AuditedRule>>,
    val subscriptions: List<Doc>,
    val localDevicePaths: List<String>,
    val directSummary: String,
    val nextExpiry: Long?,
)

// Inventory the selected paths, including conditional ones. Only the engine can
// decide which choices win for an individual connection or lookup.
internal suspend fun auditProtection(cfg: Doc, p: Doc, now: Long): ProtectionAuditResult =
    withContext(Dispatchers.Default) {
        val rules = p.rows("rules")
        val findings = reviewRules(cfg, p, rules, now).groupBy { it.index }
        var next: Long? = null
        val active = rules.mapIndexedNotNull { index, rule ->
            if (index % 64 == 0) ensureActive()
            if (!rule.optBoolean("enabled")) return@mapIndexedNotNull null
            val expires = rule.optLong("expires")
            if (expires != 0L) {
                if (expires <= now) return@mapIndexedNotNull null
                next = minOf(expires, next ?: Long.MAX_VALUE)
            }
            val route = rule.text("route")
            // A default action keeps the original route and its backup. A
            // DNS-only choice can combine with a route from another rule.
            val backup = when (route) {
                "", "default", "block" -> ""
                else -> rule.text("fallback").takeUnless { it == "block" || it == route }.orEmpty()
            }
            val direct = buildList {
                if (route.directRoute) add(if (route == "lan") "Local only" else "Regular internet · no VPN")
                if (backup.isNotEmpty()) cfg.directRuleBackup(p, rule)?.let {
                    add(if (it == "lan") "Local backup" else "Backup without VPN")
                }
                if (route != "block" && rule.text("dns").directRoute) {
                    add(if (rule.text("dns") == "lan") "Local DNS" else "DNS without VPN")
                }
            }
            AuditedRule(rule, index, backup, direct, findings[index].orEmpty())
        }
        val direct = active.filter { it.direct.isNotEmpty() }
        val groups = mapOf(
            AuditGroup.DIRECT to direct,
            AuditGroup.DNS to active.filter { it.hasDns && it.rule.text("route") != "block" },
            AuditGroup.BACKUP to active.filter { it.backup.isNotEmpty() },
            AuditGroup.ALL to active,
        )
        val subscriptions = p.rows("lists").filter { it.updatesAutomatically() }
        val localPaths = cfg.rows("devices").mapNotNull { device ->
            val local = device.devicePaths().find { it.text("route") == "lan" } ?: return@mapNotNull null
            joinFields(device.name, local.deviceWifiLabel(cfg))
        }
        val summary = if (p.optBoolean("noDirect")) "Blocked for apps, local access, DNS and backups" else buildList {
            if (p.internet.directRoute) add(if (p.internet == "lan") "Local only by default" else "Regular internet by default")
            if (p.internet != "block" && p.text("fallback").directRoute) {
                add(if (p.text("fallback") == "lan") "Local backup" else "Backup without VPN")
            }
            if (p.text("dns").directRoute) add(if (p.text("dns") == "lan") "Local DNS" else "DNS without VPN")
            if (p.text("dnsFallback").directRoute) add(if (p.text("dnsFallback") == "lan") "Local DNS backup" else "DNS backup without VPN")
            if (direct.isNotEmpty()) add(if (direct.size == 1) "1 rule" else "${direct.size} rules")
            if (localPaths.isNotEmpty()) add(if (localPaths.size == 1) "1 local device path" else "${localPaths.size} local device paths")
            if (subscriptions.any { it.text("via") == "direct" }) add("Filter list updates")
        }.joinToString(" · ").ifBlank { "No routes outside the VPN selected" }
        ProtectionAuditResult(groups, subscriptions, localPaths, summary, next)
    }

internal fun Doc.auditDns(p: Doc): String {
    val dns = p.text("dns", "route")
    val path = if (dns == "route") p.internet else dns
    val server = connection(path)
    val resolver = p.text("resolver")
    return buildList {
        if (dns == "route" && !p.awaitingMode()) add("Follows the requesting app")
        add(when {
            path.directRoute && p.optBoolean("noDirect") -> "DNS outside the VPN blocked"
            path == "block" || p.awaitingMode() -> ruleDnsDescription(p)
            path == "direct" -> if (resolver.isEmpty()) "Network DNS outside the VPN" else "Custom DNS outside the VPN"
            path == "lan" -> "Local DNS only"
            !hasSelectedServer(p, path) -> "${routeName(path)} is off"
            resolver.isEmpty() && server?.isVpn == true && server.values("dns").isNotEmpty() && !server.hasProviderDns() ->
                "DNS and VPN use different IP versions"
            dns != "route" && resolver.isEmpty() && server?.isVpn == true && server.hasProviderDns() -> "VPN DNS via ${server.name}"
            else -> ruleDnsDescription(p)
        })
        if (p.onDemandMinutes(path) > 0) add("On demand")
        if (resolver.isNotEmpty() && path != "block") add(resolver.resolverLabel())
        if (usesMagicDns(p) && path != "block" && (server?.isTail != true || resolver.isNotEmpty())) {
            add("MagicDNS for private names")
        }
    }.joinToString(" · ")
}

internal fun Doc.auditDnsBackup(p: Doc): String {
    val backup = p.text("dnsFallback")
    val server = p.text("backupResolver")
    val route = when (backup) {
        "", "block" -> return "No backup"
        "direct", "lan" -> when {
            p.optBoolean("noDirect") -> return "Backup without VPN blocked"
            backup == "lan" -> "Local DNS only"
            server.isNotEmpty() -> "Custom DNS outside the VPN"
            else -> "Network DNS outside the VPN"
        }
        else -> if (hasSelectedServer(p, backup)) routeWithStartup(p, backup) else "${routeName(backup)} is off"
    }
    return joinFields(route, server.resolverLabel(), p.plainBackupWarning().orEmpty())
}
