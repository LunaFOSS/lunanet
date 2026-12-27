package com.lunanet.app

internal class PacketField(val layer: String, val name: String, val value: String, val range: IntRange)

private fun Int.hex() = "0x" + toString(16).padStart(4, '0')
private fun protocolName(id: Int) = when (id) {
    6 -> "TCP (6)"
    17 -> "UDP (17)"
    44 -> "Fragment (44)"
    else -> id.toString()
}

// Describe one selected packet only. A field covers all the bytes containing
// its bits. For a single byte under the cursor, prefer the most specific field.
internal fun PacketInfo.fields(): List<PacketField> = buildList {
    var layer = "IPv$version"
    fun field(at: Int, size: Int, name: String, value: Any = "$size bytes") {
        if (size > 0) add(PacketField(layer, name, value.toString(), at until at + size))
    }
    if (version == 4) {
        field(0, 1, "Version and header length", "IPv4 · $ipHeader bytes")
        field(1, 1, "Traffic class", "DSCP ${u8(1) shr 2} · ECN ${u8(1) and 3}")
        field(2, 2, "Total length", "$ipSize bytes")
        field(4, 2, "Identifier", id)
        val flags = listOfNotNull("DF".takeIf { u8(6) and 64 != 0 }, "MF".takeIf { more })
        field(6, 2, "Fragmentation", (flags + "Offset $fragmentOffset bytes").joinToString(" · "))
        field(8, 1, "Time to live", ttl)
        field(9, 1, "Protocol", protocolName(protocol))
        field(10, 2, "Header checksum", u16(10).hex())
        field(12, 4, "Source address", from.hostAddress.orEmpty())
        field(16, 4, "Destination address", to.hostAddress.orEmpty())
        if (ipHeader in 21..slice.size) field(20, ipHeader - 20, "Options")
    } else {
        field(0, 1, "Version", version)
        field(0, 2, "Traffic class", (u16(0) shr 4) and 255)
        field(1, 3, "Flow label", id)
        field(4, 2, "Payload length", "${ipSize - 40} bytes")
        field(6, 1, "Next header", protocolName(u8(6)))
        field(7, 1, "Hop limit", ttl)
        field(8, 16, "Source address", from.hostAddress.orEmpty())
        field(24, 16, "Destination address", to.hostAddress.orEmpty())
        for (header in extensions) {
            val at = header.offset
            layer = when (header.type) {
                0 -> "Hop-by-hop options"
                43 -> "Routing header"
                44 -> "Fragment"
                51 -> "Authentication header"
                else -> "Destination options"
            }
            field(at, 1, "Next header", protocolName(u8(at)))
            if (header.type == 44) {
                field(at + 1, 1, "Reserved", u8(at + 1))
                field(at + 2, 2, "Offset", "$fragmentOffset bytes" + if (more) " · More fragments" else " · Last fragment")
                field(at + 4, 4, "Identifier", u32(at + 4))
            } else {
                field(at + 1, 1, "Header length", "${header.size} bytes")
                field(at + 2, header.size - 2, "Header data")
            }
        }
    }
    val payload = dataStart
    if (payload == null) {
        val last = last().range.last + 1
        field(last, slice.size - last, if (fragmentOffset > 0) "Fragment data" else "Undecoded bytes")
        return@buildList
    }
    layer = if (tcp) "TCP" else "UDP"
    field(start, 2, "Source port", srcPort)
    field(start + 2, 2, "Destination port", dstPort)
    if (tcp) {
        field(start + 4, 4, "Sequence number", u32(start + 4))
        field(start + 8, 4, "Acknowledgment", ack?.toString() ?: "${u32(start + 8)} · ACK off")
        field(start + 12, 1, "Header length", "${payload - start} bytes")
        field(start + 13, 1, "Flags", flagNames(flags).ifEmpty { "None" })
        field(start + 14, 2, "Window", u16(start + 14))
        field(start + 16, 2, "Checksum", u16(start + 16).hex())
        field(start + 18, 2, "Urgent pointer", u16(start + 18))
        layer = "TCP options"
        var i = start + 20
        while (i < payload) {
            val kind = u8(i)
            if (kind == 0) {
                field(i, 1, "End of options")
                field(i + 1, payload - i - 1, "Padding")
                break
            }
            val size = if (kind == 1) 1 else if (i + 1 < payload) u8(i + 1) else 0
            if (kind != 1 && size !in 2..(payload - i)) {
                field(i, payload - i, "Invalid option length")
                break
            }
            when {
                kind == 1 -> field(i, size, "No operation", "NOP")
                kind == 2 && size == 4 -> field(i, size, "Maximum segment size", "${u16(i + 2)} bytes")
                kind == 3 && size == 3 -> field(i, size, "Window scale shift", u8(i + 2))
                kind == 4 && size == 2 -> field(i, size, "Selective ACK", "Permitted")
                kind == 5 && size >= 10 && size % 8 == 2 -> field(i, size, "Selective ACK blocks",
                    (i + 2 until i + size step 8).joinToString("\n") { "${u32(it)} – ${u32(it + 4)}" })
                kind == 8 && size == 10 -> field(i, size, "Timestamp", "${u32(i + 2)} · Echo ${u32(i + 6)}")
                else -> field(i, size, "Option $kind")
            }
            i += size
        }
    } else {
        field(start + 4, 2, "Length", "${u16(start + 4)} bytes")
        field(start + 6, 2, "Checksum", u16(start + 6).hex())
    }
    layer = "Data"
    field(payload, dataEnd - payload, if (more) "Fragment payload" else "Payload")
    field(dataEnd, slice.size - dataEnd, "Trailing bytes")
    if (!more && ipSize == slice.size && (srcPort == 53 || dstPort == 53)) addAll(dnsFields(payload))
}

private fun PacketInfo.dnsFields(payload: Int): List<PacketField> = buildList {
    val start = if (tcp) payload + 2 else payload
    if (dataEnd - start < 12) return@buildList
    // Only complete DNS messages can be decoded inside a single TCP segment.
    if (tcp && u16(payload) != dataEnd - start) return@buildList
    fun field(at: Int, end: Int, name: String, value: Any) {
        add(PacketField("DNS", name, value.toString(), start + at until start + end))
    }
    val message = bytes(start, dataEnd)
    if (tcp) field(-2, 0, "Message length", "${dataEnd - start} bytes")
    field(0, 2, "Transaction ID", message.u16().hex())
    val flags = message.u16()
    field(2, 4, "Flags", (if (flags and 0x8000 != 0) "Reply" else "Query") + " · ${flags.hex()}")
    val questions = message.u16()
    field(4, 6, "Questions", questions)
    val sections = listOf("Answer" to message.u16(), "Authority" to message.u16(), "Additional" to message.u16())
    for ((i, section) in sections.withIndex()) field(6 + i * 2, 8 + i * 2, "${section.first} records", section.second)
    readWire {
        require(questions <= 1)
        if (questions == 1) {
            val name = message.dnsName()
            val at = message.position()
            field(12, at, "Question name", name)
            field(at, at + 2, "Question type", dnsRecordType(message.u16()))
            field(at + 2, at + 4, "Question class", message.u16())
        }
        // Name pointers decode against the DNS message. The highlighted range
        // covers the pointer itself, never the unrelated bytes it points into.
        var remaining = 32
        for ((section, count) in sections) repeat(count) { index ->
            if (--remaining < 0) {
                if (message.hasRemaining()) field(message.position(), message.limit(), "Remaining records", "First 32 decoded")
                return@readWire
            }
            val at = message.position()
            val name = message.dnsName()
            val kind = message.u16()
            val classCode = message.u16()
            val ttl = message.int.toLong() and 0xffffffffL
            val data = message.takeBytes(message.u16())
            val headerEnd = data.position()
            val label = "$section ${index + 1} · ${dnsRecordType(kind)}"
            field(at, headerEnd, label, if (kind == 41) "UDP limit $classCode bytes" else "$name · TTL $ttl s")
            if (data.hasRemaining()) {
                val value = if (classCode == 1) readWire { data.recordValue(kind) } else null
                field(headerEnd, message.position(), "$label data", value ?: "${message.position() - headerEnd} bytes")
            }
        }
    }
}

internal fun List<PacketField>.fieldAt(selection: IntRange?): PacketField? {
    if (selection == null) return null
    return asSequence().filter { selection.first >= it.range.first && selection.last <= it.range.last }
        .minByOrNull { it.range.byteCount }
}
