package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray

@Composable
internal fun rememberDomainCatalog(): DomainCatalog? {
    val catalog by produceState<DomainCatalog?>(null) {
        value = withContext(Dispatchers.Default) { DomainCatalog.bundled }
    }
    return catalog
}

internal data class DomainReport(
    val blocks: List<String>, val allows: List<String>, val publicDomain: String,
    val apps: List<Pair<String, Int>>, val inferred: Boolean,
    val connections: List<String>, val answers: List<String>,
)

internal fun domainReport(name: String, profile: Doc?, events: List<HistoryEntry>): DomainReport {
    // Send only the enabled lists to the local parser. A rule or allowlist
    // may have changed since the event was recorded.
    val lists = profile?.rows("lists").orEmpty().filter { it.optBoolean("enabled") }
    val payload = doc("profile" to doc("lists" to JSONArray(lists)))
    val result = Native.request("domainInfo", doc("text" to name, "settings" to payload))
    var inferred = false
    val counts = mutableMapOf<String, Int>()
    val connections = linkedSetOf<String>()
    val answers = linkedSetOf<String>()
    for (event in events) {
        if (!event.domain.equals(name, ignoreCase = true)) continue
        inferred = inferred || event.inferred
        if (event.dns) answers.addAll(event.dnsAnswers)
        else if (event.ip.isNotBlank()) connections.add(event.ip)
        counts[event.app] = (counts[event.app] ?: 0) + event.count
    }
    return DomainReport(result.values("blocks"), result.values("allows"), result.text("publicDomain"),
        counts.toList().sortedByDescending { it.second }, inferred,
        connections.toList(), answers.toList())
}

@Composable
internal fun DomainInfo(
    name: String, match: DomainMatch?, profile: Doc?, history: ActivityRecords?,
    inferred: Boolean = false, manual: Boolean = false,
) = key(name, profile) {
    val app = LocalContext.current.applicationContext as NetApplication
    val revision by app.databases.revision.collectAsStateWithLifecycle()
    val trackers by produceState<List<TrackerReport>>(emptyList(), revision) {
        if (manual) delay(350)
        value = withContext(Dispatchers.IO) { trackerReports(app.noBackupFilesDir, name) }
    }
    var failed by remember { mutableStateOf(false) }
    val report by produceState<DomainReport?>(null) {
        if (manual) delay(350)
        value = withContext(Dispatchers.Default) {
            try { domainReport(name, profile, history?.state?.value?.events.orEmpty()) }
            catch (_: InvalidSettings) { null }
        }
        failed = value == null
    }
    if (!manual) DetailField(if (inferred) "≈ Inferred name" else "Domain", name)
    if (match == null) {
        if (trackers.isEmpty()) Caption("No match in AdGuard’s offline directory.")
    } else {
        DetailField("Service", match.service)
        DetailField("Company", match.company)
        DetailField("Category", match.category.title)
        DetailField("Typical use", match.typicalUse)
        if (!match.domain.equals(name.removeSuffix("."), true)) DetailField("Matched domain", match.domain)
        HistoryCaption("AdGuard CompaniesDB · Offline")
    }
    for (tracker in trackers) key(tracker.source) { TrackerDetails(tracker) }
    if (failed) RuleWarning("Couldn’t check this profile’s lists.")
    report?.let { info ->
        AddressLocations(if (info.inferred) "Connections in history · includes inferred names" else "Connections in history", info.connections)
        AddressLocations("DNS answers in history", info.answers)
        if (manual && info.connections.isEmpty() && info.answers.isEmpty()) {
            Caption("No addresses in history. Run a DNS lookup to see server locations.")
        }
        if (info.blocks.isNotEmpty() || info.allows.isNotEmpty()) {
            Section("Matching lists · " + profile?.name.orEmpty())
            DetailField("Blocklists", info.blocks.joinToString("\n"))
            DetailField("Allowlists", info.allows.joinToString("\n"))
        }
        if (info.apps.isNotEmpty()) {
            val count = if (info.apps.size == 1) "1 app" else "${info.apps.size} apps"
            Disclosure("Apps in history", joinFields(count, if (info.inferred) "≈ Includes inferred names" else "")) {
                ScrollList(Modifier.fillMaxWidth().heightIn(max = 300.dp), contentPadding = PaddingValues(end = 12.dp)) {
                    items(info.apps.size) { index ->
                        val (pkg, count) = info.apps[index]
                        Line(appDisplayName(pkg), requestCount(count), leading = { AppIcon(pkg) })
                    }
                }
            }
        }
        if (info.publicDomain.isNotBlank()) ExternalReports(info.publicDomain, match)
    }
}

@Composable
private fun ExternalReports(domain: String, match: DomainMatch?) {
    val browser = LocalUriHandler.current
    var error by remember { mutableStateOf(false) }
    fun open(url: String) {
        try {
            browser.openUri(url)
            error = false
        } catch (_: IllegalArgumentException) {
            error = true
        } catch (_: SecurityException) {
            error = true
        }
    }
    val tracker = match?.trackerPage
    Section("Open in browser")
    Line("Netify", domain, onClick = { open("https://www.netify.ai/resources/domains/$domain") }) {
        Icon(Icons.AutoMirrored.Outlined.OpenInNew, null)
    }
    if (tracker != null) {
        Line("WhoTracks.Me", match.service, onClick = { open("https://www.ghostery.com/whotracksme/trackers/$tracker") }) {
            Icon(Icons.AutoMirrored.Outlined.OpenInNew, null)
        }
    }
    if (error) RuleWarning("Couldn’t open a browser.")
}
