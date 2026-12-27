package com.lunanet.app

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

internal val Doc.lockTimeoutSeconds get() = optInt("lockTimeoutSeconds", 0).coerceAtLeast(0)

// Main thread only. A fresh process always starts locked, even after state restoration.
internal class AppLockGrace {
    private var leftAt: Long? = null

    fun leave() { if (leftAt == null) leftAt = SystemClock.elapsedRealtime() }
    fun clear() { leftAt = null }

    fun resume(timeoutSeconds: Int): Boolean {
        val start = leftAt ?: return false
        clear()
        return SystemClock.elapsedRealtime() - start in 0L until timeoutSeconds * 1_000L
    }
}

private val timePresets = linkedMapOf(
    0 to "Immediately", 15 to "15 seconds", 30 to "30 seconds", 60 to "1 minute",
    300 to "5 minutes", 900 to "15 minutes", 3600 to "1 hour",
)

internal fun timeoutLabel(value: Int) = timePresets[value] ?: buildList {
    if (value >= 3600) add("${value / 3600} h")
    if (value / 60 % 60 > 0) add("${value / 60 % 60} min")
    if (value % 60 > 0) add("${value % 60} s")
}.joinToString(" ")

@Composable
internal fun AppLockTimeout(seconds: Int, locked: Boolean, save: (Int) -> Unit) {
    TimeChoice("App lock timeout", seconds, if (locked) "Time away before Luna Net locks again."
        else "This timeout applies when Require screen lock is on.", save = save)
}

@Composable
internal fun TimeChoice(title: String, seconds: Int, hint: String = "", zero: String = "Immediately",
    limit: Int = Int.MAX_VALUE, save: (Int) -> Unit) {
    var custom by rememberMenuState(false)
    val options = remember(seconds, zero) {
        (timePresets.keys + seconds).sorted().associate { it.toString() to if (it == 0) zero else timeoutLabel(it) } + ("custom" to "Custom…")
    }
    Pick(title, seconds.toString(), options, searchable = false, hint = hint) {
        if (it == "custom") custom = true else save(it.toInt())
    }
    if (custom) CustomTimeout(seconds, { custom = false }, limit, zero, save)
}

@Composable
private fun CustomTimeout(initial: Int, close: () -> Unit, limit: Int, zero: String, save: (Int) -> Unit) {
    var hours by remember { mutableStateOf((initial / 3600).initialValue()) }
    var minutes by remember { mutableStateOf((initial / 60 % 60).initialValue()) }
    var seconds by remember { mutableStateOf((initial % 60).initialValue()) }
    val m = minutes.parsePart(59)
    val s = seconds.parsePart(59)
    val extra = (m ?: 0) * 60 + (s ?: 0)
    val maxHours = (Int.MAX_VALUE - extra) / 3600
    val h = hours.parsePart(maxHours)
    val total = if (h != null && m != null && s != null) h * 3600 + extra else null
    DialogBack(close)
    AlertDialog(onDismissRequest = close,
        properties = DialogProperties(securePolicy = LocalScreenshotPolicy.current, usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false),
        modifier = Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp),
        title = { Text("Custom timeout", style = MaterialTheme.typography.titleLarge) },
        text = {
            val scroll = rememberScrollState()
            Column(Modifier.scrollbar(scroll).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TimePart("Hours", hours, maxHours) { hours = it }
                TimePart("Minutes", minutes, 59) { minutes = it }
                TimePart("Seconds", seconds, 59) { seconds = it }
                if (total == 0) Caption(if (limit == Int.MAX_VALUE) "Lock immediately when you leave Luna Net." else zero)
                if (total != null && total > limit) RuleWarning("Choose a time up to ${timeoutLabel(limit)}.")
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
        confirmButton = {
            Button(enabled = total != null && total <= limit, onClick = { total?.let(save); close() }) { Text("Save") }
        })
}

private fun Int.initialValue() = if (this == 0) "" else toString()
private fun String.parsePart(max: Int) = if (isEmpty()) 0 else toIntOrNull()?.takeIf { it in 0..max }

@Composable
private fun TimePart(label: String, value: String, max: Int, edit: (String) -> Unit) {
    val invalid = value.parsePart(max) == null
    OutlinedTextField(value, edit, Modifier.fillMaxWidth(), label = { Text(label) }, placeholder = { Text("0") },
        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        isError = invalid, supportingText = if (invalid) { { Text("0–$max") } } else null)
}
