package com.lunanet.app

import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun CurrentNetworkSheet(app: NetApplication, cfg: Doc, close: () -> Unit) {
    val readWifi = cfg.optBoolean("readWifi")
    var trusted by rememberMenuState(false)
    var analyzer by rememberMenuState(false)
    var cellular by rememberMenuState(false)
    var subnet by rememberMenuState<String?>(null)
    var permissions by rememberMenuState(false)
    var revision by remember { mutableIntStateOf(0) }
    val updates = remember(app, readWifi, revision) { app.networkDetails(readWifi) }
    val current by updates.collectAsStateWithLifecycle(null, minActiveState = Lifecycle.State.RESUMED)
    Sheet("Current network", close, titleAction = {
        CompactAction("Refresh network details", Icons.Outlined.Refresh) { revision++ }
    }) {
        val info = current
        if (info == null) LinearProgressIndicator() else NetworkSummary(info,
            calculate = { subnet = it },
            permissions = { permissions = true },
            location = { app.openSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS) })
        Panel {
            val tool = NetworkTool.WIFI
            Line(tool.title, tool.detail, tool.icon, { analyzer = true })
            HorizontalDivider()
            with(NetworkTool.CELLULAR) { Line(title, detail, icon, { cellular = true }) }
            if (info?.type == LinkType.WIFI || cfg.rows(TRUSTED).isNotEmpty()) {
                HorizontalDivider()
                Line("Trusted networks", "Save current network or check a match", Icons.Outlined.Wifi, { trusted = true })
            }
        }
    }
    if (analyzer) WifiAnalyzer(app, cfg) { analyzer = false }
    if (cellular) CellularAnalyzer(app, cfg) { cellular = false }
    subnet?.let { SubnetCalculator(it) { subnet = null } }
    if (trusted) TrustedNetworksSheet(app, cfg, { trusted = false })
    if (permissions) PermissionsSheet(app, cfg) { permissions = false }
}

@Composable
private fun NetworkSummary(info: CurrentNetwork, calculate: (String) -> Unit, permissions: () -> Unit, location: () -> Unit) {
    val icon = when (info.type) {
        LinkType.WIFI -> Icons.Outlined.Wifi
        LinkType.MOBILE -> Icons.Outlined.SignalCellularAlt
        LinkType.VPN -> Icons.Outlined.VpnKey
        LinkType.BLUETOOTH -> Icons.Outlined.Bluetooth
        LinkType.SATELLITE -> Icons.Outlined.SatelliteAlt
        LinkType.OFFLINE, LinkType.UNAVAILABLE -> Icons.Outlined.SignalWifiOff
        else -> Icons.Outlined.SettingsEthernet
    }
    PageColumns(first = {
        Panel {
            Line(info.type.title, info.status, icon)
            info.wifiAccess?.let { access ->
                HorizontalDivider()
                Line("Wi-Fi name", access.hint, onClick = if (access == WifiAccess.LOCATION) location else permissions)
            }
            if (info.radio.isNotEmpty()) {
                HorizontalDivider()
                Details(info.radio)
                info.wifi?.bssid?.let { MacVendorDetails(it) }
            }
        }
    }, second = {
        if (info.addresses.isNotEmpty()) {
            Section("Local addresses")
            Panel {
                for ((label, value) in info.addresses) {
                    if (label == "IPv4" || label == "IPv6") {
                        for (address in value.lines()) SelectionContainer {
                            Line(label, address) {
                                CompactAction("Calculate subnet for $address", Icons.Outlined.Calculate) { calculate(address) }
                            }
                        }
                    } else NetworkField(label, value)
                }
            }
        }
        if (info.dns.isNotEmpty()) {
            Section("Android network DNS")
            Panel {
                Details(info.dns)
                AddressLocations("DNS server locations", info.dns.firstOrNull { it.first == "Servers" }?.second?.lines().orEmpty())
            }
        }
    }, belowFirst = {
        DisclosureGroup {
            if (info.interfaceName.isNotEmpty() || info.interfaceDetails.isNotEmpty()) Disclosure("Interface", info.interfaceName) {
                if (info.interfaceName.isNotEmpty()) NetworkField("Name", info.interfaceName)
                Details(info.interfaceDetails)
            }
            if (info.routes.isNotEmpty()) Disclosure("Routes", if (info.routes.size == 1) "1 route" else "${info.routes.size} routes") {
                for ((index, route) in info.routes.withIndex()) {
                    if (index > 0) HorizontalDivider()
                    NetworkField("Destination", route.first)
                    NetworkField("Next hop", route.second)
                }
            }
        }
    })
}

@Composable
private fun Details(fields: NetworkFields) {
    for ((label, value) in fields) NetworkField(label, value)
}

// Give long IPv6 addresses and hostnames the full width on narrow screens.
@Composable
private fun NetworkField(label: String, value: String) {
    FlowRow(Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HistoryCaption(label, Modifier.fillMaxWidth(0.4f))
        SelectionContainer { Text(value, style = MaterialTheme.typography.bodyMedium) }
    }
}
