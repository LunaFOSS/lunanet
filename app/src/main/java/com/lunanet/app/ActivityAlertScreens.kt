package com.lunanet.app

import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private val byteUnits = linkedMapOf("B" to 1L, "KiB" to 1024L, "MiB" to 1_048_576L, "GiB" to 1_073_741_824L)
private val intervals = linkedMapOf("0" to "Every time", "5" to "5 minutes", "15" to "15 minutes",
    "60" to "1 hour", "360" to "6 hours", "1440" to "1 day", "" to "Custom")

@Composable
private fun NumberField(label: String, text: String, set: (String) -> Unit) {
    OutlinedTextField(text, { if (it.length <= 19 && it.all { c -> c in '0'..'9' }) set(it) },
        label = { Text(label) }, modifier = Modifier.fillMaxWidth(), singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

@Composable
private fun AlertPermission(app: NetApplication) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) {
        allowed = context.notificationsAllowed() && context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(ALERT_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        onPauseOrDispose {}
    }
    if (!allowed) Line("Notifications are off", "Open Android settings", Icons.Outlined.NotificationsOff, {
        try {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        } catch (_: Exception) { app.error.value = "Open notification settings on your phone." }
    })
}

@Composable
internal fun ActivityAlertEditor(
    app: NetApplication, view: SavedActivityView, labels: Map<String, String>, creating: Boolean = false, close: () -> Unit,
) {
    var name by remember(view) { mutableStateOf(view.name) }
    var watchPeriod by remember(view) { mutableStateOf(view.query.period) }
    val initial = view.alert ?: ActivityAlert()
    var enabled by remember { mutableStateOf(initial.enabled) }
    var kind by remember { mutableStateOf(initial.kind) }
    var unit by remember { mutableStateOf(if (kind.isBytes)
        byteUnits.entries.last { initial.threshold % it.value == 0L }.key else "MiB") }
    var bytes by remember { mutableStateOf(if (kind.isBytes)
        (initial.threshold / byteUnits.getValue(unit)).toString() else "100") }
    var count by remember { mutableStateOf(if (kind.isThreshold && !kind.isBytes) initial.threshold.toString() else "10") }
    var perApp by remember { mutableStateOf(initial.perApp) }
    var minutes by remember { mutableStateOf(initial.cooldownMinutes.toString()) }
    var custom by remember { mutableStateOf(minutes !in intervals) }
    var saving by remember { mutableStateOf(false) }
    var removing by rememberMenuState(false)
    var error by remember { mutableStateOf("") }
    val editor = rememberCoroutineScope()
    val threshold = when {
        kind.isBytes -> {
            val multiplier = byteUnits.getValue(unit)
            bytes.toLongOrNull()?.takeIf { it <= Long.MAX_VALUE / multiplier }?.times(multiplier)
        }
        kind.isThreshold -> count.toLongOrNull()
        else -> 1L
    }
    val cooldown = minutes.toIntOrNull()
    val period = watchPeriod
    val problem = when {
        !enabled -> ""
        kind == AlertKind.SPIKE && !period.supportsComparison -> "Choose a view with a comparison period, such as Today."
        threshold == null || threshold <= 0L -> "Enter a positive amount within range."
        cooldown == null || cooldown !in 0..10_080 -> "Enter 0 to 10,080 minutes."
        else -> ""
    }
    fun save(alert: ActivityAlert?) {
        if (saving) return
        val next = view.copy(name = name.trim(), alert = alert, query = if (creating) view.query.withPeriod(period) else view.query)
        if (next == view) return close()
        saving = true
        app.save(onSaved = { if (editor.isActive) close() }, onError = { saving = false; error = it }) {
            it.updateActivityView(view.takeUnless { creating }, next)
        }
    }
    Sheet("Activity alert", close) {
        Panel {
            if (creating) {
                Field("Saved view name", name) { name = it }
                Caption(view.query.viewFilters(labels).ifBlank { "All activity" })
                val periods = HistoryPeriod.entries.filter { item ->
                    (item != HistoryPeriod.CUSTOM || view.query.period == item) &&
                        (view.source != HistorySource.DAILY || !item.requiresExactTime)
                }
                Pick("Time period", period.name, periods.associate {
                    it.name to if (it == HistoryPeriod.CUSTOM) "${view.query.from} – ${view.query.through}" else it.title
                }, searchable = false) { watchPeriod = HistoryPeriod.valueOf(it) }
            } else {
                Line(view.name, joinFields(view.source.title, period.title), leading = { SavedViewIcon(view) },
                    description = view.query.viewFilters(labels))
            }
            if (view.alert != null) Toggle("Enable alert", initial.kind.title.takeUnless { enabled }.orEmpty(), enabled) {
                enabled = it
            }
            if (enabled) {
                Pick("Alert me about", kind.name, AlertKind.entries.associate { it.name to it.title },
                    searchable = false) { kind = AlertKind.valueOf(it) }
                if (kind.isBytes) {
                    NumberField("Data limit", bytes) { bytes = it }
                    Pick("Unit", unit, byteUnits.keys.associateWith { it }) { unit = it }
                } else if (kind.isThreshold) NumberField("Minimum blocked events", count) { count = it }
                when {
                    kind.isFirst -> Caption("New to this view’s retained events in the selected period.")
                    kind == AlertKind.SPIKE -> Caption("At least twice the previous period’s blocks. Both periods need activity.")
                    kind == AlertKind.DIRECT -> Caption("Direct connections to public addresses, including intentional exceptions.")
                    kind == AlertKind.BACKUP -> Caption("Only when Luna uses a backup route.")
                    kind.isThreshold -> Caption("Counts matching activity over the selected period.")
                }
                if (kind == AlertKind.OPERATOR) {
                    val databases by app.ipDatabases.collectAsStateWithLifecycle()
                    val missing by produceState(false, databases) {
                        value = withContext(Dispatchers.IO) { databases.database(NetworkDatabase.ASN) == null }
                    }
                    if (missing) RuleWarning("Install the network operator database under Tools → Offline databases to identify operators.")
                }
            }
        }
        if (enabled) {
            Panel {
                if (kind != AlertKind.APP) Toggle("Check each app separately", if (kind.isThreshold) "Each app has its own limit and reminder interval."
                    else "Each app has its own reminder interval.", perApp) { perApp = it }
                Pick("Time between alerts", if (custom) "" else minutes, intervals) {
                    custom = it.isEmpty()
                    if (!custom) minutes = it
                }
                if (custom) NumberField("Minutes (0–10,080)", minutes) { minutes = it }
                AlertPermission(app)
            }
            if (view.source == HistorySource.DAILY) Caption("Alerts check individual events as they happen. Daily totals can cover older activity.")
        }
        if (problem.isNotEmpty() || error.isNotEmpty()) RuleWarning(problem.ifEmpty { error })
        val valid = problem.isEmpty() && (!creating || name.isNotBlank())
        MainButton(if (saving) "Saving…" else if (creating) "Save view and alert" else "Save alert", valid && !saving) {
            save(if (!enabled) initial.copy(enabled = false) else ActivityAlert(kind, requireNotNull(threshold),
                perApp && kind != AlertKind.APP, requireNotNull(cooldown)))
        }
        if (view.alert != null) TextButton(onClick = { removing = true }, enabled = !saving) { Text("Remove alert") }
    }
    if (removing) DecisionDialog("Remove alert?", "The view and earlier alerts will stay.", "Remove",
        { removing = false }) { removing = false; save(null) }
}

private fun AlertRecord.summary(): String {
    val detail = when {
        kind == AlertKind.APP -> ""
        value.isNotEmpty() -> if (kind == AlertKind.COUNTRY) countryLabel(value) else value
        amount == 0L -> ""
        kind.isBytes -> trafficBytes(amount)
        kind == AlertKind.SPIKE -> "$amount blocked · Previously $prior"
        else -> "$amount blocked"
    }
    return joinFields(kind.title, detail)
}

private data class AlertItem(val record: AlertRecord, val app: String, val destination: String, val name: String)

@Composable
internal fun ActivityAlertHistory(app: NetApplication, close: () -> Unit, open: (String) -> Unit) {
    val records by app.alerts.records.collectAsStateWithLifecycle()
    val error by app.alerts.error.collectAsStateWithLifecycle()
    val ready by app.alerts.ready.collectAsStateWithLifecycle()
    val views = rememberSavedActivityViews(app)
    val events by app.history.state.collectAsStateWithLifecycle()
    val rows by produceState<List<AlertItem>>(emptyList(), records, views, events.events) {
        val snapshot = events
        val selected = records
        value = withContext(Dispatchers.Default) {
            if (selected.isEmpty()) return@withContext emptyList()
            val wanted = selected.mapTo(mutableSetOf()) { it.eventId }
            val found = snapshot.events.asSequence().filter { it.id in wanted }.associateBy { it.id }
            val names = views.associate { it.id to it.name }
            selected.mapNotNull { record ->
                val event = found[record.eventId] ?: return@mapNotNull null
                AlertItem(record, event.app, event.destination, names[record.viewId] ?: return@mapNotNull null)
            }
        }
    }
    val labels = rememberAppNames(remember(rows) { rows.mapTo(mutableSetOf()) { it.app } })
    var clearing by rememberMenuState(false)
    var search by remember { mutableStateOf("") }
    val visible = remember(search, rows, labels) {
        if (search.isBlank()) rows else rows.filter { item ->
            listOf(item.name, item.record.summary(), item.destination, item.app, labels[item.app].orEmpty())
                .any { it.contains(search.trim(), ignoreCase = true) }
        }
    }
    SheetFrame("Alert history", close, titleAction = {
        if (records.isNotEmpty() || error.isNotEmpty()) CompactAction("Clear alert history", Icons.Outlined.DeleteSweep) {
            clearing = true
        }
    }) {
        SheetList {
            item {
                if (error.isNotEmpty()) RuleWarning(error)
                AlertPermission(app)
                if (rows.size > 6 || search.isNotEmpty()) Field("Search alerts", search) { search = it }
                if (visible.isEmpty()) Caption(when {
                    !ready -> "Loading alerts…"
                    search.isNotEmpty() -> "No matching alerts"
                    else -> "No alerts yet. Set up an alert on a saved view."
                })
            }
            items(visible, key = { it.record.token }) { item ->
                val record = item.record
                val time = HistoryEntry("", record.time).dateText(HistorySource.EVENTS)
                val baseline = when {
                    !record.kind.isFirst || record.value.isEmpty() -> ""
                    record.since == null -> "No earlier matches in this period"
                    else -> "Compared with " + requestCount(record.compared) + " since " +
                        HistoryEntry("", record.since).dateText()
                }
                Panel {
                    Line(item.name, joinFields(time, record.summary()), leading = { AppIcon(item.app) },
                        description = joinFields(labels[item.app].orEmpty(),
                            item.destination.takeUnless { it == record.value }.orEmpty()), onClick = { open(record.eventId) })
                    if (baseline.isNotEmpty()) Caption(baseline)
                }
            }
        }
    }
    if (clearing) DecisionDialog("Clear alert history?", "Saved views, alert settings and Activity events will stay.",
        "Clear", { clearing = false }) { clearing = false; app.alerts.clear() }
}
