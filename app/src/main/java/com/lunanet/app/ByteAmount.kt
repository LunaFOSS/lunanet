package com.lunanet.app

import androidx.compose.runtime.*

// Carrier plans often use decimal units. Keep the exact byte count when reopening an editor.
private val byteAmountUnits = mapOf(
    "B" to 1L, "KiB" to 1_024L, "MB" to 1_000_000L, "MiB" to 1_048_576L,
    "GB" to 1_000_000_000L, "GiB" to 1_073_741_824L,
)

internal fun byteAmountUnit(amount: Long) =
    if (amount <= 0) "MB" else byteAmountUnits.entries.last { amount % it.value == 0L }.key

internal fun byteAmountLabel(amount: Long): String {
    val unit = byteAmountUnit(amount)
    return "${amount / byteAmountUnits.getValue(unit)} $unit"
}

// Keep unfinished and overflowing input in the editor while a section is closed.
internal class TrafficAmount(initial: Long = 0, private val defaultUnit: String = "MB") {
    constructor(rule: Doc) : this(rule.takeUnless { it.text("trafficMetric") == "connections" }
        ?.text("trafficLimit")?.toLongOrNull() ?: 0L)

    private var unit by mutableStateOf(if (initial > 0) byteAmountUnit(initial) else defaultUnit)
    private var digits by mutableStateOf(if (initial > 0) (initial / byteAmountUnits.getValue(unit)).toString() else "")
    val bytes: Long? get() {
        val multiplier = byteAmountUnits.getValue(unit)
        return digits.toLongOrNull()?.takeIf { it in 0..Long.MAX_VALUE / multiplier }?.times(multiplier)
    }
    val invalid get() = digits.isNotEmpty() && bytes == null

    fun clear() {
        unit = defaultUnit
        digits = ""
    }

    @Composable
    fun Fields(label: String, change: (String?) -> Unit = {}) {
        NumberField(label, digits) {
            digits = it
            change(bytes?.toString())
        }
        Pick("Unit", unit, byteAmountUnits.keys.associateWith { it }, hint = "1 GB is 1,000 MB. 1 GiB is 1,024 MiB.") {
            unit = it
            change(bytes?.toString())
        }
    }
}
