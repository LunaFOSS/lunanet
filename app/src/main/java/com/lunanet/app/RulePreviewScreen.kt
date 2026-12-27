package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForwardIos
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.time.ZoneId

private const val SINGLE_EVENT = "event"
private val periods = listOf(HistoryPeriod.FIVE_MINUTES, HistoryPeriod.HOUR, HistoryPeriod.TODAY, HistoryPeriod.WEEK,
    HistoryPeriod.DAYS_30, HistoryPeriod.ALL).associate { it.name to it.title }

private enum class Impact(val title: String, val code: String = "") {
    CHANGED("Changed events"),
    BLOCKED("Newly blocked", "blocked"),
    FAILED("Newly unavailable", "failed"),
    ALLOWED("Newly allowed", "allowed"),
    ROUTE("Route changes", "route"),
    DNS("DNS changes", "dns"),
    DIRECT("New traffic outside the VPN", "direct"),
    RULES("Rule changes", "rules"),
    MET("Meets expectation"),
    MISS("Unexpected result"),
    UNCERTAIN("Expectation uncertain"),
    UNKNOWN("Unknown"),
    SAME("Unchanged"),
    ALL("All events");

    fun includes(row: RulePreviewRow): Boolean = when {
        this == ALL -> true
        !row.unknown.isNullOrBlank() -> this == UNKNOWN
        this == MET -> row.expectation == "met"
        this == MISS -> row.expectation == "miss"
        this == UNCERTAIN -> row.expectation == "unknown"
        this == CHANGED -> row.changes.isNotEmpty()
        this == SAME -> row.changes.isEmpty()
        else -> code in row.changes
    }
}

internal fun previewOutcome(changes: Collection<String>) = if (changes.isEmpty()) "Unchanged"
    else Impact.entries.filter { it.code in changes }.joinToString(" · ") { it.title }

private class PreviewSummary(val rows: List<RulePreviewRow>) {
    val counts = IntArray(Impact.entries.size)
    val packages = mutableSetOf<String>()
    val overlaps: Boolean get() = Impact.entries.sumOf { if (it.code.isEmpty()) 0 else count(it) } > count(Impact.CHANGED)

    fun count(impact: Impact) = counts[impact.ordinal]
}

private class PreviewSession(
    val plan: RulePreviewPlan, val events: List<HistoryEntry>, val source: HistoryEntry?, val configuration: Boolean,
    val now: Long = System.currentTimeMillis(), val zone: ZoneId = ZoneId.systemDefault(),
)

// Freeze both automatic choices at the same instant. Historical events
// have the inputs for rules, but not every input for profile switching.
private class PreviewProfiles(before: Doc, after: Doc, profileId: String?, environment: Doc) {
    val left = before.profiles.associateBy { it.id }
    val right = after.profiles.associateBy { it.id }
    val fixed = profileId != null && profileId in left && profileId in right
    private val now = LocalTime.now()
    var current by mutableStateOf(left[profileId] ?: before.profile(environment, now))
    var proposed by mutableStateOf(right[profileId] ?: after.profile(environment, now))
}

@Composable
internal fun ConfigurationImpactButton(app: NetApplication, before: Doc, after: Doc, profileId: String? = null) {
    var selection by remember(before, after, profileId) { mutableStateOf<PreviewProfiles?>(null) }
    TextButton(onClick = { selection = PreviewProfiles(before, after, profileId, app.environment.value) }) {
        Icon(Icons.Outlined.History, null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text("Preview traffic")
    }
    selection?.let { profiles ->
        RulePreviewSheet(app, before, profiles.current, null, { after }, profiles) { selection = null }
    }
}

@Composable
internal fun RulePreviewButton(
    app: NetApplication, cfg: Doc, profile: Doc, enabled: Boolean = true, label: String = "Preview changes",
    source: HistoryEntry? = null, proposed: (Doc) -> Doc,
) {
    // Retain the exact form values the user reviewed while the editor stays underneath.
    var edit by remember(cfg, profile, source?.id) { mutableStateOf<((Doc) -> Doc)?>(null) }
    TextButton(onClick = { edit = proposed }, enabled = enabled) {
        Icon(Icons.Outlined.History, null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
    edit?.let { change ->
        RulePreviewSheet(app, cfg, profile, source, change) { edit = null }
    }
}

@Composable
internal fun FailureHistory(app: NetApplication, cfg: Doc, profile: Doc, scenario: FailureScenario, close: () -> Unit) {
    RulePreviewSheet(app, cfg, profile, null, { it }, test = scenario, close = close)
}

@Composable
private fun RulePreviewSheet(
    app: NetApplication, cfg: Doc, profile: Doc, source: HistoryEntry?, proposed: (Doc) -> Doc,
    profiles: PreviewProfiles? = null, test: FailureScenario? = null, close: () -> Unit,
) {
    val other = profiles?.proposed
    var scenario by remember(profile, other, test) { mutableStateOf(test ?: FailureScenario.empty) }
    var session by remember(profile, other, scenario) { mutableStateOf<PreviewSession?>(null) }
    var error by remember(profile, other, scenario) { mutableStateOf<String?>(null) }
    var period by remember { mutableStateOf(if (source != null) SINGLE_EVENT else HistoryPeriod.WEEK.name) }
    LaunchedEffect(profile, other, scenario) {
        try {
            val state = app.history.state.first { it.ready || it.error != null }
            if (!state.ready) {
                error = state.error
                return@LaunchedEffect
            }
            session = withContext(Dispatchers.Default) {
                val target = proposed(cfg)
                val plan = RulePreviewPlan(cfg, profile, target, app.ipDatabases.value,
                    other ?: target.profiles.first { it.id == profile.id }, scenario)
                val event = source?.let { row -> state.events.firstOrNull { row.id == it.id } }
                PreviewSession(plan, state.events, event, profiles != null)
            }
            // A stopped session can erase temporary activity. Drop the preview with it.
            app.history.state.first { !it.ready || it.sessionStart != state.sessionStart }
            close()
        } catch (e: Exception) {
            ensureActive()
            error = e.previewMessage()
        }
    }
    val title = when {
        test != null -> "Test against History"
        profiles == null -> "Preview changes"
        else -> "Traffic impact"
    }
    Sheet(title, close, titleAction = {
        HelpButton("About previews") {
            if (test != null) {
                Line("Before and after", "Luna tests ${profile.name} against History, then runs it again with your simulation.")
            } else if (profiles == null) {
                Line("Current and proposed", "Luna applies both sets of rules in ${profile.name} to the same events from History. Your draft stays unsaved.")
            } else {
                Line("Before and after", "Each profile is tested against the same events.")
                Line("VPN selection", "Changes to enabled servers, group members or exit nodes count even when the route name stays the same.")
            }
            Line("Simulate failures", "Only the second result uses your test conditions. Other enabled VPNs are assumed available. Automatic profile switches aren’t replayed.")
            Line("Routes and DNS", "The preview checks policy and eligible backups. It can’t confirm a server would respond.")
            Line("Rule changes", "A different rule can match or stop processing even if traffic takes the same route.")
            Line("Firewall", "Previews use saved decisions. They show when Luna would ask, without using temporary answers.")
            Line("New traffic outside the VPN", "Includes DNS, local traffic and backups that could use a connection outside the VPN.")
            Line("Unknown", "History can lack a detail a rule needs. Luna only uses names available when the connection opened.")
        }
    }) {
        Caption("Local simulation · No traffic sent")
        val options = if (source == null) periods else mapOf(SINGLE_EVENT to "This event") + periods
        Panel {
            if (profiles != null && !profiles.fixed) {
                Pick("Before", profile.id, profiles.left.mapValues { it.value.name }) {
                    profiles.current = profiles.left.getValue(it)
                }
                Pick("After", profiles.proposed.id, profiles.right.mapValues { it.value.name }) {
                    profiles.proposed = profiles.right.getValue(it)
                }
            }
            Pick(if (profiles == null && test == null) "Compare with" else "History", period, options) { period = it }
            val plan = session?.plan
            if (test != null) Line("Simulated conditions", scenario.summary(cfg))
            else if (plan != null) ScenarioChooser(plan.proposed, plan.draft, scenario) { scenario = it }
        }
        val snapshot = session
        when {
            error != null -> RuleWarning(error.orEmpty())
            snapshot == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            period == SINGLE_EVENT -> {
                if (snapshot.source == null) Caption("This event is no longer in History.")
                else DecisionComparison(snapshot.plan, snapshot.source)
            }
            else -> key(snapshot, period) { PreviewPeriod(snapshot, HistoryPeriod.valueOf(period)) }
        }
    }
}

internal fun Exception.previewMessage() = if (this is InvalidSettings) policyError(message.orEmpty())
    else "Couldn’t compare these rules. Close the preview and try again."

@Composable
private fun PreviewPeriod(session: PreviewSession, period: HistoryPeriod) {
    var result by remember { mutableStateOf<PreviewSummary?>(null) }
    var progress by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try {
            val window = requireNotNull(HistoryQuery(period).window(session.now, session.zone))
            val rows = session.plan.previewRules(session.events, window.start, window.end) { done, size ->
                progress = done
                total = size
            }
            result = withContext(Dispatchers.Default) {
                val summary = PreviewSummary(rows)
                for ((index, row) in rows.withIndex()) {
                    if (index % 256 == 0) ensureActive()
                    summary.packages.add(row.event.app)
                    for (impact in Impact.entries) if (impact.includes(row)) summary.counts[impact.ordinal]++
                }
                summary
            }
        } catch (e: Exception) {
            ensureActive()
            error = e.previewMessage()
        }
    }
    val summary = result
    when {
        error != null -> RuleWarning(error.orEmpty())
        summary == null -> {
            if (total > 0) {
                Caption("Comparing $progress of ${requestCount(total)}")
                LinearProgressIndicator({ progress.toFloat() / total }, Modifier.fillMaxWidth())
            } else {
                Caption("Preparing preview…")
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        summary.rows.isEmpty() -> Caption(if (session.events.isEmpty()) "No events in History yet."
            else "No events in this period. Try a longer time period.")
        else -> PreviewCounts(session, summary)
    }
}

@Composable
private fun PreviewCounts(session: PreviewSession, summary: PreviewSummary) {
    var selected by remember { mutableStateOf<Impact?>(null) }
    val changed = summary.count(Impact.CHANGED)
    val total = summary.rows.size
    val name = session.plan.profile.name
    val target = session.plan.draft.name
    Section(when {
        session.plan.scenario.active && session.plan.profile === session.plan.draft &&
            session.plan.cfg === session.plan.proposed -> "$name · Before and after"
        !session.configuration -> "$name · Saved vs proposed rules"
        name == target -> "$name · Before and after"
        else -> "$name → $target"
    })
    @Composable fun countLine(impact: Impact) {
        val count = summary.count(impact)
        Line(impact.title, if (impact == Impact.CHANGED) "${requestCount(total)} checked" else "",
            onClick = if (count == 0) null else ({ selected = impact })) {
            val color = when {
                count == 0 -> MaterialTheme.colorScheme.onSurfaceVariant
                impact == Impact.DIRECT || impact == Impact.MISS -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.primary
            }
            Text(count.toString(), color = color, style = MaterialTheme.typography.titleMedium)
            if (count > 0) Icon(Icons.AutoMirrored.Outlined.ArrowForwardIos, null, Modifier.size(13.dp), tint = color)
            else Spacer(Modifier.width(13.dp))
        }
    }
    if (session.plan.scenario.checksOutcome) Panel {
        countLine(Impact.MISS)
        if (summary.count(Impact.MET) > 0) countLine(Impact.MET)
        if (summary.count(Impact.UNCERTAIN) > 0) countLine(Impact.UNCERTAIN)
    }
    PageColumns(first = {
        Panel {
            countLine(Impact.CHANGED)
            if (changed > 0) {
                HorizontalDivider()
                for (impact in Impact.entries) if (impact.code.isNotEmpty() && summary.count(impact) > 0) countLine(impact)
            }
        }
        if (summary.overlaps) Caption("An event can have several changes.")
    }, second = {
        Panel {
            if (summary.count(Impact.UNKNOWN) > 0) countLine(Impact.UNKNOWN)
            if (summary.count(Impact.SAME) > 0) countLine(Impact.SAME)
            countLine(Impact.ALL)
        }
        when {
            summary.count(Impact.UNKNOWN) > 0 -> Caption("Open Unknown to see what’s missing.")
            changed == 0 -> Caption("No policy changes for these events.")
        }
    })
    selected?.let { impact -> PreviewEvents(session, summary, impact) { selected = null } }
}

@Composable
private fun PreviewEvents(session: PreviewSession, summary: PreviewSummary, impact: Impact, close: () -> Unit) {
    var search by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<HistoryEntry?>(null) }
    val labels = rememberAppNames(summary.packages)
    val query = search.trim()
    SheetFrame(impact.title, close, back = { if (search.isNotEmpty()) search = "" else close() }) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
            Field("Search apps, IPs or names", search) { search = it }
        }
        key(query, labels.takeIf { query.isNotEmpty() }) {
            val matches by produceState<List<RulePreviewRow>?>(null) {
                value = withContext(Dispatchers.Default) {
                    summary.rows.filterIndexed { index, row ->
                        if (index % 256 == 0) ensureActive()
                        impact.includes(row) && (query.isEmpty() || with(row.event) {
                            app.contains(query, true) || labels[app]?.contains(query, true) == true ||
                                ip.contains(query, true) || domain.contains(query, true)
                        })
                    }
                }
            }
            val rows = matches
            if (rows == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else SheetList {
                item { Caption(if (rows.isEmpty()) "No matches" else requestCount(rows.size)) }
                items(rows) { row ->
                    val event = row.event
                    val result = if (row.unknown.isNullOrBlank()) previewOutcome(row.changes) else "Unknown"
                    val destination = event.destination.ifBlank { "Unknown destination" }
                    val address = if (event.inferred) "≈ $destination" else destination
                    val service = if (event.dns) "DNS" else joinFields(event.protocol.uppercase(),
                        if (event.destPort > 0) "Port ${event.destPort}" else "")
                    Line(HistoryField.APP.display(event.app, labels), joinFields(address, service),
                        onClick = { selected = event }, leading = { AppIcon(event.app) },
                        description = joinFields(event.dateText(HistorySource.EVENTS), result))
                    HorizontalDivider()
                }
            }
        }
        selected?.let { event ->
            Sheet("Compare decisions", { selected = null }) { DecisionComparison(session.plan, event, session.configuration) }
        }
    }
}
