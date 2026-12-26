package com.lunanet.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class OldDestination(val kind: String, val value: String) {
    val label = when (kind) {
        "name" -> "Device name"
        "suffix" -> "DNS suffix"
        "address" -> "Address or subnet"
        else -> error("Unknown destination type")
    }
}

@Composable
internal fun OldDestinationsSheet(
    app: NetApplication, network: TailRuleNetwork, close: () -> Unit, request: (String, Doc) -> Doc,
) {
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<OldDestination>?>(null) }
    var confirm by remember { mutableStateOf<OldDestination?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }

    // One operation at a time. An updated device list must never repeat a deletion.
    fun load(forget: OldDestination? = null) {
        if (busy) return
        busy = true
        confirm = null
        error = null
        scope.launch {
            try {
                entries = withContext(Dispatchers.IO) {
                    val args = doc("id" to network.id)
                    val reply = if (forget == null) request("remembered", args) else {
                        request("forgetDestination", args.put("record", forget.kind).put("text", forget.value))
                    }
                    reply.rows("items").map { OldDestination(it.getString("Kind"), it.getString("Value")) }
                }
                if (forget != null) app.changes.trySend(Unit)
            } catch (_: Exception) {
                ensureActive()
                entries = null
                error = if (forget == null) "Couldn’t load old destinations."
                    else "Couldn’t forget this destination. Refresh the list to check what changed."
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(network.remembered) {
        if (entries?.size != network.remembered) load()
    }

    val rows = entries
    val results = remember(rows, query) { rows?.filter { it.value.contains(query.trim(), ignoreCase = true) }.orEmpty() }
    SheetFrame("Old destinations", close, visit = remember { SheetVisit() }, titleAction = {
        CompactAction("Refresh old destinations", Icons.Outlined.Refresh, enabled = !busy) { load() }
    }) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        SheetList {
            item {
                Section(network.name)
                Caption("Automatic routing blocks these destinations because the network no longer lists them.")
                if ((rows?.size ?: 0) > 10 || query.isNotBlank()) Field("Search destinations", query) { query = it }
                error?.let { RuleWarning(it) }
                if (rows != null && results.isEmpty()) {
                    Line(if (rows.isEmpty()) "No old destinations" else "No matches")
                }
            }
            items(results) { entry ->
                Line(entry.value, entry.label) {
                    TextButton({ confirm = entry }, enabled = !busy) { Text("Forget") }
                }
                HorizontalDivider()
            }
        }
    }
    confirm?.let { entry ->
        val target = if (entry.kind == "suffix") "names ending in .${entry.value}" else entry.value
        DecisionDialog("Forget this destination?",
            "Luna Net will stop reserving $target for ${network.name}. Another network or your default connection may handle it.",
            "Forget", { confirm = null }) { load(entry) }
    }
}
