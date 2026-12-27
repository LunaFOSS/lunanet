package com.lunanet.app

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal fun HostsImportPage(
    app: NetApplication, cfg: Doc, p: Doc, group: String, onSaved: (String) -> Unit, close: () -> Unit,
) {
    val documents = LocalDocuments.current
    var source by retain(p.id) { mutableStateOf<Uri?>(null) }
    var file by retain(p.id) { mutableStateOf<HostsFile?>(null) }
    var error by retain(p.id) { mutableStateOf("") }
    val uri = source
    if (uri != null) LaunchedEffect(uri) {
        try {
            file = withContext(Dispatchers.IO) {
                val bytes = app.readDocument(uri, 2_000_000)
                parseHosts(bytes.decodeToString(throwOnInvalidSequence = true))
            }
        } catch (e: Exception) {
            ensureActive()
            error = if (e is InvalidSettings) e.message.orEmpty() else "Couldn’t read this file as UTF-8 text."
        }
        source = null
    }
    RulePage("Import hosts file", close) {
        val preview = file
        fun chooseFile() {
            documents.read {
                error = ""
                file = null
                source = it
            }
        }
        if (preview == null) {
            Panel {
                Line("Choose a file", "UTF-8 text · Up to 2 MB", Icons.Outlined.FileOpen,
                    onClick = if (uri == null) ::chooseFile else null)
                if (uri != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (error.isNotEmpty()) RuleWarning(error)
            Caption("Start each line with an IP address followed by one or more names. Use # for comments.")
            Section("Example line")
            Text("192.168.1.42  nas.home  files.home")
            Caption("Luna turns 0.0.0.0, :: and loopback addresses into DNS blocks.")
        } else key(preview) {
            var folder by retain { mutableStateOf(group) }
            var first by retain { mutableStateOf(false) }
            var enabled by retain { mutableStateOf(true) }
            PageColumns(first = {
                HostsReview(preview)
            }, second = {
                val count = preview.rules.size
                val label = if (count == 1) "1 rule" else "$count rules"
                Section("Add $label to ${p.name}")
                Caption("These rules change DNS for exact names only. Names with the same answer share a rule.")
                RuleGroupField(p, folder) { folder = it }
                if ((p.optJSONArray("rules")?.length() ?: 0) > 0) {
                    Toggle("Run imported rules first", "The first DNS answer wins. A matching block takes priority.", first) { first = it }
                }
                Toggle("Enabled after import", "", enabled) { enabled = it }
                val destination = folder
                val runFirst = first
                val activate = enabled
                SavePolicy(app, p, { onSaved(preview.rules.first().id) }, title = "Import $label", previewRulesIn = cfg) { cur ->
                    if (cur.opt("rules") !== p.opt("rules") || cur.opt("ruleFolders") !== p.opt("ruleFolders"))
                        throw InvalidSettings("The rules changed. Review the import again.")
                    preview.applyTo(cur, destination, runFirst, activate)
                }
                TextButton(onClick = ::chooseFile) { Text("Choose a different file") }
            })
        }
    }
}

@Composable
private fun HostsReview(file: HostsFile) {
    val answers = file.entries.size - file.blocks
    val blocks = file.blocks
    Section(listOfNotNull(
        if (answers == 0) null else if (answers == 1) "1 local answer" else "$answers local answers",
        if (blocks == 0) null else if (blocks == 1) "1 DNS block" else "$blocks DNS blocks",
    ).joinToString(" · "))
    if (file.skipped != 0) Caption("System aliases skipped · ${file.skipped}")
    var query by remember { mutableStateOf("") }
    if (file.entries.size > 8) SearchField("Search names and addresses", query) { query = it }
    val matches = remember(file, query) {
        val term = query.trim().lowercase()
        if (term.isEmpty()) file.entries else file.entries.filter { term in it.name || it.answer.contains(term, true) }
    }
    if (matches.isEmpty()) Caption("No matches")
    else Panel {
        key(query) {
            CaptureList {
                items(matches, key = { it.name }) { entry ->
                    Line(entry.name, entry.answer.ifEmpty { "Block DNS" })
                }
            }
        }
    }
}
