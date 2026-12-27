package com.lunanet.app

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

// This derived view is transient. Don't include captured text in logs or exception messages.
internal class ProtocolDetails(val title: String) {
    val fields = mutableListOf<Pair<String, String>>()
    val notes = mutableListOf<String>()
    val sections = mutableListOf<ProtocolSection>()

    fun field(label: String, value: String?) {
        if (!value.isNullOrBlank()) fields += label to value
    }

    fun compareName(host: String, inferred: String) {
        if (inferred.isBlank()) return
        notes += if (host.removeSuffix(".").equals(inferred.removeSuffix("."), true))
            "Name matches DNS"
        else "DNS returned a different name"
    }
}

internal class ProtocolSection(val title: String, val summary: String, val fields: List<Pair<String, String>>)

// Network byte order. Keep offsets in the original message for DNS name pointers.
// Check the limit first so no allocation is ever based on an unverified wire length.
internal fun ByteBuffer.u8() = get().toInt() and 255
internal fun ByteBuffer.u16() = short.toInt() and 65535
internal fun ByteBuffer.takeBytes(size: Int): ByteBuffer {
    require(size in 0..remaining())
    val part = duplicate().apply { limit(position() + size) }
    position(part.limit())
    return part
}

internal inline fun <T> readWire(block: () -> T): T? = try {
    block()
} catch (_: BufferUnderflowException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

internal fun inspectTraffic(
    dns: Boolean, protocol: String, inferred: String, sent: ByteArray, received: ByteArray,
): ProtocolDetails {
    if (dns) return inspectDnsRecords(received)
    if (protocol.equals("tcp", true)) {
        if (sent.isTlsRecord() || received.isTlsRecord()) return inspectTls(sent, received, inferred)
        val request = previewBytes(sent, protocol)
        val response = previewBytes(received, protocol)
        if (request.startLine != null || response.startLine != null) return inspectHttp(request, response, inferred)
    } else if (protocol.equals("udp", true)) {
        readWire { inspectQuic(sent) }?.let { return it }
    }
    return ProtocolDetails("Unrecognized protocol")
}

private fun inspectHttp(request: BytePreview, response: BytePreview, inferred: String) =
    ProtocolDetails("HTTP · First messages").apply {
        fun headers(message: BytePreview, key: String) = message.headers.orEmpty().lineSequence()
            .filter { it.substringBefore(':').equals(key, ignoreCase = true) && ':' in it }
            .map { it.substringAfter(':').trim() }.take(2).toList()
        fun header(message: BytePreview, key: String) = headers(message, key).singleOrNull()?.bounded()
        if (request.startLine != null && !request.startLine.startsWith("HTTP/")) {
            val hosts = headers(request, "Host")
            val host = hosts.singleOrNull()
            if (hosts.size > 1) notes += "Request has more than one Host header"
            if (host != null && host.length <= 260) {
                field("HTTP Host", host)
                val name = host.substringBefore(':')
                if (name.isNotBlank() && !host.startsWith('[') && name.all { it.isLetterOrDigit() || it in ".-_" })
                    compareName(name, inferred)
            }
            field("Request", request.startLine.bounded())
            field("User agent", header(request, "User-Agent"))
            field("Referrer", header(request, "Referer"))
            field("Request type", header(request, "Content-Type"))
        }
        if (response.startLine?.startsWith("HTTP/") == true) {
            field("Response", response.startLine.bounded())
            field("Server", header(response, "Server"))
            field("Response type", header(response, "Content-Type"))
            field("Encoding", header(response, "Content-Encoding"))
            field("Location", header(response, "Location"))
            field("Cache policy", header(response, "Cache-Control"))
        }
    }

private fun String.bounded() = if (length <= 280) this else take(280) + "…"

internal fun ByteArray.isTlsRecord() = size >= 5 && this[0].toInt() in 20..23 &&
    this[1].toInt() == 3 && this[2].toInt() in 0..3 &&
    ((this[3].toInt() shl 8) + (this[4].toInt() and 255)) in 1..18432

// RFC 9000 §17.2 and RFC 9369. Read only the visible long header.
private fun inspectQuic(sent: ByteArray): ProtocolDetails {
    val packet = ByteBuffer.wrap(sent)
    require(packet.u8() and 0xc0 == 0xc0)
    val version = when (packet.int) {
        1 -> "QUIC v1"
        0x6b3343cf -> "QUIC v2"
        else -> throw IllegalArgumentException()
    }
    fun id(): String {
        val size = packet.u8()
        require(size <= 20)
        return buildString {
            repeat(size) { append(packet.u8().toString(16).padStart(2, '0')) }
        }
    }
    return ProtocolDetails("$version header").apply {
        field("Destination ID", id())
        field("Source ID", id())
        require(packet.hasRemaining())
    }
}
