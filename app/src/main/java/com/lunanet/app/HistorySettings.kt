package com.lunanet.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun HistoryOptions.savingSummary() =
    (if (persistent) "History saved" else "Session only") + " · " +
        if (captureKiB == UNLIMITED_CAPTURE) "Unlimited capture" else captureLabel(captureKiB)

@Composable
private fun HistoryPersistence(history: History, options: HistoryOptions) {
    val detail = if (options.persistent) "Keep new events, captures and daily totals after stopping."
        else "New activity clears when Luna Net stops. Saved history stays."
    Toggle("Save new activity", detail, options.persistent) { enabled ->
        history.configure { it.copy(persistent = enabled) }
    }
}

@Composable
internal fun HistorySettings(history: History) {
    val state by history.state.collectAsStateWithLifecycle()
    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (!state.ready) {
        if (state.unsupportedVersion) ClearHistory(history, state)
        else if (state.error == null) HistoryProgress(state)
        return
    }
    val operation by history.deletion.collectAsStateWithLifecycle()
    val running = operation?.takeIf { it.running }
    val options = running?.change?.applyTo(state.options) ?: state.options
    PageColumns(first = {
        Section("Recording")
        Panel {
            HistoryPersistence(history, options)
            HorizontalDivider()
            ActivityLimit("How much to capture", options.captureKiB, captureSizes,
                "Per direction", { captureLabel(it, first = true) }, listOf("KiB", "MiB", "GiB"),
                unlimited = UNLIMITED_CAPTURE,
                hint = "Applies to new connections. App data and packets each get this much space in each direction.") { limit ->
                history.configure { it.copy(captureKiB = limit) }
            }
        }
        Caption("Captures can include passwords.")
        val unlimited = options.captureKiB == UNLIMITED_CAPTURE
        val totalKiB = options.captureKiB * 4L
        if (options.maxCaptureMiB > 0 && (unlimited || totalKiB > options.maxCaptureMiB * 1024L)) {
            Caption("Capture storage is ${historySizeLabel(options.maxCaptureMiB)}. Larger captures are removed when the connection closes. History stays.")
        } else if (unlimited) {
            Caption("Unlimited capture can fill your storage.")
        } else if (options.captureKiB >= 256) {
            Caption("Up to ${captureAmount(totalKiB)} per connection.")
        }
        StorageSummary(running?.remainingHistory ?: state.historyBytes, running?.remainingCaptures ?: state.captureBytes, options)
        ClearHistory(history, state)
    }, second = {
        Section("Automatic cleanup")
        Panel {
            Section("History")
            CleanupLimit(history, state, options, operation, RetentionLimit.DAYS)
            HorizontalDivider()
            CleanupLimit(history, state, options, operation, RetentionLimit.STORAGE)
            HorizontalDivider()
            CleanupLimit(history, state, options, operation, RetentionLimit.COUNT)
        }
        Panel {
            Section("Captured data")
            CleanupLimit(history, state, options, operation, RetentionLimit.CAPTURE_DAYS)
            HorizontalDivider()
            CleanupLimit(history, state, options, operation, RetentionLimit.CAPTURE_STORAGE)
        }
        Caption("Removing a capture keeps the event. Deleting an event removes its capture too.")
    })
}

@Composable
private fun StorageSummary(history: Long, captures: Long, options: HistoryOptions) {
    val palette = MaterialTheme.colorScheme
    val total = history + captures
    @Composable fun Part(label: String, amount: Long, limit: Int, color: Color) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(10.dp).background(color, CircleShape))
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(if (limit > 0) "${trafficBytes(amount)} of ${historySizeLabel(limit)}" else trafficBytes(amount),
                style = MaterialTheme.typography.bodyMedium)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Section("${trafficBytes(total)} used")
        Row(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(palette.surfaceVariant)) {
            if (history > 0) Spacer(Modifier.fillMaxHeight().weight(history.toFloat()).background(palette.primary))
            if (captures > 0) Spacer(Modifier.fillMaxHeight().weight(captures.toFloat()).background(palette.tertiary))
        }
        Part("History", history, options.maxMiB, palette.primary)
        Part("Captured data", captures, options.maxCaptureMiB, palette.tertiary)
    }
}

@Composable
private fun ClearHistory(history: History, state: HistoryState) {
    val deletion by history.deletion.collectAsStateWithLifecycle()
    deletion?.let { result ->
        if (result.change == null) Panel { HistoryDeletionStatus(history, result, state.sessionStart != 0L) }
        if (result.change == null && (result.running || (result.all && result.stage == HistoryDeletion.Stage.SUCCEEDED))) return
    }
    val busy = deletion?.running == true
    val reset = state.unsupportedVersion
    if (!reset && state.completedCount == 0 && state.daily.isEmpty()) return
    var confirm by rememberMenuState<Boolean?>(null, reset)
    val detail = if (reset) "" else joinFields(requestCount(state.completedCount),
        if (state.daily.size == 1) "1 daily total" else "${state.daily.size} daily totals")
    Panel {
        if (state.completedCaptureBytes > 0) {
            Line("Clear captured data", trafficBytes(state.completedCaptureBytes), onClick = if (busy) null else ({ confirm = true })) {
                Icon(Icons.Outlined.DeleteOutline, null, tint = MaterialTheme.colorScheme.error)
            }
            HorizontalDivider()
        }
        Line("Clear history", detail, onClick = if (busy) null else ({ confirm = false })) {
            Icon(Icons.Outlined.DeleteOutline, null, tint = MaterialTheme.colorScheme.error)
        }
    }
    confirm?.let { captures ->
        val question = when {
            reset -> "Delete all saved events, captures and daily totals and reset activity settings? This can’t be undone."
            captures -> "Delete captured packets and app data from completed connections? History and daily totals stay."
            else -> "Delete all completed events, captures and daily totals? Active connections stay."
        }
        HistoryConfirm("$question Saved bookmarks are kept.", "Delete", { confirm = null }) {
            confirm = null
            when {
                reset -> history.resetUnsupported()
                captures -> history.clearCaptures()
                else -> history.delete()
            }
        }
    }
}

@Composable
internal fun HistoryDeletionStatus(history: History, result: HistoryDeletion, recording: Boolean) {
    val change = result.change
    val progress = if (result.freed > 0) "${trafficBytes(result.freed)} freed" else ""
    Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        when (result.stage) {
            HistoryDeletion.Stage.RUNNING -> {
                val title = when {
                    change != null -> "Applying limit…"
                    result.capturesOnly -> "Clearing captured data…"
                    result.all -> "Clearing history…"
                    else -> "Deleting records…"
                }
                Line(title, progress) { CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp) }
            }
            HistoryDeletion.Stage.SUCCEEDED -> {
                val title = when {
                    change != null -> "Limit applied"
                    result.capturesOnly -> "Captured data cleared"
                    result.all -> "History cleared"
                    else -> "Selection deleted"
                }
                Line(title, if (result.all && recording) "Active connections and new activity still appear." else progress,
                    Icons.Outlined.Check)
            }
            HistoryDeletion.Stage.FAILED -> {
                val state by history.state.collectAsStateWithLifecycle()
                val saved = change != null && change.limit.current(state.options) == change.value
                val title = when {
                    saved -> "Limit saved. Cleanup interrupted."
                    change != null -> "Couldn’t save the limit"
                    result.capturesOnly -> "Couldn’t clear captured data"
                    result.all -> "Couldn’t clear history"
                    else -> "Couldn’t delete records"
                }
                val help = if (saved) "Luna will retry during automatic cleanup." else "Check available storage and try again."
                Line(title, joinFields(progress, help)) {
                    IconButton(onClick = { history.dismissDeletion(result) }) { Icon(Icons.Outlined.Close, "Dismiss") }
                }
            }
        }
    }
}

private fun historySizeLabel(mib: Int) = captureAmount(mib * 1024L)
private val storageSizes = listOf(16, 32, 64, 128, 256, 512, 1024, 2048, 4096)
private val retentionDays = listOf(1, 3, 7, 14, 30, 90, 180, 365)
private val eventCounts = listOf(100, 500, 1000, 5000, 10000, 25000, 50000, 100000)

@Composable
private fun CleanupLimit(
    history: History, state: HistoryState, options: HistoryOptions, operation: HistoryDeletion?, limit: RetentionLimit,
) {
    val current = limit.current(options)
    val captureAge = limit == RetentionLimit.CAPTURE_DAYS
    val maximum = if (captureAge && options.days > 0) options.days else Int.MAX_VALUE
    val (field, values) = when (limit) {
        RetentionLimit.DAYS, RetentionLimit.CAPTURE_DAYS -> "Days" to retentionDays.filter { it <= maximum }
        RetentionLimit.COUNT -> "Events" to eventCounts
        else -> "Size" to storageSizes
    }
    val units = if (limit == RetentionLimit.STORAGE || limit == RetentionLimit.CAPTURE_STORAGE)
        listOf("MiB", "GiB") else emptyList()
    val unlimited = if (captureAge) "Same as history" else "No limit"
    fun describe(value: Int) = when (limit) {
        RetentionLimit.DAYS, RetentionLimit.CAPTURE_DAYS -> if (value == 1) "Today only" else "$value days"
        RetentionLimit.COUNT -> "%,d".format(value)
        else -> historySizeLabel(value)
    }
    val hint = when (limit) {
        RetentionLimit.STORAGE -> "Event details and daily totals. Captured data has its own limit."
        RetentionLimit.CAPTURE_STORAGE -> "When connections close, Luna removes the oldest captures first. Event details stay."
        RetentionLimit.CAPTURE_DAYS -> "Captures can only last as long as their events."
        RetentionLimit.COUNT -> "Daily totals don’t count toward this limit."
        else -> ""
    }
    var pending by rememberMenuState<CleanupChange?>(null, current)
    val changing = operation?.change?.limit == limit
    val status = remember { BringIntoViewRequester() }
    if (changing) LaunchedEffect(operation.stage) { status.bringIntoView() }
    if (operation?.running == true) {
        val detail = if (current == 0) unlimited else describe(current)
        if (changing) {
            val freed = if (operation.freed > 0) "${trafficBytes(operation.freed)} freed" else ""
            Box(Modifier.bringIntoViewRequester(status).semantics { liveRegion = LiveRegionMode.Polite }) {
                Line(limit.title, detail, description = joinFields("Applying limit…", freed)) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                }
            }
        } else Line(limit.title, detail)
    } else {
        ActivityLimit(limit.title, current, values, field, ::describe, units, hint = hint, unlimitedLabel = unlimited,
            maximum = maximum) { value ->
            val change = CleanupChange(limit, value)
            if (state.storageBytes > 0 && change.tighterThan(state.options)) pending = change
            else if (value != current) history.changeLimit(change)
        }
    }
    if (changing && !operation.running) {
        Box(Modifier.bringIntoViewRequester(status)) {
            HistoryDeletionStatus(history, operation, state.sessionStart != 0L)
        }
    }
    pending?.let { change ->
        val impact by produceState<CleanupImpact?>(null, change) {
            value = withContext(Dispatchers.Default) { change.preview(state) }
        }
        val selection = "${limit.title} · ${describe(change.value)}"
        val detail = impact?.let { it.describe(limit.capturesOnly) } ?: "Calculating cleanup…"
        DecisionDialog("Apply this limit?", "$selection\n\n$detail", "Apply", { pending = null },
            enabled = impact != null) {
            pending = null
            history.changeLimit(change)
        }
    }
}

private fun CleanupImpact.describe(capturesOnly: Boolean): String {
    val parts = buildList {
        if (events > 0) add(if (events == 1) "1 event" else "%,d events".format(events))
        if (captures > 0) add(if (captures == 1) "1 capture" else "%,d captures".format(captures))
        if (totals > 0) add(if (totals == 1) "1 daily total" else "%,d daily totals".format(totals))
    }
    if (parts.isEmpty()) return "Nothing needs to be removed right now."
    val action = if (parts.size == 1) "Remove ${parts.single()} and free about ${trafficBytes(bytes)}."
        else "Remove ${parts.dropLast(1).joinToString(", ")} and ${parts.last()}. This frees about ${trafficBytes(bytes)}."
    return if (capturesOnly) "$action History stays." else action
}

@Composable
private fun ActivityLimit(
    label: String, current: Int, values: List<Int>, field: String, describe: (Int) -> String,
    units: List<String>, unlimited: Int = 0, hint: String = "", unlimitedLabel: String = "No limit",
    maximum: Int = Int.MAX_VALUE, choose: (Int) -> Unit,
) {
    var custom by rememberMenuState(false)
    val choices = buildMap {
        put("custom", "Custom…")
        for (value in (values + current).distinct().sorted()) if (value > 0) put(value.toString(), describe(value))
        put(unlimited.toString(), unlimitedLabel)
    }
    Pick(label, current.toString(), choices, hint, searchable = false) {
        if (it == "custom") custom = true else choose(it.toInt())
    }
    if (custom) CustomLimit(label, field, current, units, maximum, { custom = false }, choose)
}

@Composable
private fun CustomLimit(
    title: String, field: String, initial: Int, units: List<String>, maximum: Int,
    close: () -> Unit, choose: (Int) -> Unit,
) {
    fun scale(index: Int) = 1 shl (10 * index)
    var unit by remember { mutableIntStateOf(units.indices.lastOrNull { initial > 0 && initial % scale(it) == 0 } ?: 0) }
    var text by remember { mutableStateOf(if (initial > 0) (initial / scale(unit)).toString() else "") }
    val max = maximum / scale(unit)
    val amount = text.toIntOrNull()?.takeIf { it in 1..max }
    val invalid = text.isNotEmpty() && amount == null
    DialogBack(close)
    AlertDialog(onDismissRequest = close,
        properties = DialogProperties(securePolicy = LocalScreenshotPolicy.current, usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false),
        modifier = Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp),
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = {
            val scroll = rememberScrollState()
            Column(Modifier.scrollbar(scroll).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text(field) },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = invalid, supportingText = if (invalid) { {
                        Text(when (maximum) {
                            1 -> "History lasts one day. Enter 1 or choose Same as history."
                            Int.MAX_VALUE -> "Enter a whole number from 1 to $max."
                            else -> "History lasts $maximum days. Enter 1 to $max."
                        })
                    } } else null)
                if (units.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    units.forEachIndexed { index, label ->
                        FilterChip(unit == index, { unit = index }, label = { Text(label) })
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
        confirmButton = {
            Button(enabled = amount != null, onClick = { amount?.let { choose(it * scale(unit)) }; close() }) {
                Text("Save")
            }
        })
}

@Composable
internal fun HistoryCaption(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun HistoryConfirm(
    question: String, action: String, cancel: () -> Unit,
    extra: @Composable (() -> Unit)? = null, confirm: () -> Unit,
) {
    DialogBack(cancel)
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(question, style = MaterialTheme.typography.titleMedium) },
        text = extra,
        confirmButton = { TextButton(onClick = confirm) { Text(action, color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
    )
}
