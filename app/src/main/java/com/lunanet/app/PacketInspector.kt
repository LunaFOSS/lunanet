package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PacketDetails(entry: HistoryEntry, info: Doc, history: History) {
    val sent = info.optLong("packetsSent")
    val received = info.optLong("packetsReceived")
    val saved = info.optLong("packetsCaptured")
    val limited = info.optBoolean("packetsTruncated")
    val incomplete = info.optBoolean("captureFailed") || limited && info.optInt("limitKiB") == UNLIMITED_CAPTURE
    var open by remember { mutableStateOf(false) }
    Disclosure("Packets", "$sent sent  ·  $received received") {
        Panel {
            DetailField("Sent", "$sent  ·  ${trafficBytes(info.optLong("packetBytesSent"))}")
            DetailField("Received", "$received  ·  ${trafficBytes(info.optLong("packetBytesReceived"))}")
            DetailField("Sent flags", flagNames(info.optInt("tcpFlagsSent")))
            DetailField("Reply flags", flagNames(info.optInt("tcpFlagsReceived")))
            if (info.has("firstPacketMs")) DetailField("First packet", timestamp(info.optLong("firstPacketMs")))
            if (info.has("lastPacketMs")) DetailField("Last packet", timestamp(info.optLong("lastPacketMs")))
            val summary = when {
                incomplete -> "$saved saved · Capture incomplete"
                limited -> "$saved of ${sent + received} saved · Capture limit reached"
                else -> "$saved saved"
            }
            if (entry.captureRemoved) {
                if (saved > 0) DetailField("Originally captured", "$saved of ${sent + received}")
            } else if (entry.hasPackets) {
                Line("Inspect packets", summary, Icons.AutoMirrored.Outlined.ManageSearch, { open = true })
            } else if (limited || incomplete) DetailField("Saved", summary)
        }
    }
    if (open && entry.hasPackets) SheetFrame("Packet timeline", { open = false }) {
        var loading by remember { mutableStateOf(true) }
        val source by produceState<CaptureParts?>(null) {
            value = history.captureParts(entry)
            loading = false
        }
        val capture = source
        when {
            loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
            capture == null -> Box(Modifier.padding(horizontal = 18.dp)) { Caption("Saved packets unavailable") }
            else -> PacketTimeline(capture, entry.ip)
        }
    }
}

// Chunk boundaries depend on the packet sizes. Count forward from the start
// or backward from a known end without reading intervening pages.
private class PacketPage(
    val index: Int = 0,
    val firstMicros: Long = 0,
    val start: Long = 0,
    val end: Long? = null,
)

@Composable
internal fun ColumnScope.PacketTimeline(source: CaptureParts, ip: String) {
    val count = source.count("pcap")
    var page by remember(source) { mutableStateOf(PacketPage()) }
    val current = page
    key(source, current) {
        val trace by produceState<Pair<ByteArray, List<PacketSlice>>?>(null) {
            value = withContext(Dispatchers.Default) {
                val bytes = source.read("pcap", current.index) ?: ByteArray(0)
                bytes to parsePackets(bytes)
            }
        }
        val data = trace
        when {
            data == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            data.second.isEmpty() -> Column(Modifier.padding(horizontal = 18.dp)) {
                Caption("Saved packets unavailable")
                if (current.index > 0) TextButton(onClick = { page = PacketPage() }) { Text("First page") }
            }
            else -> {
                val packets = data.second
                val first = if (current.index == 0) packets.first().micros else current.firstMicros
                val before = current.end?.minus(packets.size) ?: current.start
                if (count > 1) Box(Modifier.padding(horizontal = 18.dp)) {
                    CapturePager(current.index, count, showEnds = source.packetCount > 0) { next ->
                        page = when {
                            next == 0 -> PacketPage()
                            next < current.index -> PacketPage(next, first, end = before)
                            next == current.index + 1 -> PacketPage(next, first, start = before + packets.size)
                            else -> PacketPage(next, first, end = source.packetCount)
                        }
                    }
                }
                val saved = when {
                    count == 1 -> "${packets.size} saved"
                    source.packetCount > 0 -> "${source.packetCount} saved"
                    else -> "${packets.size} on this page"
                }
                Box(Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                    Caption("$saved · Time since first packet")
                }
                PacketList(data.first, packets, ip, first, before)
            }
        }
    }
}

@Composable
private fun ColumnScope.PacketList(
    data: ByteArray, packets: List<PacketSlice>, ip: String, first: Long, before: Long,
) {
    var selected by remember { mutableStateOf<Int?>(null) }
    SheetList {
        itemsIndexed(packets) { i, slice ->
            val packet = remember(slice) { PacketInfo(data, slice, ip) }
            Line("#${before + i + 1}   ${packet.summary}",
                "${(slice.micros - first) / 1000.0} ms  ·  ${slice.size} bytes", onClick = { selected = i },
                leading = {
                    Icon(if (packet.received) Icons.Outlined.ArrowDownward else Icons.Outlined.ArrowUpward,
                        packet.direction, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                })
            HorizontalDivider()
        }
    }
    selected?.let { index ->
        val slice = packets[index]
        val p = remember(index) { PacketInfo(data, slice, ip) }
        Sheet("Packet ${before + index + 1}", { selected = null }) {
            Panel {
                DetailField("Direction", p.direction)
                DetailField("Time", timestamp(slice.micros / 1000))
                DetailField("Offset", "${slice.micros - first} µs")
                DetailField("Source", joinFields(p.from.hostAddress.orEmpty(), if (p.srcPort > 0) "Port ${p.srcPort}" else ""))
                DetailField("Destination", joinFields(p.to.hostAddress.orEmpty(), if (p.dstPort > 0) "Port ${p.dstPort}" else ""))
                DetailField("Length", "${slice.size} bytes")
                p.dataBytes?.let { DetailField("Payload", "$it bytes") }
                DetailField(if (p.version == 6) "Hop limit" else "Time to live", p.ttl.toString())
                DetailField(if (p.version == 6) "Flow label" else "IP identifier", p.id.toString())
                if (p.sequence != null) {
                    DetailField("TCP flags", p.summary)
                    DetailField("Sequence", p.sequence.toString())
                    p.ack?.let { DetailField("Acknowledgment", it.toString()) }
                    DetailField("Window", p.window.toString())
                }
            }
            Section("Packet bytes")
            val bytes = remember(index) { data.copyOfRange(slice.offset, slice.offset + slice.size) }
            HexBytes(bytes)
        }
    }
}
