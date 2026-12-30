package com.lunanet.app

import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val LocalFileFlow = staticCompositionLocalOf<OfflineFlow?> { null }

@Composable
internal fun packetEndpoints() = if (LocalFileFlow.current == null) "App ↔ Luna Net" else "Source ↔ Peer"

@Composable
internal fun packetTimeKnown(micros: Long) = micros != 0L || LocalFileFlow.current == null

@Composable
internal fun packetOffset(time: Long, start: Long) =
    if (packetTimeKnown(time) && packetTimeKnown(start)) "${(time - start) / 1000.0} ms" else "Time unavailable"

private fun packetCountText(count: Int) = if (count == 1) "1 packet" else "$count packets"

private enum class FlowTool { PACKETS, STREAM, ANALYSIS }

@Composable
internal fun OfflineFlowDetails(visit: FlowVisit, inspect: (OfflineFlow) -> Unit, close: () -> Unit) {
    val flow = visit.flow
    val row = flow.entry
    val file = visit.capture
    val source = remember(visit) { file.parts(flow) }
    val info = remember(visit) { Doc(row.diagnostics) }
    val tcp = row.protocol == "tcp"
    val limited = flow.truncated > 0
    var tool by rememberMenuState<FlowTool?>(null)
    CompositionLocalProvider(LocalFileFlow provides flow) {
        Sheet(if (row.dns) "DNS lookup" else "Flow details", close, visit.sheet) {
            val scope = rememberCoroutineScope()
            val capture = remember(source) {
                DetailCapture(scope, row, info.text("dnsHint")) {
                    withContext(Dispatchers.Default) { source.forOfflineInspection(row) }
                }
            }
            Caption(joinFields(file.name, "Interface ${flow.interfaceId + 1}"))
            PageColumns(first = {
                Panel {
                    DetailField("Peer", row.ip)
                    DetailField(row.nameSource, row.domain)
                    DetailField("Protocol", row.fileProtocol)
                    DetailField("Outcome", flow.outcome.title)
                    if (row.dnsCode.isNotBlank()) DetailField("DNS response", joinFields(row.dnsCode, row.dnsResponse?.meaning.orEmpty()))
                    if (row.dnsAnswers.isNotEmpty()) DetailField("Answers", row.dnsAnswers.joinToString("\n"))
                    DetailField("Source", joinFields(flow.source, if (row.sourcePort > 0) "Port ${row.sourcePort}" else ""))
                    DetailField("Sent", "${trafficBytes(row.up)} · ${packetCountText(info.optInt("packetsSent"))}")
                    DetailField("Received", "${trafficBytes(row.down)} · ${packetCountText(info.optInt("packetsReceived"))}")
                    val start = flow.firstMicros
                    val end = flow.lastMicros
                    if (start != null && end != null) {
                        DetailField("First packet", timestamp(start / 1000))
                        if (flow.packets > 1) DetailField("Time covered", if (end - start < 1000) "${end - start} µs"
                            else historyDuration((end - start) / 1000))
                    }
                    if (info.has("untimed")) DetailField("Without time", info.optInt("untimed").toString())
                    if (limited) DetailField("Truncated", flow.truncated.toString())
                }
            }, second = {
                Panel {
                    Line("Packet timeline", packetCountText(flow.packets), Icons.AutoMirrored.Outlined.ViewList, { tool = FlowTool.PACKETS })
                    if (tcp) {
                        Line("Follow TCP stream", icon = Icons.Outlined.SwapVert, onClick = { tool = FlowTool.STREAM })
                        Line("TCP analysis", icon = Icons.Outlined.Timeline, onClick = { tool = FlowTool.ANALYSIS })
                    }
                }
                DisclosureGroup {
                    if (info.optBoolean("hasData")) {
                        Disclosure(if (row.dns) "DNS records" else "Protocol details") { TrafficInspection(capture) }
                        if (row.applicationProtocol == "HTTP") HttpInspector(row, capture)
                    }
                    Disclosure("Linked flows") { FileLinks(file, row, inspect) }
                    Disclosure("Network details") {
                        DetailField("Peer", row.ip)
                        NetworkOwner(row.ip, showUnknown = true)
                        if (row.dnsAnswers.isNotEmpty()) AddressLocations("Answer locations", row.dnsAnswers)
                        DetailField("Source", flow.source)
                        NetworkOwner(flow.source, showUnknown = true)
                    }
                    Disclosure("How to read this flow") {
                        Caption("Sent means source to peer. Luna uses the handshake, DNS or known service ports to identify the source. Midstream captures can reverse the direction.")
                        Caption("Totals include IP headers and retransmissions. A missing reply can fall outside the recording.")
                    }
                }
            })
        }
        when (tool) {
            FlowTool.PACKETS -> SheetFrame("Packet timeline", { tool = null }) { PacketTimeline(source, row.ip, tcp, limited) }
            FlowTool.STREAM -> TcpStreamSheet(source, row.ip, limited) { tool = null }
            FlowTool.ANALYSIS -> TcpAnalysisSheet(source, row.ip, limited) { tool = null }
            null -> Unit
        }
    }
}

@Composable
private fun FileLinks(file: OfflineCapture, row: HistoryEntry, inspect: (OfflineFlow) -> Unit) {
    val links by produceState<List<LinkedEvent>?>(null, file, row.id) {
        value = withContext(Dispatchers.Default) { file.links.related(row, file.entries) }
    }
    val rows = links
    when {
        rows == null -> DelayedProgress()
        rows.isEmpty() -> Caption("No linked flows in this file.")
        else -> CaptureList {
            items(rows, key = { it.row.id }) { link ->
                val linked = file.flows[link.row.id.toInt()]
                Caption(link.reason)
                OfflineFlowRow(linked) { inspect(linked) }
            }
        }
    }
}
