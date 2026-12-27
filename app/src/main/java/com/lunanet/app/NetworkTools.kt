package com.lunanet.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp

private enum class NetworkTool { RULE, ADDRESS, PROTECTION }

internal class LookupVisit(val profileId: String) {
    val sheet = SheetVisit()
}

@Composable
internal fun NetworkTools(
    app: NetApplication, cfg: Doc, p: Doc, env: Doc, running: Boolean, navigation: NetNavigation, home: () -> Unit,
) {
    // Current network stays open when a handoff selects a different profile.
    var currentNetwork by rememberMenuState(false)
    var tool by rememberMenuState<NetworkTool?>(null, p.id)
    val compact = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() < 350.dp * fontScale }
    Page {
        PageColumns(first = {
            if (!compact) Section("Checks and lookups")
            Panel {
                Line("Test a rule", "Routing, DNS and simulated failures", Icons.Outlined.Science,
                    { tool = NetworkTool.RULE })
                HorizontalDivider()
                Line("Domain & IP lookup", if (compact) "DNS, WHOIS and trackers" else "Trackers, locations, DNS and WHOIS",
                    Icons.AutoMirrored.Outlined.ManageSearch,
                    { navigation.lookup = LookupVisit(p.id) })
                HorizontalDivider()
                Line("Check public IP", if (compact) "TCP, UDP and DNS" else "IPv4, IPv6, UDP and DNS by route", Icons.Outlined.Public,
                    { tool = NetworkTool.ADDRESS })
            }
        }, second = {
            if (!compact) Section("Network and data")
            Panel {
                Line("Current network", "Wi-Fi, mobile data and local addresses", Icons.Outlined.SettingsEthernet,
                    { currentNetwork = true })
                HorizontalDivider()
                Line("Protection audit", "Traffic outside the VPN, DNS and backups", Icons.Outlined.Security,
                    { tool = NetworkTool.PROTECTION })
                HorizontalDivider()
                LivePacketCapture(app, running, home)
                HorizontalDivider()
                Line("Capture files", "Open or compare PCAP and PCAPNG files", Icons.Outlined.FolderOpen,
                    { navigation.openCaptures(app) })
                HorizontalDivider()
                Line("Offline databases", "Download IP locations and tracker details", Icons.Outlined.Download,
                    { navigation.databases = DatabaseVisit() })
            }
        })
    }
    if (currentNetwork) CurrentNetworkSheet(app, cfg) { currentNetwork = false }
    navigation.captures?.let { CaptureFilesSheet(it, navigation::closeCaptures) }
    navigation.databases?.let { visit ->
        DatabaseScreen(app, cfg, p, running, visit, home) { navigation.databases = null }
    }
    navigation.lookup?.let { visit ->
        if (visit.profileId != p.id) LaunchedEffect(visit) { navigation.lookup = null }
        else Sheet("Domain & IP lookup", { navigation.lookup = null }, visit.sheet) {
            StandaloneLookup(running, home = home, profile = p, history = app.history)
        }
    }
    val close = { tool = null }
    when (tool) {
        NetworkTool.RULE -> Trace(app, cfg, p, env, close)
        NetworkTool.ADDRESS -> CheckConnectivity(cfg, p, env.text("handle"), running, close, home)
        NetworkTool.PROTECTION -> ProtectionAudit(app, cfg, p, close = close)
        null -> Unit
    }
}
