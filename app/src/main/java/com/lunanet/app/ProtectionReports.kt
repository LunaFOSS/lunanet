package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class ProtectionPage(val title: String) {
    DIRECT("Outside the VPN"), DNS("DNS routes"), TIMELINE("Connection timeline"),
}

@Composable
internal fun ProtectionReports(app: NetApplication, profile: Doc, page: ProtectionPage, close: () -> Unit) {
    val request = retain(page) { ReportRequest(null, HistoryQuery(), emptyMap(), page) }
    StandaloneReport(app, profile, request, close)
}

@Composable
internal fun StandaloneReport(app: NetApplication, profile: Doc, request: ReportRequest, close: () -> Unit) {
    val state by app.history.state.collectAsStateWithLifecycle()
    val settings by app.settings.collectAsStateWithLifecycle()
    val cfg = settings ?: return
    val revision by app.databases.revision.collectAsStateWithLifecycle()
    val trackers = remember(revision) { ActivityTrackers { app.noBackupFilesDir } }
    var draft by rememberMenuState<RuleDraft?>(null, profile.id)
    var deleting by rememberMenuState<String?>(null)
    NetworkReports(app, request, state, profile, trackers, { draft = it }, { deleting = it }, close)
    draft?.let { RuleEditor(app, cfg, profile, it.rule, sourceId = it.sourceId) { draft = null } }
    deleting?.let { id ->
        HistoryConfirm("Delete this event and its captured data?", "Delete", { deleting = null }) {
            app.history.delete(setOf(id))
            deleting = null
        }
    }
}

@Composable
internal fun ReportLinks(includeTimeline: Boolean, open: (ProtectionPage) -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        for (link in ProtectionPage.entries) {
            if (!includeTimeline && link == ProtectionPage.TIMELINE) continue
            TextButton({ open(link) }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text(if (link == ProtectionPage.TIMELINE) "Timeline" else link.title)
            }
        }
    }
}

internal val ProtectionPage.groupFields get() = when (this) {
    ProtectionPage.DIRECT -> listOf(
        HistoryField.DIRECT_REASON, HistoryField.APP, HistoryField.DESTINATION, HistoryField.DIRECT_IP, HistoryField.RULE,
        HistoryField.PROFILE, HistoryField.TYPE, HistoryField.NETWORK, HistoryField.SSID,
        HistoryField.TUNNEL, HistoryField.PORT, HistoryField.PROTOCOL, HistoryField.STATUS,
        HistoryField.DNS_RULE, HistoryField.DAY, HistoryField.DEVICE, HistoryField.DEVICE_SERVICE, HistoryField.DEVICE_PATH,
    )
    ProtectionPage.DNS -> listOf(
        HistoryField.DNS_PATH, HistoryField.DNS_RESOLVER, HistoryField.DNS_SOURCE, HistoryField.DNS_ATTEMPT,
        HistoryField.DNS_RULE, HistoryField.DNS_TRANSPORT, HistoryField.DNS_RESPONSE, HistoryField.TUNNEL, HistoryField.APP,
        HistoryField.DOMAIN, HistoryField.PROFILE, HistoryField.NETWORK, HistoryField.SSID, HistoryField.STATUS,
        HistoryField.RULE, HistoryField.DAY, HistoryField.DEVICE,
    )
    ProtectionPage.TIMELINE -> emptyList()
}

internal fun ProtectionPage.query(period: HistoryQuery, attempts: Boolean) = when (this) {
    ProtectionPage.DIRECT -> {
        val state = if (attempts) DirectState.ATTEMPT else DirectState.USED
        period.copy(exact = period.exact + (HistoryField.DIRECT_STATE to state.name))
    }
    ProtectionPage.DNS -> period.withKind(HistoryFilter.DNS)
    ProtectionPage.TIMELINE -> period
}

@Composable
internal fun ProtectionReport(
    context: ReportContext, page: ProtectionPage, rows: List<HistoryEntry>?, initialPeriod: HistoryQuery,
    subject: ReportSubject?, refresh: (() -> Unit)?, close: () -> Unit,
) {
    if (page == ProtectionPage.TIMELINE) {
        ConnectionTimeline(context, initialPeriod, close)
        return
    }
    var period by remember { mutableStateOf(initialPeriod) }
    var selection by rememberTransientMenuState<Pair<HistoryQuery, String>?>(null, context.snapshot)
    ReportGroups(context, rows, period, page.groupFields.first(), close, change = { period = it },
        refresh = refresh, parent = subject, routePage = page, evidence = { query, title -> selection = query to title })
    selection?.let { (query, title) ->
        val result by key(query, context.snapshot) {
            produceState<ReportEvidence?>(null) {
                val snapshot = context.snapshot ?: return@produceState
                if (rows != null) value = withContext(Dispatchers.Default) {
                    ReportEvidence(title, snapshot.select(query, rows).matching, query, showRoute = true)
                }
            }
        }
        ReportRecords(context, subject, title, result) { selection = null }
    }
}
