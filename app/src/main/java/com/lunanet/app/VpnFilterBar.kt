package com.lunanet.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp

internal enum class ServerFilter(val label: String, val icon: ImageVector) {
    ALL("All", Icons.AutoMirrored.Outlined.List),
    SELECTED("Selected", Icons.Outlined.CheckCircle),
    FAVORITES("Favorites", Icons.Outlined.StarOutline),
    RECENT("Recent", Icons.Outlined.History),
    WIREGUARD("WireGuard", Icons.Outlined.VpnKey),
    TAILSCALE("Tailscale", Icons.Outlined.Hub);

    fun includes(server: Doc, selected: Set<String>) = when (this) {
        ALL -> true
        SELECTED -> server.id in selected
        FAVORITES -> server.optBoolean("favorite")
        RECENT -> server.optLong("recent") > 0
        WIREGUARD -> server.isVpn
        TAILSCALE -> server.isTail
    }
}

@Composable
internal fun VpnFilterBar(
    selected: ServerFilter, vpnFilters: List<ServerFilter> = ServerFilter.entries, choose: (ServerFilter) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val touch = with(density) { 48.dp.roundToPx() }
        val capacity = constraints.maxWidth / touch
        val columns = if (capacity >= vpnFilters.size) vpnFilters.size else capacity.coerceIn(1, 3)
        val style = MaterialTheme.typography.labelLarge
        val nameWidth = rememberTextMeasurer().measure(selected.label, style).size.width
        // Reserve a full touch target for every other filter before expanding the selected pill.
        val spare = with(density) { (constraints.maxWidth - (columns - 1) * touch - nameWidth).toDp() }
        Column(Modifier.selectableGroup()) {
            for (filters in vpnFilters.chunked(columns)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    for (filter in filters) {
                        val active = filter == selected
                        val showName = active && spare >= 16.dp
                        VpnFilter(filter.label, filter.icon, active, showName, showIcon = !showName || spare >= 42.dp) {
                            choose(filter)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VpnFilter(
    label: String, icon: ImageVector, active: Boolean, showName: Boolean, showIcon: Boolean, choose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val tint = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clip(CircleShape)
            .selectable(active, role = Role.RadioButton, onClick = choose)
            .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
            Row(Modifier.sizeIn(minWidth = 44.dp, minHeight = 36.dp)
                .background(if (active) colors.primaryContainer else Color.Transparent, CircleShape)
                .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                if (showIcon) Icon(icon, null, Modifier.size(22.dp), tint)
                if (showName) Text(label, Modifier.clearAndSetSemantics {}, color = tint,
                    style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
    }
}
