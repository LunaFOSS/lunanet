package com.lunanet.app

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay

private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")
private fun ResolverSnapshot.timeLabel() = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(clock)

@Composable
private fun elapsedUntil(deadline: Long): Long {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val now by produceState(SystemClock.elapsedRealtime(), lifecycle, deadline) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            value = SystemClock.elapsedRealtime()
            while (value < deadline) {
                delay(1_000)
                value = SystemClock.elapsedRealtime()
            }
        }
    }
    return now
}

@Composable
internal fun NextCheck(done: Int, count: Int, nextAt: Long) {
    val remaining = (nextAt - elapsedUntil(nextAt)).coerceAtLeast(0)
    Caption("$done of $count checks · Next in ${(remaining + 999) / 1_000} s")
}

@Composable
internal fun ResolverTimeline(record: String, choices: List<ResolverChoice>, rounds: List<ResolverRound>) {
    var type by remember(record) { mutableStateOf(if (record == "addresses") "A" else record) }
    if (record == "addresses") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (option in listOf("A", "AAAA")) {
            FilterChip(type == option, { type = option }, { Text(if (option == "A") "A · IPv4" else "AAAA · IPv6") })
        }
    }
    val series = remember(type, rounds) { resolverTimeline(type, rounds) }
    var pinned by remember { mutableIntStateOf(-1) }
    val selected = if (pinned in series.indices) pinned else series.lastIndex
    val snapshot = series[selected]
    val latest = series.last()
    Panel {
        Line(if (latest.converged) "Servers now agree" else latest.result.label, "Latest · ${latest.timeLabel()}") {
            HelpButton("Reading DNS changes") {
                Line("Answers", "Matching numbers mean the same complete answer, ignoring record order and TTL. A dash means the reply was missing, incomplete or an error.")
                Line("Changes", "An asterisk marks a different answer from the last complete reply on that path. Differences can reflect server location, caching or DNS updates.")
                Line("Time to live", "Each cell shows the shortest TTL in that reply. The countdown estimates time remaining from receipt. Expiry alone can’t tell you if a server is out of date.")
                Line("Agreement", "Only the selected servers and routes are compared. They may refresh at different times.")
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Time", Modifier.weight(1.6f), style = MaterialTheme.typography.labelMedium)
            for (i in choices.indices) Text("#${i + 1}", Modifier.weight(1f), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.labelMedium)
        }
        ScrollList(Modifier.fillMaxWidth().heightIn(max = 230.dp)) {
            items(series.indices.reversed().toList()) { index ->
                TimelineRow(series[index], index == selected) { pinned = if (index == series.lastIndex) -1 else index }
            }
        }
        Caption("Tap a check to inspect it. Each number identifies an answer, with its shortest TTL below. * Changed · — Incomplete")
    }
    if (pinned >= 0) TextButton({ pinned = -1 }) { Text("Return to latest") }
    Section("Check ${selected + 1} · ${snapshot.timeLabel()}")
    if (selected != series.lastIndex || latest.converged) Caption(snapshot.result.label)
    if (snapshot.result == AnswerComparison.DIFFERENT)
        Caption("Answers can vary by location and cache. A difference alone doesn’t tell you which answer is newer.")
    val deadline = snapshot.samples.maxOf { it.receivedMs + (it.ttl ?: 0L) * 1_000 }
    val now = elapsedUntil(deadline)
    DisclosureGroup {
        choices.forEachIndexed { index, choice ->
            val sample = snapshot.samples[index]
            val summary = joinFields(
                sample.group?.let { "Answer $it" }.orEmpty(), if (sample.changed) "Changed" else "",
                when (val left = sample.remaining(now)) {
                    null -> ""
                    0L -> "TTL expired"
                    else -> "TTL ${historyDuration(left * 1_000)} left"
                },
            )
            val title = "#${index + 1}  ${choice.server.resolverLabel()}"
            val value = if (sample.firstValue.length <= 96) sample.firstValue else sample.firstValue.take(96) + "…"
            Disclosure(title, listOf(choice.route.name, value, summary).filter { it.isNotEmpty() }.joinToString("\n")) {
                Caption(choice.route.name)
                if (summary.isNotEmpty()) Caption(summary)
                val response = rounds[selected].answers[index]
                if (response == null) Caption("This server couldn’t be checked on the selected route.")
                else DnsResult(response)
            }
        }
    }
}

@Composable
private fun TimelineRow(snapshot: ResolverSnapshot, selected: Boolean, pick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tint = if (selected) colors.surfaceContainerHighest else colors.surfaceContainerLow
    Row(Modifier.fillMaxWidth().background(tint).clickable(role = Role.Button, onClick = pick)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(snapshot.timeLabel(), Modifier.weight(1.6f), style = MaterialTheme.typography.labelSmall)
        snapshot.samples.forEachIndexed { index, sample ->
            val group = sample.group
            val background = when (group?.rem(3)) {
                null -> colors.surfaceContainerHigh
                1 -> colors.primaryContainer
                2 -> colors.secondaryContainer
                else -> colors.tertiaryContainer
            }
            val mark = group?.toString()?.plus(if (sample.changed) "*" else "") ?: "—"
            val description = joinFields("Server ${index + 1}", group?.let { "Answer $it" } ?: "Incomplete",
                if (sample.changed) "Changed" else "", sample.ttl?.let { "TTL $it seconds" }.orEmpty())
            Column(Modifier.weight(1f).padding(2.dp).background(background, MaterialTheme.shapes.small)
                .semantics { contentDescription = description }.padding(vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(mark, style = MaterialTheme.typography.labelLarge, color = contentColorFor(background))
                val ttl = sample.ttl
                if (ttl != null) Text(when {
                    ttl < 1_000 -> "${ttl}s"
                    ttl < 60_000 -> "${ttl / 60}m"
                    ttl < 864_000 -> "${ttl / 3600}h"
                    else -> "${ttl / 86400}d"
                }, style = MaterialTheme.typography.labelSmall, color = contentColorFor(background))
            }
        }
    }
}
