package com.lunanet.app

import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Rule
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import java.time.ZoneId

@Composable
internal fun IpExplorer(initial: String = "", close: () -> Unit) {
    Sheet("IP and ASN explorer", close) { IpExplorerContent(initial) }
}

@Composable
internal fun IpExplorerContent(initial: String = "") {
    val keyboard = LocalSoftwareKeyboardController.current
    var input by retain(initial) { mutableStateOf(initial) }
    var search by retain(initial) { mutableStateOf(initial) }
    Field("IP address, ASN or operator", input, placeholder = "e.g. 1.1.1.1, AS13335 or Cloudflare") {
        input = it
        search = ""
    }
    MainButton("Search", input.isNotBlank(), Icons.Outlined.Search) {
        keyboard?.hide()
        search = input.trim()
    }
    if (search.isBlank()) return Caption("Search the local ASN database and your saved Activity. No requests leave this device.")
    val target = remember(search) { explorerTarget(search) }
        ?: return Caption("Enter an IPv4 or IPv6 address, an ASN between 1 and 4294967295, or at least two characters of an operator name.")
    val app = LocalContext.current.applicationContext as NetApplication
    val settings by app.settings.collectAsStateWithLifecycle()
    val cfg = settings ?: return
    val env by app.environment.collectAsStateWithLifecycle()
    val applied by app.appliedPolicy.collectAsStateWithLifecycle()
    val profile = remember(cfg, env, applied) { cfg.currentProfile(env, applied?.profile) }
    val databases = ipDatabases()
    var trail by rememberMenuState(emptyList<ReportSubject>(), target)
    var report by rememberMenuState<ReportRequest?>(null, profile.id)
    var draft by rememberMenuState<Doc?>(null, profile.id)
    val explore: (ReportSubject) -> Unit = { next ->
        val index = trail.indexOf(next)
        trail = when {
            next == target && target.field != HistoryField.OPERATOR -> emptyList()
            index >= 0 -> trail.take(index + 1)
            else -> trail + next
        }
    }
    val create: (Doc) -> Unit = { template -> draft = template.change("id" to newId()) }

    key(target, databases) {
        ExplorerResult(app, databases, profile, target, target.field == HistoryField.OPERATOR, explore, create) { report = it }
    }
    trail.lastOrNull()?.let { selected ->
        key(selected, databases) {
            Sheet(selected.value, { trail = emptyList() }, back = { trail = trail.dropLast(1) }) {
                ExplorerResult(app, databases, profile, selected, false, explore, create) { report = it }
            }
        }
    }
    report?.let { StandaloneReport(app, profile, it) { report = null } }
    draft?.let { RuleEditor(app, cfg, profile, it) { draft = null } }
}

@Composable
private fun ExplorerResult(
    app: NetApplication, databases: IpDatabases, profile: Doc, target: ReportSubject, suggestions: Boolean,
    explore: (ReportSubject) -> Unit, create: (Doc) -> Unit, report: (ReportRequest) -> Unit,
) {
    var error by remember { mutableStateOf(false) }
    val result by produceState<ExplorerNetworks?>(null) {
        try {
            value = withContext(Dispatchers.Default) {
                checkNotNull(databases.database(NetworkDatabase.ASN)).explore(target, suggestions) { ensureActive() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = true
        }
    }
    val networks = result
    when {
        error -> Caption("Couldn’t read the ASN database. Check it under Tools → Offline databases.")
        networks == null && target.field == HistoryField.IP -> DelayedProgress()
        networks == null -> {
            Caption(if (suggestions) "Finding operators…" else "Looking up network ranges…")
            DelayedProgress()
        }
        suggestions -> {
            if (networks.related.isEmpty()) return Caption("No matching operators in ${networks.provider}.")
            Section("Operators")
            Panel { RelatedNetworks(networks, explore) }
        }
        else -> NetworkDetails(target, networks, explore)
    }
    if (suggestions) return
    val template by produceState<Doc?>(null) { value = target.query.reportRule(emptyList(), emptyMap()) }
    if (target.field in reportFields || template != null) Panel {
        if (target.field in reportFields) {
            Line("Network report", target.value, Icons.Outlined.Assessment, { report(ReportRequest(target, HistoryQuery(), emptyMap())) })
            if (template != null) HorizontalDivider()
        }
        template?.let { Line("Create a rule", joinFields(profile.name, target.value), Icons.AutoMirrored.Outlined.Rule, { create(it) }) }
    }
    if (target.field == HistoryField.IP || !error) ExplorerConnections(app, databases, target, explore, report)
}

@Composable
private fun NetworkDetails(target: ReportSubject, networks: ExplorerNetworks, explore: (ReportSubject) -> Unit) {
    if (target.field == HistoryField.IP) {
        Panel {
            CopyAddress("IP address", target.value)
            if (!networks.publicAddress) {
                Caption("This address is outside the public IP ranges Luna looks up.")
                return@Panel
            }
            NetworkOwner(target.value, showUnknown = true, showOperator = false)
            networks.prefix?.let {
                CopyAddress("ASN database prefix", it.cidr, joinFields(it.cidr, it.interval()))
            } ?: Caption("No ASN record for this IP address.")
            RelatedNetworks(networks, explore)
        }
    } else {
        Panel {
            CopyAddress(if (target.field == HistoryField.ASN) "Autonomous system" else "Operator", target.value)
            RelatedNetworks(networks, explore)
        }
        if (networks.ipv4.count + networks.ipv6.count == 0) return Caption("No ranges found in ${networks.provider}.")
        DisclosureGroup {
            Ranges("IPv4", networks.ipv4)
            Ranges("IPv6", networks.ipv6)
        }
    }
    if (networks.publicAddress) Caption("Prefixes come from ${networks.provider} and can differ from live routing announcements.")
}

@Composable
private fun RelatedNetworks(networks: ExplorerNetworks, explore: (ReportSubject) -> Unit) {
    if (networks.related.isEmpty()) return
    val related = networks.related.take(100)
    CaptureList {
        items(related) { item ->
            Line(item.value, if (item.field == HistoryField.ASN) "Explore ASN" else "Explore operator", onClick = { explore(item) })
        }
    }
    if (networks.related.size > 100) Caption("Showing the first 100 matches. Try a more specific search.")
}

private fun Subnet.interval() = "${first.address} – ${last.address}"

@Composable
private fun Ranges(family: String, ranges: ExplorerRanges) {
    if (ranges.count == 0) return
    Disclosure("$family ranges", if (ranges.count > ranges.sample.size) "First ${ranges.sample.size} of ${ranges.count}"
        else ranges.count.toString()) {
        CaptureList {
            items(ranges.sample) { CopyAddress(it.cidr, it.cidr, it.interval()) }
        }
    }
}

@Composable
private fun ExplorerConnections(
    app: NetApplication, databases: IpDatabases, target: ReportSubject,
    explore: (ReportSubject) -> Unit, report: (ReportRequest) -> Unit,
) {
    val state by app.history.state.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    Section("Connections in Activity")
    state.error?.let { return Caption(it) }
    if (!state.ready) HistoryProgress(state)
    if (!state.recordingReady) return

    // Keep one snapshot while VPN byte counts change. Drop it after cleanup,
    // once the full history is available, or when the user asks for fresh totals.
    val result = key(state.sessionStart, state.ready, state.removalRevision, refresh) {
        produceState<ExplorerActivity?>(null) {
            value = withContext(Dispatchers.Default) {
                val lookups = ActivityLookups(databases, ActivityTrackers { app.noBackupFilesDir })
                val scan = HistoryScan(System.currentTimeMillis(), ZoneId.systemDefault(), lookups = lookups)
                target.explorerActivity(app.history.state.value.events, scan) { ensureActive() }
            }
        }.value
    } ?: return DelayedProgress()
    val total = result.total
    fun records(query: HistoryQuery, title: String) = report(ReportRequest(null, query, emptyMap(), recordsTitle = title))
    Panel {
        if (total.count == 0) Caption(if (state.ready) "No recorded connections." else "No matches in recent Activity.")
        else {
            DetailField("Downloaded", trafficBytes(total.down))
            DetailField("Uploaded", trafficBytes(total.up))
            DetailField("Last seen", timestamp(total.newest))
            if (total.blocked + total.failed > 0) DetailField("Outcomes", "${total.blocked} blocked · ${total.failed} failed")
            Line("View connections", requestCount(total.count), Icons.Outlined.History, { records(result.query, target.value) })
        }
        TextButton({ refresh++ }) { Text("Refresh totals") }
    }
    DisclosureGroup {
        for (group in result.groups) {
            val field = group.field
            Disclosure(reportBreakdowns.getValue(field), if (group.top.size == group.count) group.count.toString()
                else "Top ${group.top.size} of ${group.count} by data") {
                if (field == HistoryField.DOMAIN && total.inferred > 0) Caption("≈ includes names inferred from DNS.")
                for ((name, summary) in group.top) {
                    val label = when {
                        field == HistoryField.APP -> appDisplayName(name)
                        field == HistoryField.DOMAIN && summary.inferred > 0 -> "≈ $name"
                        else -> name
                    }
                    Line(label, joinFields(trafficBytes(summary.up + summary.down), requestCount(summary.count)), onClick = {
                        if (field == HistoryField.IP) explore(ReportSubject(field, name))
                        else records(result.query.copy(exact = result.query.exact + (field to name)), label)
                    })
                }
            }
        }
    }
}
