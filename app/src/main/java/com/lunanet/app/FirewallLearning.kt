package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private val observationMinutes = mapOf("5" to "5 minutes", "60" to "1 hour", "1440" to "1 day",
    "10080" to "7 days", "43200" to "30 days", "" to "Custom")
private val pastPeriods = HistoryPeriod.entries.filterNot { it == HistoryPeriod.RECENT }.associate { it.name to it.title }

private val learningDate = DateTimeFormatter.ofPattern("MMM d, HH:mm")
internal fun learningTime(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(learningDate)

@Composable
private fun learningClock(windows: List<LearningWindow>): Long {
    val now by produceState(System.currentTimeMillis(), windows) {
        do {
            value = System.currentTimeMillis()
            val nextEnd = windows.filter { it.until > value }.minOfOrNull { it.until } ?: break
            delay((nextEnd - value).coerceIn(1, 60_000))
        } while (isActive)
    }
    return now
}

@Composable
internal fun learningSummary(profile: Doc): String {
    val windows = remember(profile) { profile.learningWindows() }
    if (windows.isEmpty()) return "Build an allowlist from an app’s activity"
    val now = learningClock(windows)
    val ready = windows.count { it.until <= now }
    return joinFields(if (ready > 0) "$ready ready to review" else "",
        if (ready < windows.size) "${windows.size - ready} in progress" else "")
}

internal fun Doc.changeLearning(profile: Doc, edit: (Doc) -> Doc): Doc {
    if (profiles.none { it === profile }) throw InvalidSettings("This profile changed. Reopen learning and try again.")
    return withProfile(edit(profile))
}

@Composable
internal fun FirewallLearning(app: NetApplication, profile: Doc, close: () -> Unit) {
    val windows = remember(profile) { profile.learningWindows() }
    val now = learningClock(windows)
    val history by app.history.state.collectAsStateWithLifecycle()
    val editor = rememberCoroutineScope()
    var pkg by remember { mutableStateOf("") }
    var choosing by rememberMenuState(false)
    var future by remember { mutableStateOf(false) }
    var minutes by remember { mutableStateOf("10080") }
    var custom by remember { mutableStateOf("") }
    var query by remember { mutableStateOf(HistoryQuery(period = HistoryPeriod.WEEK)) }
    var review by rememberMenuState<LearningWindow?>(null)
    var removing by rememberMenuState<LearningWindow?>(null)
    var error by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }

    fun save(next: List<LearningWindow>) {
        if (saving) return
        saving = true
        error = ""
        app.save(onSaved = {
            if (editor.isActive) {
                saving = false
                pkg = ""
                removing = null
            }
        }, onError = {
            if (editor.isActive) { saving = false; error = it; removing = null }
        }) { cfg ->
            cfg.changeLearning(profile) { it.withLearningWindows(next) }
        }
    }

    Sheet("Learn an allowlist", close) {
        if (windows.isNotEmpty()) {
            Section("Observations")
            Panel {
                for (window in windows) {
                    val label = appDisplayName(window.app)
                    val subtitle = if (window.until <= now) "Ready to review" else "Until ${learningTime(window.until)}"
                    Line(label, subtitle, leading = { AppIcon(window.app) }, onClick = { if (!saving) review = window }) {
                        CompactAction("Review $label", Icons.Outlined.ChevronRight, !saving) { review = window }
                        CompactAction("Remove observation for $label", Icons.Outlined.DeleteOutline, !saving) { removing = window }
                    }
                }
            }
        }
        Panel {
            Line(if (pkg.isEmpty()) "Choose an app" else appDisplayName(pkg), pkg,
                leading = { if (pkg.isEmpty()) Icon(Icons.Outlined.Apps, null) else AppIcon(pkg) },
                onClick = { if (!saving) choosing = true })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!future, { future = false }, label = { Text("Use History") })
                FilterChip(future, { future = true }, label = { Text("Observe from now") })
            }
            if (future) {
                Pick("Observe for", minutes, observationMinutes) { minutes = it }
                if (minutes.isEmpty()) Field("Minutes", custom) { custom = it }
            } else {
                Pick("Time period", query.period.name, pastPeriods) { query = query.copy(period = HistoryPeriod.valueOf(it)) }
                if (query.period == HistoryPeriod.CUSTOM) {
                    Field("From (YYYY-MM-DD)", query.from) { query = query.copy(from = it) }
                    Field("Through (YYYY-MM-DD)", query.through) { query = query.copy(through = it) }
                }
            }
        }
        Caption("Uses available History across profiles. Nothing changes in ${profile.name} until you approve a list.")
        if (future && !history.options.persistent)
            Caption("History saving is off. Review new activity before stopping Luna Net.")
        else if (future) Caption("Automatic cleanup still applies. You can review early.")
        val duration = minutes.ifEmpty { custom }.toLongOrNull()
        val range = query.window(System.currentTimeMillis(), ZoneId.systemDefault(), history.sessionStart)
        val issue = when {
            future && windows.any { it.app == pkg } -> "This app already has an observation above."
            future && (duration == null || duration <= 0 || duration > (Long.MAX_VALUE - now) / 60_000) ->
                "Enter a positive number of minutes."
            !future && query.period == HistoryPeriod.SESSION && history.sessionStart == 0L -> "No current session."
            !future && range == null -> "Enter valid dates in order."
            !future && range != null && range.start > System.currentTimeMillis() -> "Choose a period that has already started."
            else -> ""
        }
        if (issue.isNotEmpty()) Caption(issue)
        if (error.isNotEmpty()) RuleWarning(error)
        MainButton(if (saving) "Saving…" else if (future) "Start observation" else "Review destinations",
            !saving && pkg.isNotEmpty() && issue.isEmpty()) {
            val start = System.currentTimeMillis()
            if (future) {
                save(windows + LearningWindow(pkg, start, start + requireNotNull(duration) * 60_000))
            } else {
                query.window(start, ZoneId.systemDefault(), history.sessionStart)?.let {
                    review = LearningWindow(pkg, it.start, minOf(it.end, start + 1))
                }
            }
        }
        if (choosing) AppPicker(app, { choosing = false }) { pkg = it; choosing = false }
        removing?.let { window ->
            DecisionDialog("Remove observation?", "History and saved decisions stay unchanged.", "Remove",
                { removing = null }, !saving) { save(windows - window) }
        }
        review?.let { window ->
            key(window) { LearningReview(app, profile, window, { review = null }, close) }
        }
    }
}
