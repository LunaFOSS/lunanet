package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.retain.retainManagedRetainedValuesStore
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PacketDetails(entry: HistoryEntry, info: Doc, history: ActivityRecords) {
    val sent = info.optLong("packetsSent")
    val received = info.optLong("packetsReceived")
    val saved = info.optLong("packetsCaptured")
    val limited = info.optBoolean("packetsTruncated")
    val incomplete = info.optBoolean("captureFailed") || limited && info.optInt("limitKiB") == UNLIMITED_CAPTURE
    var open by rememberMenuState(false)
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
    if (open && entry.hasPackets) PacketSheet(entry, rememberPacketRead(entry, history)) { open = false }
}

@Composable
internal fun rememberPacketRead(entry: HistoryEntry, history: ActivityRecords): DetailRead<CaptureParts> {
    val scope = rememberCoroutineScope()
    return remember(history, entry.id, entry.time) { DetailRead(scope) { history.captureParts(entry) } }
}

@Composable
internal fun PacketSheet(entry: HistoryEntry, read: DetailRead<CaptureParts>, close: () -> Unit) {
    SheetFrame("Packet timeline", close) {
        read.Display { source ->
            PacketTimeline(source, entry.ip, entry.protocol == "tcp", entry.limitedPackets, entry)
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
internal fun ColumnScope.PacketTimeline(
    source: CaptureParts, ip: String, tcp: Boolean = false, limited: Boolean = false, httpEntry: HistoryEntry? = null,
) {
    val count = source.count("pcap")
    var page by retain { mutableStateOf(PacketPage()) }
    var analyzing by rememberMenuState(false)
    var following by rememberMenuState(false)
    if (analyzing) TcpAnalysisSheet(source, ip, limited, httpEntry) { analyzing = false }
    if (following) TcpStreamSheet(source, ip, limited, httpEntry = httpEntry) { following = false }
    val current = page
    key(current) {
        val list = retainManagedRetainedValuesStore()
        val trace by produceState<Pair<ByteArray, List<PacketSlice>>?>(null, source) {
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
                Column(Modifier.padding(horizontal = 18.dp, vertical = 4.dp)) {
                    Caption("$saved · Time since first packet")
                    if (tcp) FlowRow {
                        TextButton(onClick = { following = true }) { Text("Follow TCP stream") }
                        TextButton(onClick = { analyzing = true }) { Text("TCP analysis") }
                    }
                }
                list.Visit { PacketList(data.first, packets, ip, first, before, source.takeIf { tcp }, limited, httpEntry) }
            }
        }
    }
}

@Composable
private fun ColumnScope.PacketList(
    data: ByteArray, packets: List<PacketSlice>, ip: String, first: Long, before: Long,
    source: CaptureParts?, limited: Boolean, httpEntry: HistoryEntry?,
) {
    var selected by rememberMenuState<Int?>(null)
    val peerPort = LocalFileFlow.current?.entry?.destPort
    SheetList {
        itemsIndexed(packets) { i, slice ->
            val packet = remember(slice) { PacketInfo(data, slice, ip, peerPort) }
            val received = remember(packet) { packet.received }
            Line("#${before + i + 1}   ${packet.summary}",
                "${packetOffset(slice.micros, first)}  ·  ${slice.size} bytes", onClick = { selected = i },
                leading = {
                    Icon(if (received) Icons.Outlined.ArrowDownward else Icons.Outlined.ArrowUpward,
                        if (received) "Received" else "Sent", Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                })
            HorizontalDivider()
        }
    }
    selected?.takeIf { it in packets.indices }?.let { index ->
        val slice = packets[index]
        val p = remember(index) { PacketInfo(data, slice, ip, peerPort) }
        val number = before + index + 1
        Sheet("Packet $number", { selected = null }) {
            CapturedPacket(p, first, number, source, ip, limited, httpEntry)
        }
    }
}

@Composable
internal fun CapturedPacket(
    p: PacketInfo, first: Long, number: Long, source: CaptureParts?, ip: String, limited: Boolean, httpEntry: HistoryEntry?,
) {
    if (source == null || !p.tcp || p.more || p.flags and 4 != 0 || (p.dataBytes ?: 0) == 0) {
        PacketContent(p, first)
        return
    }
    var following by rememberMenuState(false)
    PacketContent(p, first) { following = true }
    if (following) TcpStreamSheet(source, ip, limited, packet = number, httpEntry = httpEntry) { following = false }
}

@Composable
internal fun PacketContent(p: PacketInfo, first: Long, initialRange: IntRange? = null, follow: (() -> Unit)? = null) {
    val slice = p.slice
    PageColumns(first = {
        Panel {
            DetailField("Direction", p.direction)
            val timed = packetTimeKnown(slice.micros)
            DetailField("Time", if (timed) timestamp(slice.micros / 1000) else "Unavailable")
            if (timed && packetTimeKnown(first)) DetailField("Offset", "${slice.micros - first} µs")
            if (p.ipSize > slice.size) DetailField("IP length", "${p.ipSize} bytes · Truncated")
            DetailField("Source", joinFields(p.from.hostAddress.orEmpty(), if (p.srcPort > 0) "Port ${p.srcPort}" else ""))
            DetailField("Destination", joinFields(p.to.hostAddress.orEmpty(), if (p.dstPort > 0) "Port ${p.dstPort}" else ""))
            DetailField("Length", "${slice.size} bytes")
            p.dataBytes?.let { DetailField("Payload", "$it bytes") }
            if (follow != null) TextButton(onClick = follow) { Text("Show in TCP stream") }
            DetailField(if (p.version == 6) "Hop limit" else "Time to live", p.ttl.toString())
            DetailField(if (p.version == 6) "Flow label" else "IP identifier", p.id.toString())
            if (p.sequence != null) {
                DetailField("TCP flags", p.summary)
                DetailField("Sequence", p.sequence.toString())
                p.ack?.let { DetailField("Acknowledgment", it.toString()) }
                DetailField("Window", p.window.toString())
            }
        }
    }, second = {
        Section("Packet bytes")
        val viewer = retainManagedRetainedValuesStore()
        val decoded by produceState<Pair<ByteArray, List<PacketField>>?>(null, p) {
            value = withContext(Dispatchers.Default) {
                val bytes = ByteArray(slice.size).also { p.bytes(0, slice.size).get(it) }
                bytes to p.fields()
            }
        }
        decoded?.let { (bytes, fields) -> viewer.Visit { HexBytes(bytes, fields = fields, initialRange = initialRange) } }
            ?: LinearProgressIndicator(Modifier.fillMaxWidth())
    })
}
