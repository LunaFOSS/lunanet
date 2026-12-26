package com.lunanet.app

import java.net.InetAddress
import java.nio.ByteBuffer

// The engine stores DNS wire messages without TCP length prefixes. Work only
// from the captured response and never resolve a name while presenting it.
internal fun inspectDnsRecords(received: ByteArray): ProtocolDetails {
    if (received.isEmpty()) return ProtocolDetails("No DNS reply captured")
    val report = ProtocolDetails("")
    val packet = ByteBuffer.wrap(received)
    val complete = readWire {
        packet.u16()
        val flags = packet.u16()
        require(flags and 0x8000 != 0)
        val questions = packet.u16()
        val sections = listOf("Answer", "Authority", "Additional").map { it to packet.u16() }
        require(questions <= 1)
        repeat(questions) {
            packet.dnsName()
            packet.takeBytes(4)
        }
        if (flags and 0x0200 != 0) report.notes += "Truncated reply (TC)"
        for ((section, count) in sections) {
            repeat(count) {
                if (report.fields.size == 32) {
                    report.notes += "First 32 of ${sections.sumOf { it.second }} records"
                    return report
                }
                val name = packet.dnsName()
                val type = packet.u16()
                val classCode = packet.u16()
                val ttl = packet.u32()
                val data = packet.takeBytes(packet.u16())
                if (type == 41) {
                    // EDNS uses CLASS for payload size and TTL for extended flags.
                    report.field("EDNS", "UDP limit $classCode bytes" + if (ttl and 0x8000L != 0L) "\nDNSSEC OK" else "")
                } else {
                    val value = if (classCode == 1) readWire { data.recordValue(type) } else null
                    val kind = when (type) {
                        1 -> "A"
                        2 -> "NS"
                        5 -> "CNAME"
                        6 -> "SOA"
                        12 -> "PTR"
                        15 -> "MX"
                        16 -> "TXT"
                        28 -> "AAAA"
                        33 -> "SRV"
                        64 -> "SVCB"
                        65 -> "HTTPS"
                        257 -> "CAA"
                        else -> "Type $type"
                    }
                    report.field("$section · $kind", "$name\n${value ?: "See raw bytes"}\nTTL $ttl s")
                }
            }
        }
        true
    }
    if (complete == null) report.notes += "Reply incomplete or unreadable"
    else if (report.fields.isEmpty()) report.notes += "No records in reply"
    return report
}

private fun ByteBuffer.u32() = int.toLong() and 0xffffffffL

// RFC 1035 §4.1.4. Follow only earlier offsets within the original packet.
// Bound both the expanded name and the number of compression pointers.
private fun ByteBuffer.dnsName(compressed: Boolean = true): String {
    val labels = mutableListOf<String>()
    var cursor = this
    var length = 1
    var jumps = 0
    while (true) {
        val offset = cursor.position()
        val n = cursor.u8()
        when {
            n == 0 -> return labels.joinToString(".").ifEmpty { "." }
            n <= 63 -> {
                length += n + 1
                require(length <= 255)
                labels += cursor.takeBytes(n).displayText(label = true)
            }
            else -> {
                require(compressed && n >= 192 && ++jumps <= 16)
                val target = ((n and 63) shl 8) or cursor.u8()
                require(target in 12 until offset)
                cursor = duplicate().apply { position(target).limit(offset) }
            }
        }
    }
}

private fun ByteBuffer.displayText(label: Boolean = false): String = buildString {
    while (hasRemaining()) {
        val n = u8()
        val c = n.toChar()
        if (c in ' '..'~' && c != '\\' && !(label && c in ". ")) append(c)
        else append("\\").append(n.toString().padStart(3, '0'))
    }
}

private fun ByteBuffer.ip(length: Int): String {
    require(remaining() == length)
    val address = ByteArray(length)
    get(address)
    return requireNotNull(InetAddress.getByAddress(address).hostAddress)
}

private fun ByteBuffer.recordValue(type: Int): String? {
    val value = when (type) {
        1 -> ip(4)
        28 -> ip(16)
        2, 5, 12 -> dnsName()
        6 -> "Server ${dnsName()}\nContact ${dnsName()}\nSerial ${u32()}\nRefresh ${u32()} s\nRetry ${u32()} s\nExpire ${u32()} s\nMinimum ${u32()} s"
        15 -> "Priority ${u16()} · ${dnsName()}"
        16 -> buildString {
            while (hasRemaining()) {
                append(takeBytes(u8()).displayText())
                if (length > 512) return take(512).toString() + "…"
            }
        }
        33 -> {
            val priority = u16()
            val weight = u16()
            val port = u16()
            "${dnsName()} · Port $port\nPriority $priority · Weight $weight"
        }
        64, 65 -> serviceBinding()
        257 -> {
            val flags = u8()
            "Flags $flags · ${takeBytes(u8()).displayText()} ${displayText().take(512)}"
        }
        else -> return null
    }
    require(!hasRemaining())
    return value
}

// RFC 9460. A service binding includes an uncompressed target and ordered
// parameter keys. Address hints in these records are distinct from A/AAAA.
private fun ByteBuffer.serviceBinding(): String {
    val priority = u16()
    val target = dnsName(compressed = false)
    val items = mutableListOf("Priority $priority · $target")
    var last = -1
    while (hasRemaining()) {
        val key = u16()
        require(key > last)
        last = key
        val data = takeBytes(u16())
        if (items.size >= 12) return items.joinToString("\n") + "\n…"
        items += when (key) {
            1 -> {
                val protocols = mutableListOf<String>()
                while (data.hasRemaining() && protocols.size < 12) protocols += data.takeBytes(data.u8()).displayText()
                "ALPN " + protocols.joinToString(", ").take(256)
            }
            2 -> "No default ALPN"
            3 -> "Port ${data.u16()}"
            4, 6 -> {
                val size = if (key == 4) 4 else 16
                require(data.remaining() % size == 0)
                val hints = List(minOf(8, data.remaining() / size)) { data.takeBytes(size).ip(size) }
                "Address hints " + hints.joinToString(", ") + if (data.hasRemaining()) "…" else ""
            }
            5 -> "ECH configuration · ${data.remaining()} bytes"
            else -> "Key $key · ${data.remaining()} bytes"
        }
    }
    return items.joinToString("\n")
}
