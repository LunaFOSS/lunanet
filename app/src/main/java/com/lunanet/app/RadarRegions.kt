package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal enum class RadarPicker { REGIONS, IMPORT }
internal enum class RadarAction { DOWNLOAD, IMPORT, TRIM }

@Composable
internal fun RadarRegions(
    mode: RadarPicker, installed: Set<String>, route: DatabaseRoute?, close: () -> Unit,
    apply: (RadarAction, Set<String>) -> Unit,
) {
    var selected by remember(installed) { mutableStateOf(installed.ifEmpty { setOf("US") }) }
    var confirm by rememberMenuState<RadarAction?>(null, key = route?.id)
    val removed = installed - selected
    val adding = !installed.containsAll(selected)
    val importing = mode == RadarPicker.IMPORT
    fun choose(action: RadarAction) {
        if (removed.isEmpty()) apply(action, selected) else confirm = action
    }

    SheetFrame("Tracker Radar regions", close) {
        @Composable
        fun summary() {
            Caption(if (importing) "Choose which website samples to keep from the Tracker Radar ZIP."
                else "Each region covers a different sample of websites. Luna keeps only the samples you choose.")
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${selected.size} of ${radarRegions.size} selected", Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall)
                val all = selected.size == radarRegions.size
                TextButton({ selected = if (all) emptySet() else radarRegions }) {
                    Text(if (all) "Clear all" else "Select all")
                }
            }
        }
        @Composable
        fun regions() {
            Panel {
                for (code in radarRegions) {
                    val checked = code in selected
                    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .toggleable(checked, role = Role.Checkbox) {
                            selected = if (it) selected + code else selected - code
                        }, verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                            Text(countryLabel(code))
                            if (code in installed) HistoryCaption("On device")
                        }
                        Checkbox(checked, onCheckedChange = null)
                    }
                }
            }
        }
        @Composable
        fun actions() {
            when {
                importing -> MainButton("Choose ZIP", enabled = selected.isNotEmpty()) { choose(RadarAction.IMPORT) }
                selected.isEmpty() -> Caption("Choose at least one region to keep.")
                !adding && removed.isEmpty() -> MainButton("Done", onClick = close)
                !adding -> MainButton("Remove unselected regions") { choose(RadarAction.TRIM) }
                route != null -> {
                    Text("Full ZIP · about ${DatabaseSource.RADAR.downloadSize} via ${route.label}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    MainButton("Download") { choose(RadarAction.DOWNLOAD) }
                    TextButton({ choose(RadarAction.IMPORT) }, Modifier.fillMaxWidth()) { Text("Import ZIP") }
                }
                else -> {
                    HistoryCaption("Choose a download connection on the database page or import a file offline.")
                    MainButton("Import ZIP") { choose(RadarAction.IMPORT) }
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (landscapeWindow() && maxWidth >= 540.dp) {
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f)) { Page { summary(); actions() } }
                    Box(Modifier.weight(1f)) { Page { regions() } }
                }
            } else {
                Column {
                    Box(Modifier.weight(1f)) { Page { summary(); regions() } }
                    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) { actions() }
                }
            }
        }
    }
    confirm?.let { action ->
        val names = removed.joinToString { countryName(it) }
        val question = if (action == RadarAction.TRIM) "Remove website samples for $names?"
            else "Remove website samples for $names once the new data is installed?"
        HistoryConfirm(question, if (action == RadarAction.TRIM) "Remove" else "Continue", { confirm = null }) {
            confirm = null
            apply(action, selected)
        }
    }
}
