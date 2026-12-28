package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal fun Doc.lookupChoices() = mapOf("route" to "Use the requesting app’s connection") + accessChoices()

// A DNS packet has its own routing decision. Show the default path, never
// promise that an Android system request can be attributed to the original app.
private val Doc.dnsPath get() = text("dns", "route").let { if (it == "route") internet else it }

internal fun Doc.usesMagicDns(p: Doc) = p.optBoolean("tailRoutes") && p.text("dns") != "block" &&
    connections.any { it.isTail && it.id in p.activeIds }

internal fun Doc.ruleDnsDescription(p: Doc): String {
    val path = p.dnsPath
    val server = connection(path)
    return when {
        p.awaitingMode() -> "Follows your mode"
        p.text("dns") == "block" -> "Lookups blocked"
        path == "block" && usesMagicDns(p) -> "Tailscale device names only"
        path == "block" -> "Blocked by default"
        path in listOf("direct", "lan") && p.optBoolean("noDirect") -> "Direct DNS blocked"
        server != null && path !in p.activeIds -> "${server.name} is off"
        p.text("resolver").isNotBlank() -> "Custom DNS via ${routeName(path)}"
        path == "direct" -> "Wi-Fi or mobile DNS"
        path == "lan" -> "Local DNS only"
        server?.isTail == true -> "Tailscale device names only"
        server?.isVpn == true && server.values("dns").isEmpty() -> "Missing DNS server"
        server?.isVpn == true -> server.text("provider").ifBlank { server.name } + " DNS"
        else -> routeName(path)
    }
}

internal fun Doc.lookupExplanation(p: Doc): String {
    val path = p.dnsPath
    val server = connection(path)
    val custom = p.text("resolver").resolverLabel()
    val usual = if (p.text("dns", "route") == "route") "By default, " else ""
    return when {
        p.text("dns") == "block" -> "Blocks lookups unless a DNS rule allows them. Most sites may stop working."
        p.awaitingMode() -> "VPNs use their own DNS. Firewall only uses your network’s DNS."
        path == "block" && usesMagicDns(p) -> "Only Tailscale device names and lookups allowed by a DNS rule work."
        path == "block" -> "Lookups are blocked unless a rule allows them."
        path in listOf("direct", "lan") && p.optBoolean("noDirect") ->
            "This profile blocks direct DNS. Choose a VPN."
        path == "direct" -> if (custom.isNotBlank()) "Outside any VPN · $custom"
            else "Your network handles lookups outside any VPN."
        path == "lan" -> joinFields("Only local DNS servers are reachable.", custom)
        custom.isNotBlank() -> joinFields(if (usual.isEmpty()) routeName(path) else "Default · ${routeName(path)}", custom)
        server?.isTail == true -> "MagicDNS covers Tailscale devices. Public sites need another DNS server."
        server?.isVpn == true && server.values("dns").isEmpty() ->
            "${server.name} has no DNS server. Add one or change connections."
        server?.isVpn == true -> {
            val provider = server.text("provider")
            val target = if (provider.isBlank() || provider == server.name) "its own DNS server" else "$provider’s DNS server"
            "${usual}lookups go through ${server.name} to $target.".replaceFirstChar { it.uppercase() }
        }
        path.isServerPool -> "Each VPN uses the DNS in its file."
        else -> "Connection missing. Choose another."
    }
}

@Composable
private fun DnsHelp() {
    HelpButton("How DNS rules work", Icons.AutoMirrored.Outlined.HelpOutline) {
        Text("DNS finds a site’s IP address. Firefox can ask Proton VPN for the address, then open the site through Mullvad.")
        Line("Which connection does Luna use?",
            "By default, Luna checks which routing rules match the lookup. Firefox’s rules apply when Android identifies Firefox as the app that asked.")
        Caption("You can pick one connection for this profile’s lookups and make exceptions for individual apps or sites.")
        Line("Which server answers?",
            "Your VPN or network supplies the DNS servers. A custom server replaces them and may bypass VPN filters. If they fail, the backup can use a different connection, DNS server or both.")
        Line("Which protocol should I use?",
            "Choose a protocol supported by your DNS server. TLS, HTTPS and QUIC encrypt lookups to that server. Plain DNS relies on the connection for privacy.")
        Line("Can I set my own answers?",
            "Open Rules → Add rule → Local DNS answer. Set a hostname and IP addresses, then choose a network under Conditions. You can also import a hosts file into Rules.")
        Line("What if a private DNS server fails?",
            "Turn off Use profile DNS backup in its DNS rule to keep those names off the backup.")
        Line("What if the app already knows the address?",
            "DNS rules only affect lookups. Website rules can also use a name visible when the app connects.")
        Caption("Luna remembers standard DNS answers for up to 5 minutes without sending extra requests. Apps that encrypt their own lookups may hide the name from Luna.")
    }
}

internal val dnsSettingsFields = listOf("dns", "resolver", "dnsFallback", "backupResolver")

internal fun Doc.dnsBackupProblem(): String? {
    val backup = text("backupResolver")
    if (text("dnsFallback") in listOf("", "block"))
        return if (backup.isEmpty()) null else "Choose a backup connection for this DNS server."
    return backup.resolverProblem()
}

internal fun Doc.plainBackupWarning(primary: String? = null): String? {
    if ('#' in text("backupResolver") || text("dnsFallback") in listOf("", "block")) return null
    if ('#' in (primary ?: text("resolver")))
        return "This backup can send plain DNS if encrypted DNS fails. Choose an encrypted backup to keep lookups encrypted."
    if (primary == null && rows("rules").any {
        it.optBoolean("enabled") && !it.optBoolean("dnsNoFallback") && '#' in it.text("resolver")
    }) return "Some rules use encrypted DNS. Their lookups can fall back to plain DNS on this connection."
    return null
}

@Composable
internal fun DnsSettings(app: NetApplication, cfg: Doc, p: Doc, close: () -> Unit) {
    val original = remember(p.id) { p }
    var draft by remember(p.id) { mutableStateOf(original) }
    var add by remember(p.id) { mutableStateOf(emptyMap<String, Int>()) }
    val dns = draft.text("dns", "route")
    val fallback = draft.text("dnsFallback")
    val resolver = draft.text("resolver")
    val backup = draft.text("backupResolver")
    val primaryIssue = remember(resolver) { resolver.resolverProblem() }
    val backupIssue = remember(draft) { draft.dnsBackupProblem() }
    val path = draft.dnsPath
    val server = cfg.connection(path)
    Sheet("Website lookups (DNS)", close, titleAction = { DnsHelp() }) {
        PageColumns(first = {
            Panel {
                RoutePick(cfg, "Where DNS lookups go", dns, cfg.lookupChoices(), profile = p) {
                    draft = draft.change("dns" to it)
                }
                Caption(cfg.lookupExplanation(draft))
                if (dns == "route") app.automationControls(p)["default"]?.let { control ->
                    Caption("$control currently overrides this profile’s default connection.")
                }
                if (cfg.usesMagicDns(draft) && path != "block" && (server?.isTail != true || resolver.isNotBlank())) {
                    Spacer(Modifier.height(8.dp))
                    Caption("MagicDNS handles Tailscale device names locally.")
                }
                Spacer(Modifier.height(6.dp))
            }
            if (path.isServerPool) RouteAdvice(cfg, draft, path, dns = true)
            InactiveConnections(cfg, p, listOf(path), add) { add = it }
        }, second = {
            val summary = buildList {
                if (primaryIssue != null) add(primaryIssue)
                else if (resolver.isNotBlank()) add(resolver.resolverLabel())
                else if (server?.isVpn == true) addAll(server.values("dns"))
                if (backupIssue != null) add("Backup · $backupIssue")
                else if (fallback.isBlank()) add("No backup")
                else add(joinFields("Backup via ${cfg.routeName(fallback)}", backup.resolverLabel()))
            }
            Disclosure("DNS servers and backup", summary.joinToString(" · "),
                initiallyOpen = resolver.isNotBlank() || fallback.isNotBlank()) {
                if (server?.isVpn == true && server.values("dns").isNotEmpty()) {
                    Line("From ${server.name}", server.values("dns").joinToString())
                    if (resolver.isNotBlank()) Caption("Custom DNS may bypass your VPN’s filters.")
                }
                Section("Primary DNS server")
                ResolverFields(resolver) { draft = draft.change("resolver" to it) }
                if (primaryIssue != null) RuleWarning(primaryIssue)
                HorizontalDivider()
                RoutePick(cfg, "If the DNS servers fail", fallback, cfg.failureChoices(), profile = p) { route ->
                    draft = draft.change("dnsFallback" to route, "backupResolver" to backup.takeIf { route.isNotEmpty() })
                }
                if (fallback.isNotEmpty()) {
                    if (fallback != path) {
                        RouteAdvice(cfg, p, fallback, dns = true, resolver = backup)
                        InactiveConnections(cfg, p, listOf(fallback), add) { add = it }
                    }
                    if (dns == "block") Caption("Blocked lookups skip the backup.")
                    Section("Backup DNS server")
                    ResolverFields(backup) { draft = draft.change("backupResolver" to it) }
                    when {
                        backupIssue != null -> RuleWarning(backupIssue)
                        backup == resolver && fallback == path ->
                            RuleWarning("This backup repeats the default DNS settings. It only helps when another route or server is selected.")
                        backup.isEmpty() && cfg.connection(fallback)?.isTail == true ->
                            RuleWarning("Enter a backup DNS server reachable over Tailscale. MagicDNS only handles Tailscale device names.")
                    }
                    if (backupIssue == null) draft.plainBackupWarning()?.let { RuleWarning(it) }
                }
            }
        })
        Panel {
            DnsProtectionLine(app, p)
            HorizontalDivider()
            var cache by rememberMenuState(false, p.id)
            var compare by rememberMenuState(false, p.id)
            with(NetworkTool.DNS_CACHE) { Line(title, detail, icon, { cache = true }) }
            HorizontalDivider()
            with(NetworkTool.RESOLVERS) { Line(title, detail, icon, { compare = true }) }
            if (cache) DnsCacheScreen(app) { cache = false }
            if (compare) ResolverComparison(app, { compare = false })
        }
        val activate = add
        val applyChanges: (Doc) -> Doc = { cur ->
            cur.change("dns" to dns, "resolver" to resolver, "dnsFallback" to fallback,
                "backupResolver" to backup.ifEmpty { null })
                .connectChosen(activate, listOf(path, fallback))
        }
        CustomModeNotice(cfg, p, applyChanges(p))
        SavePolicy(app, p, close, enabled = primaryIssue == null && backupIssue == null, previewRulesIn = cfg) { current ->
            if (dnsSettingsFields.any { original.opt(it) != current.opt(it) })
                throw InvalidSettings("DNS settings changed. Reopen them to review the latest version.")
            applyChanges(current)
        }
    }
}
