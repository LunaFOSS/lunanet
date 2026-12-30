package com.lunanet.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.json.JSONArray

internal enum class NetworkTool(val title: String, val detail: String, val icon: ImageVector, val aliases: String) {
    CURRENT("Current network", "Wi-Fi, mobile data and local addresses", Icons.Outlined.SettingsEthernet,
        "connection details ssid bssid gateway subnet signal dns carrier ip lan"),
    ADDRESS("Check public IP", "IPv4, IPv6, UDP and DNS by route", Icons.Outlined.Public,
        "leak exit internet address udp tcp ipv4 ipv6 lookup"),
    SERVICE("Test connection", "TCP ping and IPv4 vs IPv6 timing", Icons.Outlined.Speed,
        "host address server service port reachability latency jitter delay timeout"),
    WIFI("Wi-Fi analyzer", "Channels, nearby networks and signal history", Icons.Outlined.Wifi,
        "wifi scan ssid bssid access point rssi frequency band overlap roaming handoff network changes"),
    CELLULAR("Cellular analyzer", "Signal, cells, bands and SIMs", Icons.Outlined.CellTower,
        "mobile data phone dual sim esim carrier radio 4g lte 5g nr rsrp rsrq snr sinr rssi handover roaming cell tower frequency"),
    DISCOVERY("Local services", "Find advertised services on Wi-Fi or Ethernet", Icons.Outlined.Devices,
        "discovery mdns dns-sd bonjour zeroconf lan network printer"),
    WAKE("Wake-on-LAN", "Wake a saved device locally or through Tailscale", Icons.Outlined.PowerSettingsNew,
        "wol magic packet relay remote power computer nas"),
    MAC("MAC vendor lookup", "Look up an address prefix offline", Icons.Outlined.Memory,
        "manufacturer ieee oui network card hardware address bssid"),
    PORTS("Port reference", "Common TCP and UDP services", Icons.AutoMirrored.Outlined.MenuBook,
        "iana protocol number port assignments offline"),
    SUBNET("Subnet calculator", "IPv4 and IPv6 ranges, masks and conversions", Icons.Outlined.Calculate,
        "address cidr network prefix broadcast overlap binary decimal hexadecimal offline"),
    LOOKUP("Domain & IP lookup", "DNS, WHOIS, locations and trackers", Icons.AutoMirrored.Outlined.ManageSearch,
        "website search reverse hostname country asn organization registration rdap"),
    WEBSITE("Website check", "Certificates, HTTP headers, timing and redirects", Icons.Outlined.Language,
        "url tls ssl https cookies status chain expiry fingerprint ttfb latency"),
    EXPLORER("IP and ASN explorer", "Network operators, address ranges and Activity", Icons.Outlined.Hub,
        "ip prefix organization as number provider autonomous system offline"),
    RESOLVERS("Compare DNS servers", "Answers, response times and changes over time", Icons.Outlined.BarChart,
        "resolver comparison timeline ttl repeats propagation performance latency timeouts encrypted dns over https quic tls doh doq dot backup"),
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
    DATABASES("Offline databases", "IP locations, trackers and MAC vendors", Icons.Outlined.Download,
        "update import countries city asn geoip ghostery duckduckgo radar dbip trackerdb mac ieee vendors"),
}

internal class LookupVisit(val profileId: String) {
    val sheet = SheetVisit()
}

private fun Doc.favoriteTools(): List<NetworkTool> = values("favoriteTools").distinct().mapNotNull { id ->
    NetworkTool.entries.find { it.name == id }
}

private fun Doc.toggleTool(item: NetworkTool): Doc {
    val favorites = favoriteTools()
    val next = if (item in favorites) favorites - item else favorites + item
    return change("favoriteTools" to next.takeIf { it.isNotEmpty() }?.let { JSONArray(it.map(NetworkTool::name)) })
}

@Composable
internal fun NetworkTools(
    app: NetApplication, cfg: Doc, p: Doc, env: Doc, running: Boolean, navigation: NetNavigation, home: () -> Unit,
) {
    // Keep observations and calculations open when a handoff changes the profile.
    var currentNetwork by rememberMenuState(false)
    var analyzer by rememberMenuState(false)
    var cellular by rememberMenuState(false)
    var calculator by rememberMenuState(false)
    var capture by rememberMenuState(false)
    var tool by rememberMenuState<NetworkTool?>(null, p.id)
    val recording by app.captureFiles.live.collectAsStateWithLifecycle()
    fun open(item: NetworkTool) {
        when (item) {
            NetworkTool.CURRENT -> currentNetwork = true
            NetworkTool.WIFI -> analyzer = true
            NetworkTool.CELLULAR -> cellular = true
            NetworkTool.SUBNET -> calculator = true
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
    val favorites = remember(cfg) { cfg.favoriteTools() }
    @Composable fun group(title: String, vararg tools: NetworkTool, pinned: Boolean = false) {
        val items = tools.filter { pinned || it !in favorites }
        if (items.isEmpty()) return
        Section(title)
        Panel {
            items.forEachIndexed { index, item ->
                if (index > 0) HorizontalDivider()
                val detail = if (item == NetworkTool.RECORD) recording?.title ?: item.detail else item.detail
                Line(item.title, detail, item.icon, { open(item) }) {
                    CompactAction(if (pinned) "Remove ${item.title} from favorites" else "Add ${item.title} to favorites",
                        if (pinned) Icons.Outlined.Star else Icons.Outlined.StarOutline, active = pinned) {
                        app.save { it.toggleTool(item) }
                    }
                }
            }
        }
    }
    Page {
        PageColumns(first = {
            group("Favorites", *favorites.toTypedArray(), pinned = true)
            group("Network details", NetworkTool.CURRENT, NetworkTool.ADDRESS, NetworkTool.SERVICE, NetworkTool.WIFI, NetworkTool.CELLULAR)
            group("Websites and DNS", NetworkTool.LOOKUP, NetworkTool.WEBSITE, NetworkTool.RESOLVERS, NetworkTool.DNS_CACHE)
        }, second = {
            group("Routes and protection", NetworkTool.RULE, NetworkTool.PROTECTION)
            group("Packet capture", NetworkTool.RECORD, NetworkTool.FILES)
            group("Local devices", NetworkTool.DISCOVERY, NetworkTool.WAKE)
        }, belowFirst = {
            group("Offline tools", NetworkTool.EXPLORER, NetworkTool.SUBNET, NetworkTool.MAC, NetworkTool.PORTS, NetworkTool.DATABASES)
        })
    }
    if (currentNetwork) CurrentNetworkSheet(app, cfg) { currentNetwork = false }
    if (analyzer) WifiAnalyzer(app, cfg) { analyzer = false }
    if (cellular) CellularAnalyzer(app, cfg) { cellular = false }
    if (calculator) SubnetCalculator { calculator = false }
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
        NetworkTool.DISCOVERY -> LocalServiceBrowser(app, cfg, app.liveProfile(cfg, p), close)
        NetworkTool.WAKE -> WakeDevices(app, cfg, p, close)
        NetworkTool.MAC -> MacVendorLookup(openDatabases = { close(); navigation.databases = DatabaseVisit() }, close = close)
        NetworkTool.PORTS -> PortReference(close = close)
        NetworkTool.WEBSITE -> WebsiteCheck(app, cfg, app.liveProfile(cfg, p), running, "", close = close)
        NetworkTool.EXPLORER -> IpExplorer(close = close)
        NetworkTool.RESOLVERS -> ResolverComparison(app, close)
        NetworkTool.DNS_CACHE -> DnsCacheScreen(app, close)
        NetworkTool.RULE -> Trace(app, cfg, p, env, close)
        NetworkTool.ADDRESS -> CheckConnectivity(cfg, app.liveProfile(cfg, p), env.text("handle"), running, close, home)
        NetworkTool.SERVICE -> ConnectionTest(app, cfg, app.liveProfile(cfg, p), running, close = close)
        NetworkTool.PROTECTION -> ProtectionAudit(app, cfg, p, close = close)
        else -> Unit
    }
}
