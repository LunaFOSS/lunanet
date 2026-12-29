package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal class DatabaseVisit {
    val sheet = SheetVisit()
    var route by mutableStateOf<String?>(null)
}

internal data class DownloadChoices(val epoch: Long, val names: Map<String, String>, val preferred: String)

internal fun downloadChoices(menu: Doc, profile: Doc): DownloadChoices {
    val names = menu.rows("Routes").filter {
        val id = it.text("ID")
        it.optBoolean("Registration") && (if (id == "direct") !profile.optBoolean("noDirect") else id in profile.activeIds)
    }.associate { it.text("ID") to it.text("Name") }
    val preferred = profile.internet.takeIf { it == menu.text("Default") && it in names }.orEmpty()
    return DownloadChoices(menu.optLong("Epoch"), names, preferred)
}

// A protection can restrict one publisher without restricting the others.
// Share the picker, but use each publisher's own eligible routes and epoch.
internal data class PublisherRoutes(private val menus: Map<String, DownloadChoices>) {
    val names = buildMap<String, String> { menus.values.forEach { putAll(it.names) } }
    val preferred = menus.values.firstOrNull { it.preferred.isNotEmpty() }?.preferred.orEmpty()

    fun route(source: DatabaseSource, id: String): DatabaseRoute? {
        val menu = menus[source.host] ?: return null
        return DatabaseRoute(id, menu.epoch, menu.names[id] ?: return null)
    }
}

@Composable
internal fun DatabaseScreen(
    app: NetApplication, cfg: Doc, profile: Doc, running: Boolean, visit: DatabaseVisit,
    home: () -> Unit, close: () -> Unit,
) {
    val store = app.databases
    val progress by store.progress.collectAsStateWithLifecycle()
    val revision by store.revision.collectAsStateWithLifecycle()
    val files by key(revision) {
        produceState<Map<DatabaseSource, DatabaseFile>>(emptyMap()) {
            value = withContext(Dispatchers.IO) { DatabaseSource.entries.associateWith(store::inspect) }
        }
    }
    // Reading the route menu is local. The engine checks the selected route
    // and epoch again for each publisher before sending any requests.
    val routes by key(running, profile) {
        produceState<PublisherRoutes?>(null) {
            val publishers = DatabaseSource.entries.map { it.host }.distinct()
            while (running) {
                value = withContext(Dispatchers.IO) {
                    PublisherRoutes(publishers.associateWith { host ->
                        try { downloadChoices(Native.request("lookupOptions", doc("text" to host)), profile) }
                        catch (_: InvalidSettings) { DownloadChoices(0, emptyMap(), "") }
                    })
                }
                delay(5_000)
            }
        }
    }
    val busy = progress?.active == true
    val choices = routes?.names.orEmpty()
    val id = visit.route ?: routes?.preferred.orEmpty()
    val documents = LocalDocuments.current
    var remove by rememberMenuState<DatabaseSource?>(null)
    var picker by rememberMenuState<RadarPicker?>(null)
    val radar = DatabaseSource.RADAR
    val installed = files[radar]?.regions.orEmpty()
    fun importFile(source: DatabaseSource, regions: Set<String>? = null) {
        if (source == DatabaseSource.MAC) return documents.import { uris ->
            store.importVendorFiles(uris.map { uri -> { requireNotNull(app.contentResolver.openInputStream(uri)) } })
        }
        documents.read { uri ->
            store.importFile(source, regions) { requireNotNull(app.contentResolver.openInputStream(uri)) }
        }
    }
    Sheet("Offline databases", close, visit.sheet) {
        Panel {
            when {
                !running -> Line("Start Luna Net to download", "You can import files offline.") {
                    TextButton(home) { Text("Go to Home") }
                }
                routes == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                choices.isEmpty() -> Line("No available connection with DNS")
                busy -> Line("Download through", progress?.route ?: choices[id] ?: "Unavailable")
                else -> RoutePick(cfg, "Download through", id, mapOf("" to "Choose a connection") + choices, profile = profile) {
                    visit.route = it
                }
            }
            if (!busy && id in choices && profile.onDemandMinutes(id) > 0)
                Caption("Downloading starts this VPN if needed.")
        }
        @Composable
        fun sourcePanel(sources: List<DatabaseSource>) {
            Panel {
                for ((index, source) in sources.withIndex()) {
                    if (index > 0) HorizontalDivider()
                    val route = routes?.route(source, id)
                    DatabaseRow(source, files[source], progress, enabled = route != null && !busy,
                        download = {
                            if (source == radar && installed.isEmpty()) picker = RadarPicker.REGIONS
                            else if (route != null) store.download(source, route)
                        },
                        import = {
                            if (source == radar) picker = RadarPicker.IMPORT else importFile(source)
                        }, remove = { remove = source }, cancel = store::cancel)
                    if (!busy && id in choices && route == null)
                        HistoryCaption("Unavailable for ${source.host} on this connection.")
                    if (source == radar && files[radar] != null && !busy) {
                        val detail = when (installed.size) {
                            0 -> ""
                            1, 2 -> installed.joinToString { countryLabel(it) }
                            radarRegions.size -> "All ${installed.size} regions"
                            else -> "${installed.size} regions"
                        }
                        Line(if (installed.isEmpty()) "Choose regions" else "Website samples", detail,
                            Icons.Outlined.Public, onClick = { picker = RadarPicker.REGIONS })
                    }
                }
            }
        }
        val wide = widePage()
        PageColumns(first = {
            if (wide) {
                Section("IP details")
                HistoryCaption("DB-IP Lite")
            } else Section("IP details · DB-IP Lite")
            sourcePanel(DatabaseSource.entries.filter { it.ip != null })
        }, second = {
            Section("Tracker details")
            HistoryCaption("Noncommercial use only · CC BY-NC-SA 4.0")
            sourcePanel(listOf(DatabaseSource.GHOSTERY, radar))
            Section("Device details")
            sourcePanel(listOf(DatabaseSource.MAC))
        })
        DatabaseLicenses()
    }
    picker?.let { mode ->
        val route = routes?.route(radar, id)
        RadarRegions(mode, installed, route, close = { picker = null }) { action, regions ->
            picker = null
            when (action) {
                RadarAction.IMPORT -> importFile(radar, regions)
                RadarAction.DOWNLOAD -> if (route != null) store.download(radar, route, regions)
                RadarAction.TRIM -> store.keepRadarRegions(regions)
            }
        }
    }
    remove?.let { source ->
        val question = if (source.included) "Restore the included ${source.title} file?" else "Remove ${source.title}?"
        HistoryConfirm(question, if (source.included) "Restore" else "Remove", { remove = null }) {
            remove = null
            store.remove(source)
        }
    }
}

@Composable
private fun DatabaseRow(
    source: DatabaseSource, file: DatabaseFile?, progress: DatabaseProgress?, enabled: Boolean,
    download: () -> Unit, import: () -> Unit, remove: () -> Unit, cancel: () -> Unit,
) {
    var menu by rememberMenuState(false)
    val status = progress?.takeIf { it.source == source }
    val updating = source.included || file?.installed == true
    val action = if (updating) "Update" else "Download"
    Column(Modifier.padding(vertical = 9.dp)) {
        Text(source.title, style = MaterialTheme.typography.titleMedium)
        HistoryCaption(source.summary)
        Row(verticalAlignment = Alignment.CenterVertically) {
            val info = when {
                file == null -> "Loading…"
                file.info.isNotEmpty() -> file.info
                else -> "About ${source.downloadSize}"
            }
            Column(Modifier.weight(1f)) {
                if (status?.active != true) HistoryCaption(info)
                if (status != null) {
                    val bytes = if (status.bytes > 0) " · ${trafficBytes(status.bytes)}" else ""
                    Text(status.message + bytes, style = MaterialTheme.typography.bodySmall,
                        color = if (status.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
            }
            if (status?.active == true) {
                if (status.cancellable) TextButton(cancel) { Text("Cancel") }
            } else {
                TextButton(download, enabled = enabled && file != null,
                    modifier = Modifier.semantics { contentDescription = "$action ${source.title}" }) { Text(action) }
                Box {
                    CompactAction("Manage ${source.title}", Icons.Outlined.MoreVert,
                        enabled = progress?.active != true && file != null) { menu = true }
                    if (menu) DialogBack { menu = false }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        val mac = source == DatabaseSource.MAC
                        DropdownMenuItem(text = { Text(if (mac) "Import CSV files" else "Import file") }, leadingIcon = { Icon(Icons.Outlined.FolderOpen, null) },
                            onClick = { menu = false; import() })
                        val format = when {
                            mac -> "Select up to four IEEE CSV files together to replace the list."
                            source.ip == null -> "GitHub source ZIP"
                            else -> "DB-IP or GeoLite2 · .mmdb or .mmdb.gz"
                        }
                        HistoryCaption(format, Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp))
                        if (file?.installed == true) {
                            HorizontalDivider()
                            val title = if (source.included) "Restore included file" else "Remove"
                            DropdownMenuItem(text = { Text(title) }, leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null) },
                                onClick = { menu = false; remove() })
                            HistoryCaption("On device · ${trafficBytes(file.size)}",
                                Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp))
                        }
                    }
                }
            }
        }
        if (status?.active == true) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun DatabaseLicenses() {
    val browser = LocalUriHandler.current
    var error by remember { mutableStateOf(false) }
    Disclosure("Sources and licenses") {
        @Composable
        fun link(name: String, url: String) {
            Line(name, onClick = {
                try { browser.openUri(url); error = false }
                catch (_: Exception) { error = true }
            }) { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null) }
        }
        link("DB-IP.com · Lite databases", "https://db-ip.com/db/lite.php")
        link("CC BY 4.0", "https://creativecommons.org/licenses/by/4.0/")
        HorizontalDivider()
        link("Ghostery TrackerDB", "https://github.com/ghostery/trackerdb")
        link("DuckDuckGo Tracker Radar", "https://github.com/duckduckgo/tracker-radar")
        link("CC BY-NC-SA 4.0", "https://creativecommons.org/licenses/by-nc-sa/4.0/")
        HistoryCaption("Luna extracts domain details for local use and discards the ZIP files.")
        HorizontalDivider()
        link("IEEE Registration Authority", "https://standards.ieee.org/products-programs/regauth/")
        HistoryCaption("MAC vendors combines MA-L, MA-M, MA-S and IAB. Lookups stay on your device.")
        if (error) RuleWarning("Couldn’t open a browser.")
    }
}
