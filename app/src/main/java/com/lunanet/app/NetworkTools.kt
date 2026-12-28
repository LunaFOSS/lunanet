package com.lunanet.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal enum class NetworkTool(val title: String, val detail: String, val icon: ImageVector, val aliases: String) {
    CURRENT("Current network", "Wi-Fi, mobile data and local addresses", Icons.Outlined.SettingsEthernet,
        "connection details ssid bssid gateway subnet signal dns carrier ip lan"),
    ADDRESS("Check public IP", "IPv4, IPv6, UDP and DNS by route", Icons.Outlined.Public,
        "leak exit internet address udp tcp ipv4 ipv6 lookup"),
    LOOKUP("Domain & IP lookup", "DNS, WHOIS, locations and trackers", Icons.AutoMirrored.Outlined.ManageSearch,
        "website search reverse hostname country asn organization registration rdap"),
    RESOLVERS("Compare DNS servers", "Answers, response times and past attempts", Icons.Outlined.BarChart,
        "resolver comparison performance latency timeouts encrypted dns over https quic tls doh doq dot backup"),
    DNS_CACHE("DNS cache", "Inspect and clear matches or isolate them by app", Icons.Outlined.Dns,
        "dns lookup ttl lifetime addresses associations isolation privacy shared android"),
    RULE("Test a rule", "Preview a route or simulate a failure", Icons.Outlined.Science,
        "routing simulation policy dns check backup what if trace"),
    PROTECTION("Protection audit", "Traffic outside the VPN, DNS and backups", Icons.Outlined.Security,
        "direct access bypass leaks split tunneling failover timeline"),
    RECORD("Record live packets", "Save all apps’ traffic to a PCAP file", Icons.Outlined.FiberManualRecord,
        "capture wireshark export"),
    FILES("Capture files", "Open or compare PCAP and PCAPNG files", Icons.Outlined.FolderOpen,
        "packets import offline wireshark"),
    DATABASES("Offline databases", "Download IP locations and tracker details", Icons.Outlined.Download,
        "update import countries city asn geoip ghostery duckduckgo radar dbip trackerdb"),
}

internal class LookupVisit(val profileId: String) {
    val sheet = SheetVisit()
}

@Composable
internal fun NetworkTools(
    app: NetApplication, cfg: Doc, p: Doc, env: Doc, running: Boolean, navigation: NetNavigation, home: () -> Unit,
) {
    // Current network stays open when a handoff selects a different profile.
    var currentNetwork by rememberMenuState(false)
    var capture by rememberMenuState(false)
    var tool by rememberMenuState<NetworkTool?>(null, p.id)
    val recording by app.captureFiles.live.collectAsStateWithLifecycle()
    fun open(item: NetworkTool) {
        when (item) {
            NetworkTool.CURRENT -> currentNetwork = true
            NetworkTool.RECORD -> capture = true
            NetworkTool.LOOKUP -> navigation.lookup = LookupVisit(p.id)
            NetworkTool.FILES -> navigation.openCaptures(app)
            NetworkTool.DATABASES -> navigation.databases = DatabaseVisit()
            else -> tool = item
        }
    }
    navigation.toolRequest?.let { requested ->
        LaunchedEffect(requested) {
            open(requested)
            navigation.toolRequest = null
        }
    }
    @Composable fun group(title: String, vararg items: NetworkTool) {
        Section(title)
        Panel {
            items.forEachIndexed { index, item ->
                if (index > 0) HorizontalDivider()
                val detail = if (item == NetworkTool.RECORD) recording?.title ?: item.detail else item.detail
                Line(item.title, detail, item.icon, { open(item) })
            }
        }
    }
    Page {
        PageColumns(first = {
            group("Network details", NetworkTool.CURRENT, NetworkTool.ADDRESS)
            group("DNS and domains", NetworkTool.LOOKUP, NetworkTool.RESOLVERS, NetworkTool.DNS_CACHE)
        }, second = {
            group("Routes and protection", NetworkTool.RULE, NetworkTool.PROTECTION)
            group("Packet capture", NetworkTool.RECORD, NetworkTool.FILES)
        }, belowFirst = {
            group("Offline data", NetworkTool.DATABASES)
        })
    }
    if (currentNetwork) CurrentNetworkSheet(app, cfg) { currentNetwork = false }
    if (capture) LivePacketCapture(app, running, home) { capture = false }
    navigation.captures?.let { CaptureFilesSheet(it, navigation::closeCaptures) }
    navigation.databases?.let { visit ->
        DatabaseScreen(app, cfg, app.liveProfile(cfg, p), running, visit, home) { navigation.databases = null }
    }
    navigation.lookup?.let { visit ->
        if (visit.profileId != p.id) LaunchedEffect(visit) { navigation.lookup = null }
        else Sheet(NetworkTool.LOOKUP.title, { navigation.lookup = null }, visit.sheet) {
            StandaloneLookup(running, home = home, profile = p, history = app.history)
        }
    }
    val close = { tool = null }
    when (tool) {
        NetworkTool.RESOLVERS -> ResolverComparison(app, close)
        NetworkTool.DNS_CACHE -> DnsCacheScreen(app, close)
        NetworkTool.RULE -> Trace(app, cfg, p, env, close)
        NetworkTool.ADDRESS -> CheckConnectivity(cfg, app.liveProfile(cfg, p), env.text("handle"), running, close, home)
        NetworkTool.PROTECTION -> ProtectionAudit(app, cfg, p, close = close)
        else -> Unit
    }
}
