package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
private fun elapsed(time: Long, start: Long): String {
    if (!packetTimeKnown(time) || !packetTimeKnown(start)) return "Timing unavailable"
    val micros = time - start
    return when {
        micros < 0 -> "Timing unavailable"
        micros < 1_000 -> "$micros µs"
        else -> "${micros / 1000.0} ms"
    }
}

@Composable
internal fun TcpAnalysisSheet(
    source: CaptureParts, ip: String, limited: Boolean, httpEntry: HistoryEntry? = null, close: () -> Unit,
) {
    Sheet("TCP analysis", close) {
        var pages by remember { mutableIntStateOf(0) }
        val result by produceState<TcpAnalysis?>(null, source) {
            value = withContext(Dispatchers.Default) { TcpAnalysis.scan(source, ip) { pages = it } }
        }
        val report = result
        if (report == null) {
            Caption("Reading saved packets · $pages of ${source.count("pcap")} pages")
            LinearProgressIndicator(Modifier.fillMaxWidth())
            return@Sheet
        }
        val scanned = report.packets - report.skipped
        Caption("${packetEndpoints()} · $scanned TCP packets")
        report.missingPage?.let { RuleWarning("Stopped at page ${it + 1}. Saved packets unavailable.") }
        if (limited) Caption("Partial capture")
        if (report.skipped > 0) Caption("Skipped ${report.skipped} fragmented or unreadable packets")
        if (scanned == 0L) return@Sheet

        var selected by rememberMenuState<TcpPacket?>(null)
        PageColumns(first = {
            Section("Handshake")
            val start = report.syn
            if (start == null) Caption("No opening SYN captured")
            else Panel {
                Line("SYN · #${start.number}", "Sent", onClick = { selected = start })
                report.synAck?.let {
                    Line("SYN ACK · #${it.number}", "${elapsed(it.micros, start.micros)} after SYN",
                        onClick = { selected = it })
                }
                report.ack?.let {
                    Line("ACK · #${it.number}", "${elapsed(it.micros, start.micros)} total",
                        onClick = { selected = it })
                } ?: Caption("Handshake incomplete in capture")
            }
        }, second = {
            Section("TCP events")
            var group by rememberMenuState<TcpFindings?>(null)
            Panel {
                for (item in listOf(report.repeats, report.duplicates, report.resets, report.zeroWindows)) {
                    if (item.count == 0L) DetailField(item.title, "0")
                    else Line("${item.title} · ${item.count}", onClick = { group = item })
                }
            }
            group?.let { events ->
                SheetFrame(events.title, { group = null }) {
                    SheetList {
                        if (events === report.repeats) item {
                            Caption("The same sender repeated a sequence range. Payloads may differ.")
                        }
                        if (events.count > events.examples.size) item {
                            Caption("First ${events.examples.size} of ${events.count}")
                        }
                        items(events.examples) { finding ->
                            val ref = finding.packet
                            val direction = if (ref.received) "Received" else "Sent"
                            Line("#${ref.number} · $direction · ${elapsed(ref.micros, report.firstMicros)}",
                                finding.details, onClick = { selected = ref })
                            finding.earlier?.let { prior ->
                                TextButton(onClick = { selected = prior }) { Text("Earlier packet #${prior.number}") }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        })
        selected?.let { ref ->
            Sheet("Packet ${ref.number}", { selected = null }) {
                var loading by remember { mutableStateOf(true) }
                val packet by produceState<PacketInfo?>(null, ref) {
                    value = withContext(Dispatchers.Default) {
                        val bytes = source.read("pcap", ref.page) ?: return@withContext null
                        val slice = parsePackets(bytes).getOrNull(ref.index) ?: return@withContext null
                        if (slice.micros == ref.micros) PacketInfo(bytes, slice, ip, source.filePeerPort) else null
                    }
                    loading = false
                }
                val current = packet
                when {
                    loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    current == null -> Caption("Saved packet unavailable")
                    else -> CapturedPacket(current, report.firstMicros, ref.number, source, ip, limited, httpEntry)
                }
            }
        }
    }
}
