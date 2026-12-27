package com.lunanet.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.NavigateBefore
import androidx.compose.material.icons.automirrored.outlined.NavigateNext
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun PacketFieldPicker(fields: List<PacketField>, mark: IntRange?, reveal: (IntRange) -> Unit) {
    var open by rememberMenuState(false)
    val layers = remember(fields) { fields.groupBy { it.layer } }
    val current = remember(fields, mark) { fields.fieldAt(mark) }
    val index = fields.indexOf(current)
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = "Choose packet field") {
            open = true
        }, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (current == null) "Packet fields" else "${current.layer} · ${current.name}",
                    style = MaterialTheme.typography.titleSmall, color = colors.primary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(current?.value ?: layers.keys.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.Outlined.ExpandMore, null, tint = colors.primary)
        }
        if (current != null) {
            CompactAction("Previous field", Icons.AutoMirrored.Outlined.NavigateBefore, enabled = index > 0) {
                reveal(fields[index - 1].range)
            }
            CompactAction("Next field", Icons.AutoMirrored.Outlined.NavigateNext, enabled = index < fields.lastIndex) {
                reveal(fields[index + 1].range)
            }
        }
    }
    if (open) Sheet("Packet fields", { open = false }) {
        Caption("Select a field to highlight its bytes.")
        DisclosureGroup {
            for ((layer, items) in layers) {
                Disclosure(layer, "${items.size} " + if (items.size == 1) "field" else "fields",
                    initiallyOpen = layer == current?.layer) {
                    for (field in items) {
                        val active = field === current
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { selected = active }
                            .clickable(role = Role.Button) {
                                reveal(field.range)
                                open = false
                            }, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(field.name, style = MaterialTheme.typography.titleSmall,
                                    color = if (active) colors.primary else colors.onSurface)
                                Text(field.value, style = MaterialTheme.typography.bodyMedium)
                                HistoryCaption(byteRangeLabel(field.range, 0))
                            }
                            if (active) Icon(Icons.Outlined.Check, null, tint = colors.primary)
                        }
                    }
                }
            }
        }
    }
}
