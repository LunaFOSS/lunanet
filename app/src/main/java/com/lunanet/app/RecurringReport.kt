package com.lunanet.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Composable
internal fun RecurringReport(
    patterns: List<RecurringTraffic>?, open: (ReportEvidence) -> Unit, labels: Map<String, String> = emptyMap(),
    close: () -> Unit,
) {
    SheetFrame("Recurring traffic", close, titleAction = {
        HelpButton("How Luna finds patterns") {
            Caption("Luna looks for at least five visits by one app to the same name or IP, using the same transport and port. DNS lookups are counted separately.")
            Section("Timing")
            Caption("Events starting within two seconds count as one visit. Each gap must be at least ten seconds and within 10% of the average of the first four gaps.")
            Caption("A new recording session or a pause in saving history starts a new search. Blocked and failed attempts, DNS errors and events without an app are skipped.")
            Section("Names")
            Caption("≈ means at least one connection was matched by DNS. Several names can share an IP address.")
        }
    }) {
        if (patterns == null) return@SheetFrame DelayedProgress()
        val names = rememberAppNames(remember(patterns) { patterns.mapTo(mutableSetOf()) { it.latest.app } }).ifEmpty { labels }
        SheetList {
            if (patterns.isEmpty()) item {
                Caption("No regular pattern found. Luna needs at least five visits to the same destination.")
            }
            items(patterns) { pattern ->
                Box(Modifier.padding(bottom = 10.dp)) {
                    PatternCard(pattern, HistoryField.APP.display(pattern.latest.app, names), open)
                }
            }
        }
    }
}

@Composable
private fun PatternCard(pattern: RecurringTraffic, appLabel: String, open: (ReportEvidence) -> Unit) = with(pattern) {
    val name = if (total.inferred > 0) "≈ ${latest.destination}" else latest.destination
    val transport = listOfNotNull(latest.protocol.uppercase().ifBlank { null }, latest.destPort.takeIf { it > 0 })
        .joinToString(" ")
    val typical = ((interval + 500) / 1_000).seconds
    val timing = joinFields("Every $typical", "$visits times", trafficBytes(total.up + total.down))
    fun count(value: Int, known: Int) =
        if (known == total.count) "$value of $known events" else "$value of $known known"
    Panel {
        Line(name, joinFields(appLabel, if (latest.dns) "DNS" else "", transport),
            leading = { AppIcon(latest.app) }, description = timing,
            onClick = { open(ReportEvidence(name, events, query())) })
        Disclosure("Timing and data") {
            DetailField("First event", timestamp(events.last().time))
            DetailField("Last event", timestamp(latest.time))
            DetailField("Average interval", interval.milliseconds.toString())
            if (shortest != longest) DetailField("Interval range", "${shortest.milliseconds} – ${longest.milliseconds}")
            DetailField("Visits", visits.toString())
            DetailField("Events", total.count.toString())
            if (total.inferred > 0) DetailField("Inferred names", "${total.inferred} of ${total.count}")
            if (knownActivity > 0) DetailField("In background", count(background, knownActivity))
            if (knownScreen > 0) DetailField("Screen off or dozing", count(screenOff, knownScreen))
            DetailField("Uploaded", trafficBytes(total.up))
            DetailField("Downloaded", trafficBytes(total.down))
        }
    }
}
