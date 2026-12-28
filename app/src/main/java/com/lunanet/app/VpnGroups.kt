package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun VpnGroupField(cfg: Doc, draft: Doc, choose: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    val group = draft.vpnGroup
    Line("Folder", group.ifBlank { "No folder" }, Icons.Outlined.FolderOpen, { show = true })
    if (show) FolderPicker(cfg.vpnGroupNames(), group, { show = false }, cfg::vpnFolderNameError) {
        show = false
        choose(it)
    }
    val affected = remember(cfg, group) { cfg.affectedVpnGroups(setOf(draft.id), group) }
    if (affected.isNotEmpty()) RuleWarning("Changes which VPNs are covered by routes, bandwidth controls or data budgets for ${affected.joinToString()}.")
}

@Composable
internal fun FolderTools(cfg: Doc, name: String, add: () -> Unit, rename: () -> Unit, delete: () -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically) {
        if (cfg.connections.any { it.vpnGroup != name }) TextButton(onClick = add) {
            Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text("Add connections")
        }
        Row {
            CompactAction("Rename folder $name", Icons.Outlined.Edit, onClick = rename)
            if (cfg.canDeleteVpnFolder(name)) CompactAction("Delete folder $name", Icons.Outlined.DeleteOutline, onClick = delete)
        }
    }
}
