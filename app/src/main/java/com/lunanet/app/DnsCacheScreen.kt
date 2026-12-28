package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private data class DnsClear(val title: String, val detail: String, val filter: Doc)

@Composable
internal fun DnsCacheScreen(app: NetApplication, close: () -> Unit) {
    val settings by app.settings.collectAsStateWithLifecycle()
    val cfg = settings ?: return
    val applied by app.appliedPolicy.collectAsStateWithLifecycle()
    val phase by app.phase.collectAsStateWithLifecycle()
    val env by app.environment.collectAsStateWithLifecycle()
    val profile = remember(cfg, env, applied) {
        cfg.profiles.find { it.id == applied?.profile?.id } ?: app.currentProfile(cfg, env)
    }
    var query by remember { mutableStateOf("") }
    key(phase, applied, profile.id, env.text("handle")) {
        var snapshot by remember { mutableStateOf<DnsCacheSnapshot?>(null) }
        var pending by rememberTransientMenuState<DnsClear?>(null, snapshot)
        var detail by rememberTransientMenuState<DnsCacheEntry?>(null, snapshot)
        var request by remember { mutableStateOf(Doc()) }
        var loading by remember { mutableStateOf(true) }
        var message by remember { mutableStateOf("") }
        var error by remember { mutableStateOf("") }
        LaunchedEffect(request) {
            val submitted = request
            val clearing = submitted.has("cache")
            loading = true
            message = ""
            error = ""
            try {
                val next = withContext(Dispatchers.IO) {
                    val op = if (clearing) "clearDnsCache" else "dnsCache"
                    DnsCacheSnapshot(Native.request(op, submitted))
                }
                snapshot = next
                if (clearing) message = when (next.removed) {
                    0 -> "Those entries have expired or changed. Nothing was cleared."
                    1 -> "Cleared 1 entry."
                    else -> "Cleared ${next.removed} entries."
                }
            } catch (e: InvalidSettings) {
                snapshot = null
                error = e.message ?: "Couldn’t read the DNS cache."
            } finally {
                loading = false
            }
        }
        val data = snapshot
        val names = rememberAppNames(data?.packages.orEmpty())
        val now by produceState(System.currentTimeMillis(), data) {
            val lastExpiry = data?.entries?.maxOfOrNull { it.expires } ?: 0L
            while (isActive && value < lastExpiry) {
                value = System.currentTimeMillis()
                delay(1_000)
            }
        }
        SheetFrame("DNS cache", close, titleAction = {
            if (!loading) CompactAction("Refresh DNS cache", Icons.Outlined.Refresh) { request = Doc() }
        }) {
            val active = data?.running == true && data.profile == profile.id
            val entries = data?.entries.orEmpty().filter { active && it.expires > now }
            val search = query.trim()
            val matches = if (search.isEmpty()) entries else entries.filter { it.matches(search, names, now) }
            SheetList {
                item {
                    DnsIsolation(app, cfg, profile)
                    Spacer(Modifier.height(10.dp))
                    Caption("Luna remembers names and IPs for up to 5 minutes to help match new connections. Refresh to see new replies.")
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotEmpty()) RuleWarning(error)
                    if (message.isNotEmpty()) Caption(message)
                    if (!active && !loading && error.isEmpty()) Caption(when {
                        phase == Phase.OFF -> "Start Luna Net to see DNS matches."
                        else -> "DNS matches are unavailable while the network changes. Try refreshing."
                    })
                    if (active) {
                        Spacer(Modifier.height(10.dp))
                        SearchField("Name, IP address or app", query) { query = it }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Section(if (matches.size == 1) "1 entry" else "${matches.size} entries")
                            if (entries.isNotEmpty()) TextButton(enabled = !loading, onClick = {
                                pending = DnsClear("Clear the DNS cache?", "Remove all entries for this session, including any hidden by your search.", doc("scope" to "all"))
                            }) { Text("Clear all") }
                        }
                        if (matches.isEmpty()) Caption(if (entries.isEmpty()) "No DNS entries in this snapshot." else "No matching entries.")
                    }
                }
                items(matches, key = { it.key }) { entry ->
                    val name = entry.nameAt(now)
                    val summary = joinFields(entry.source(names), when {
                        entry.multiple -> "Multiple names"
                        entry.app.isEmpty() && data?.isolated == true -> "Isolated"
                        else -> ""
                    })
                    Line(name.ifBlank { entry.ip }, joinFields(if (name.isEmpty()) "" else entry.ip, summary),
                        icon = Icons.Outlined.Dns, leading = if (entry.app.isEmpty()) null else ({ AppIcon(entry.app) }),
                        description = entry.remaining(now),
                        onClick = { if (!loading) detail = entry })
                    HorizontalDivider()
                }
            }
        }
        if (data != null) {
            detail?.let { entry ->
                DnsCacheDetails(app.history, entry, data.isolated, names, now, close = { detail = null }) { pending = it }
            }
            pending?.let { selection ->
                DecisionDialog(selection.title, selection.detail +
                    "\n\nThis can change which rules match new connections. History, active connections and other apps’ caches stay intact. New replies can repopulate the cache.",
                    "Clear", { pending = null }) {
                    pending = null
                    detail = null
                    request = data.clearRequest(selection.filter)
                }
            }
        }
    }
}

@Composable
private fun DnsIsolation(app: NetApplication, cfg: Doc, profile: Doc) {
    var open by rememberMenuState(false, profile.id)
    val on = profile.optBoolean(ISOLATE_DNS)
    Panel {
        Line("Isolate DNS by app", joinFields(profile.name, if (on) "On · Same app only" else "Off · Allow shared matches"),
            Icons.Outlined.Shield, { open = true })
    }
    if (open) Sheet("Isolate DNS by app", { open = false }) {
        var enabled by remember { mutableStateOf(on) }
        Panel {
            Toggle(profile.name, "Only use DNS matches attributed to the same app.", enabled) { enabled = it }
        }
        Caption("Luna keeps known apps’ lookups separate. Sometimes Android resolves a name itself or doesn’t identify the app. By default, Luna can use those shared answers when it has no match for the app.")
        Caption("With isolation on, shared answers are visible here but never used to identify a connection. Website rules may miss a name unless the app also reveals it when connecting. DNS rules still check the lookup.")
        val submitted = enabled
        if (submitted != on) {
            Caption("Applying this change resets the current DNS cache.")
            SavePolicy(app, profile, { open = false }, title = "Save DNS isolation", previewRulesIn = cfg) {
                it.change(ISOLATE_DNS to true.takeIf { submitted })
            }
        }
    }
}

private fun DnsCacheEntry.remaining(now: Long): String {
    if (now >= expires) return "Expired"
    val duration = historyDuration((expires - now + 999) / 1_000 * 1_000)
    return if (multiple) "Conflict clears in $duration" else "Expires in $duration"
}

@Composable
private fun DnsCacheDetails(
    history: ActivityRecords, entry: DnsCacheEntry, isolated: Boolean, labels: Map<String, String>, now: Long,
    close: () -> Unit, clear: (DnsClear) -> Unit,
) = with(entry) {
    val name = nameAt(now)
    val source = source(labels)
    val pkg = entry.app
    Sheet("DNS entry", close) {
        Panel {
            DetailField(if (multiple) "Latest name" else "Name", name)
            DetailField("IP address", ip)
            DetailField("Source", source)
            if (pkg != source) DetailField("Package", pkg)
            DetailField("Lifetime", remaining(now))
            if (name.isNotEmpty()) {
                DetailField("Reply received", timestamp(reply))
                DetailField("Original TTL", "$ttl s")
                DetailField("Name expires", timestamp(nameExpires))
            }
        }
        if (multiple) Caption("Several names pointed to this IP. Luna can show the latest name while it’s valid, but won’t use it to choose a route.")
        else if (pkg.isEmpty() && name.isNotEmpty()) Caption(if (isolated) "Isolation is on. This shared answer won’t be used to match a connection."
            else "Android didn’t identify a requesting app. If an app has no match of its own, Luna can use this name for the same IP.")
        if (name.isNotEmpty()) {
            if (nameExpires - reply < ttl * 1_000) Caption("Luna limits matches to 5 minutes or the shortest lifetime in the alias chain.")
            if (lookup.isNotEmpty()) DnsCacheLookup(history, lookup)
        }
        if (now < expires) {
            Section("Clear from Luna")
            Panel {
                Line("This entry", ip, Icons.Outlined.Delete, {
                    clear(DnsClear("Clear this entry?", joinFields(source, name, ip), doc("scope" to "entry", "entry" to key)))
                })
                if (name.isNotEmpty()) Line("This name", name, onClick = {
                    clear(DnsClear("Clear this name?", "Remove entries showing $name across all apps and the shared resolver.", doc("scope" to "name", "name" to name)))
                })
                val shared = pkg.isEmpty()
                Line(if (shared) "All shared entries" else "This app", source, onClick = {
                    clear(if (shared) DnsClear("Clear shared entries?",
                        "Remove every shared answer, including lookups with an unknown app.", doc("scope" to "shared"))
                    else DnsClear("Clear this app’s entries?", "Remove every DNS entry for $source ($pkg). Shared answers stay in the cache.",
                        doc("scope" to "app", "app" to pkg)))
                })
            }
        }
    }
}

@Composable
private fun DnsCacheLookup(history: ActivityRecords, id: String) {
    val state by history.state.collectAsStateWithLifecycle()
    val event by key(id, state.ready, state.removalRevision, state.sessionStart) {
        produceState<HistoryEntry?>(null) {
            // The answer is at most five minutes old. A recent ID search avoids
            // indexing the entire archive, including unrelated names and IPs.
            value = withContext(Dispatchers.Default) {
                history.state.value.events.firstOrNull { it.id == id && it.dns }?.metadataOnly()
            }
        }
    }
    val dns = event
    if (dns == null) {
        Caption("The original DNS lookup isn’t available in Activity.")
        return
    }
    Section("Original lookup")
    Panel {
        DetailField("Question", joinFields(dns.domain, dns.dnsType))
        DetailField("Recorded app", appDisplayName(dns.app))
        DetailField("Route", activityRouteLabel(dns.tunnel.ifEmpty { dns.route }))
        DetailField("Answers", dns.dnsAnswers.joinToString("\n"))
    }
    val info = remember(dns.details) { dns.detailFields() }
    if (info != null) ResolverDetails(info, null)
}
