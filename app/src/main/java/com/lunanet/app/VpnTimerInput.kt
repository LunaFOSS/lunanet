package com.lunanet.app

import androidx.compose.runtime.*

private val intervals = linkedMapOf(
    "1" to "1 minute", "5" to "5 minutes", "15" to "15 minutes", "30" to "30 minutes",
    "60" to "1 hour", "240" to "4 hours", MAX_VPN_TIMER_MINUTES.toString() to "1 day", "" to "Custom",
)

// Keep custom input, even an unfinished number, when the user temporarily
// switches off rotation, server reuse or on-demand startup.
internal class VpnTimerInput(initialMinutes: Int) {
    private var digits by mutableStateOf(initialMinutes.toString())
    private var custom by mutableStateOf(digits !in intervals)
    val minutes: Int? get() = digits.toIntOrNull()?.takeIf { it in 1..MAX_VPN_TIMER_MINUTES }

    @Composable
    fun Field(label: String) {
        Pick(label, if (custom) "" else digits, intervals) {
            custom = it.isEmpty()
            if (!custom) digits = it
        }
        if (custom) NumberField("Minutes (1–1,440)", digits) { digits = it }
        if (minutes == null) RuleWarning("Enter 1 to 1,440 minutes.")
    }
}
