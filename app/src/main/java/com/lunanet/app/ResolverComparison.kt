package com.lunanet.app

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

@Composable
internal fun ResolverComparison(
    app: NetApplication, close: () -> Unit, initialName: String = "", initialRecord: String = "A",
) {
    Sheet("Compare DNS servers", close) {
        var report by rememberMenuState(false)
        Panel {
            Line("Past performance", "Response times, errors and backup routes from Activity",
                Icons.Outlined.BarChart, { report = true })
        }
        if (report) ResolverPerformance(app) { report = false }

        val phase by app.phase.collectAsStateWithLifecycle()
        if (phase != Phase.ON) {
            Caption("Start Luna Net to compare live answers.")
            return@Sheet
        }
        val cfg by app.settings.collectAsStateWithLifecycle()
        val applied by app.appliedPolicy.collectAsStateWithLifecycle()
        val network by app.environment.collectAsStateWithLifecycle()
        key(applied, network.text("handle")) {
            ResolverForm(initialName, initialRecord, cfg, applied?.profile) { op, args -> Native.request(op, args) }
        }
    }
}

@Composable
internal fun ResolverForm(
    initialName: String, initialRecord: String, cfg: Doc?, profile: Doc?, request: (String, Doc) -> Doc,
) {
    var input by remember { mutableStateOf(initialName) }
    var busy by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    Section("Live comparison")
    Field("Domain or IP address", input, placeholder = "e.g. example.org") { if (!busy) input = it }
    val target = remember(input) { parseLookupTarget(input) }
    if (target == null) {
        if (input.isNotBlank()) RuleWarning("Enter a domain or a single IPv4 or IPv6 address.")
        else Caption("Choose a name, then select two to four servers and their routes. Nothing is sent until you run the comparison.")
        return
    }
    val menu by key(target, revision) {
        produceState<ResolverMenu?>(null) {
            delay(200)
            value = try { resolverMenu(target.value, request) }
            catch (_: InvalidSettings) { ResolverMenu(0, emptyList(), "") }
        }
    }
    val options = menu ?: return DelayedProgress()
    key(target, revision) {
        var record by remember {
            mutableStateOf(if (target.reverse) "PTR" else initialRecord.takeIf { it in dnsLookupTypes } ?: "A")
        }
        if (target.reverse) DetailField("Find", "Host name (PTR)")
        else Pick("Records", record, dnsLookupTypes) { if (!busy) record = it }

        var selected by remember { mutableStateOf(emptyList<ResolverChoice>()) }
        var adding by rememberMenuState(false)
        Panel {
            selected.forEachIndexed { index, choice ->
                if (index > 0) HorizontalDivider()
                Line(choice.server.resolverLabel(), joinFields(choice.route.name, choice.route.role(choice.server))) {
                    CompactAction("Remove ${choice.server.resolverLabel()} via ${choice.route.name}",
                        Icons.Outlined.Close, enabled = !busy) { selected = selected - choice }
                }
            }
            if (options.routes.isEmpty()) Caption("No route allows a DNS comparison for this name or address.")
            else if (selected.size < MAX_COMPARISON_SERVERS && !busy) {
                if (selected.isNotEmpty()) HorizontalDivider()
                Line("Add DNS server", "Choose two to four servers or routes", Icons.Outlined.Add, { adding = true })
            }
        }
        if (adding) ResolverPicker(cfg, profile, options, selected, { adding = false }) {
            if (it !in selected && selected.size < MAX_COMPARISON_SERVERS) selected = selected + it
            adding = false
        }
        if (selected.any { (profile?.onDemandMinutes(it.route.id) ?: 0) > 0 })
            Caption("Running this comparison starts the selected VPNs if needed.")
        if (selected.isNotEmpty()) {
            Caption("Asks each selected server about ${target.value} via the route shown. This check bypasses app rules and filters. There’s no automatic fallback.")
        }
        var count by remember { mutableStateOf("1") }
        var interval by remember { mutableStateOf("30") }
        if (selected.size >= 2) {
            Panel {
                Pick("Checks", count, mapOf("1" to "Once", "5" to "5 checks", "10" to "10 checks", "20" to "20 checks")) {
                    if (!busy) count = it
                }
                if (count != "1") Pick("Interval", interval, mapOf(
                    "10" to "10 seconds", "30" to "30 seconds", "60" to "1 minute", "300" to "5 minutes",
                )) { if (!busy) interval = it }
            }
            if (count != "1") Caption("Each check asks all selected servers, then waits for the interval. Tracking stops when you leave the screen.")
        }
        key(selected, record, count, interval) {
            ResolverChecks(target.value, record, options, selected, count.toInt(), interval.toLong() * 1_000, request) { busy = it }
        }
        TextButton({ revision++ }, enabled = !busy) { Text("Reload routes and DNS servers") }
    }
}

@Composable
private fun ResolverChecks(
    name: String, record: String, menu: ResolverMenu, selected: List<ResolverChoice>, count: Int, intervalMs: Long,
    request: (String, Doc) -> Doc, setBusy: (Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var job by remember { mutableStateOf<Job?>(null) }
    var pending by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableIntStateOf(0) }
    var nextAt by remember { mutableLongStateOf(0) }
    var changed by remember { mutableStateOf(false) }
    var rounds by remember { mutableStateOf(emptyList<ResolverRound>()) }
    var timeline by remember { mutableStateOf(false) }
    val repeated = count > 1
    fun stop() {
        if (job?.isActive != true) return
        job?.cancel()
        pending?.let { request("cancelLookup", doc("id" to it)) }
    }
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose { stop() }
    }
    val label = when {
        job != null -> "Checking server ${checking + 1} of ${selected.size}…"
        repeated -> "Track changes"
        rounds.isNotEmpty() -> "Compare again"
        else -> "Compare answers"
    }
    MainButton(label, selected.size >= 2 && job == null && !changed) {
        if (job != null || lifecycle.currentState != Lifecycle.State.RESUMED) return@MainButton
        setBusy(true)
        rounds = emptyList()
        timeline = repeated
        job = scope.launch {
            try {
                repeat(count) { i ->
                    if (i > 0) {
                        nextAt = SystemClock.elapsedRealtime() + intervalMs
                        delay(intervalMs)
                        nextAt = 0
                        if (resolverMenu(name, request) != menu) throw InvalidSettings("Route changed")
                    }
                    val round = compareResolvers(name, record, menu, selected, request, { pending = it }) { checking = it }
                    rounds = rounds + round
                }
            } catch (_: InvalidSettings) {
                ensureActive()
                changed = true
            } finally {
                nextAt = 0
                job = null
                setBusy(false)
            }
        }
    }
    if (changed) RuleWarning("Routes or DNS settings changed. Reload and choose your servers again.")
    if (!repeated) {
        if (job != null) LinearProgressIndicator(Modifier.fillMaxWidth())
        rounds.lastOrNull()?.let { ResolverAnswers(record, selected, it.answers) }
    } else if (timeline) {
        Sheet("DNS timeline", { stop(); timeline = false }) {
            Caption(joinFields(name, dnsLookupTypes[record] ?: record))
            when {
                changed -> RuleWarning("Routes or DNS settings changed. Reload and choose your servers again.")
                job != null -> {
                    if (nextAt > 0) NextCheck(rounds.size, count, nextAt)
                    else Caption("Check ${rounds.size + 1} of $count · Server ${checking + 1} of ${selected.size}")
                    MainButton("Stop", onClick = ::stop)
                }
                rounds.size < count -> Caption("Stopped · ${rounds.size} of $count checks")
                else -> Caption("$count checks completed")
            }
            if (rounds.isNotEmpty()) ResolverTimeline(record, selected, rounds)
        }
    } else if (rounds.isNotEmpty()) {
        TextButton({ timeline = true }) { Text("Show timeline") }
    }
}

@Composable
private fun ResolverPicker(
    cfg: Doc?, profile: Doc?, menu: ResolverMenu, selected: List<ResolverChoice>, close: () -> Unit, add: (ResolverChoice) -> Unit,
) {
    Sheet("Add DNS server", close) {
        val routes = menu.routes.associateBy { it.id }
        var id by remember { mutableStateOf(menu.preferred.takeIf { it in routes }.orEmpty()) }
        Panel {
            RoutePick(cfg, "Route", id, mapOf("" to "Choose a route") + routes.mapValues { it.value.name }, profile = profile) { id = it }
        }
        val route = routes[id] ?: return@Sheet
        val added = selected.filter { it.route == route }.map { it.server }
        key(route) {
            if (route.servers.isNotEmpty()) Panel {
                route.servers.forEachIndexed { index, server ->
                    if (index > 0) HorizontalDivider()
                    if (server in added) Line(server.resolverLabel(), "Already selected", Icons.Outlined.Check)
                    else Line(server.resolverLabel(), route.role(server), onClick = { add(ResolverChoice(route, server)) })
                }
            }
            if (route.custom) Disclosure("Custom server", "Only for this comparison", initiallyOpen = route.servers.isEmpty()) {
                if (route.peerOnly) Caption("This Tailscale network has no active exit. Use a DNS server on a peer or shared subnet.")
                if (route.id == "lan") Caption("This route only reaches local DNS servers.")
                var value by remember { mutableStateOf("") }
                ResolverFields(value, allowBlank = false) { value = it }
                val issue = if (value in added) "This server is already selected." else value.resolverProblem()
                issue?.let { RuleWarning(it) }
                MainButton("Add server", value.isNotEmpty() && issue == null) { add(ResolverChoice(route, value)) }
            }
        }
    }
}

@Composable
private fun ResolverAnswers(record: String, selected: List<ResolverChoice>, replies: List<Doc?>) {
    Section("Comparison")
    val comparisons = remember(record, replies) { compareAnswers(record, replies) }
    Panel {
        comparisons.forEach { (type, result) -> DetailField(type, result.label) }
    }
    Caption("Compares complete answers and name errors, ignoring record order and TTL. Results can vary with location and time.")
    DisclosureGroup {
        selected.forEachIndexed { index, choice ->
            val response = replies[index]
            val timing = response?.rows("answers")?.joinToString("\n") {
                joinFields(it.text("Type"), it.text("Code"), "${it.optLong("Duration")} ms")
            }.orEmpty()
            Disclosure(choice.server.resolverLabel(), choice.route.name + "\n" + timing.ifEmpty { "Unavailable" }) {
                if (response == null) Caption("This server couldn’t be checked on the selected route.")
                else DnsResult(response)
            }
        }
    }
}

@Composable
private fun ResolverPerformance(app: NetApplication, close: () -> Unit) {
    var refresh by remember { mutableIntStateOf(0) }
    SheetFrame("Past performance", close, titleAction = {
        CompactAction("Refresh", Icons.Outlined.Refresh) { refresh++ }
    }) {
        val state by app.history.state.collectAsStateWithLifecycle()
        if (!state.recordingReady) {
            Page { state.error?.let { Caption(it) } ?: HistoryProgress(state) }
            return@SheetFrame
        }
        val deletion by app.history.deletion.collectAsStateWithLifecycle()
        val completed = deletion?.takeIf { !it.running && !it.capturesOnly }
        val report by key(refresh, state.sessionStart, completed) {
            produceState<ResolverReport?>(null, state.ready, state.restoring && state.events.isEmpty()) {
                value = withContext(Dispatchers.Default) { resolverReport(state.events) }
            }
        }
        SheetList {
            item {
                Caption("Snapshot of recorded DNS attempts, including retries. Average times include error replies. Refresh for new activity.")
                if (state.restoring) HistoryProgress(state)
                if (report == null) DelayedProgress()
            }
            report?.let { snapshot ->
                if (snapshot.omitted > 0) item { Caption("Earlier attempts without server details omitted · ${snapshot.omitted}") }
                if (snapshot.servers.isEmpty()) item { Section("No recorded DNS server attempts") }
                items(snapshot.servers) { stats ->
                    key(stats.key) {
                        Spacer(Modifier.height(8.dp))
                        ResolverPerformanceRow(stats)
                    }
                }
            }
        }
    }
}

@Composable
private fun ResolverPerformanceRow(stats: ResolverStats) {
    val key = stats.key
    val label = if ('#' in key.endpoint) key.endpoint.resolverLabel() else joinFields(key.endpoint, dnsTransportLabel(key.transport))
    val timing = stats.averageMs?.let { "$it ms average" } ?: "No replies"
    val summary = joinFields("${stats.replies} of ${stats.attempts} replied", timing,
        if (stats.backups > 0) "${stats.backups} via backup" else "")
    DisclosureGroup {
        Disclosure(label, stats.routeName + "\n" + summary) {
            DetailField("Attempts", stats.attempts.toString())
            DetailField("On a backup route", stats.backups.toString())
            DetailField("Timeouts", stats.timeouts.toString())
            DetailField("Other failures", stats.failed.toString())
            if (stats.stopped > 0) DetailField("Stopped locally", stats.stopped.toString())
            if (stats.replies > 0) {
                HorizontalDivider()
                DetailField("Replies", stats.replies.toString())
                for ((response, count) in stats.outcomes) DetailField(response.title, count.toString())
                if (stats.blockedAnswers > 0) DetailField("Answers blocked by Luna Net", stats.blockedAnswers.toString())
            }
        }
    }
}
