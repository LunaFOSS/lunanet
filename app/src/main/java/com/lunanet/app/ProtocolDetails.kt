package com.lunanet.app

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

// This derived view is transient. Don't include captured text in logs or exception messages.
internal class ProtocolDetails(val title: String) {
    val fields = mutableListOf<Pair<String, String>>()
    val notes = mutableListOf<String>()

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

private fun ByteBuffer.ascii() = buildString {
    while (hasRemaining()) {
        val c = u8().toChar()
        require(c in '!'..'~')
        append(c)
    }
    require(isNotEmpty())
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

private fun inspectTls(sent: ByteArray, received: ByteArray, inferred: String): ProtocolDetails {
    val client = readWire { readHello(sent, client = true) }
    val server = readWire { readHello(received, client = false) }
    if (client == null && server == null) return ProtocolDetails("Likely TLS").apply {
        notes += "No readable handshake"
    }
    return ProtocolDetails("TLS handshake").apply {
        val name = client?.name
        if (client?.ech == true) {
            field("Outer name (SNI)", name)
            field("Encrypted ClientHello", "Extension present")
        } else if (name != null) {
            field("Server name (SNI)", name)
            compareName(name, inferred)
        } else {
            notes += "No visible server name"
        }
        if (server != null) {
            field("Server version", server.versions ?: server.legacyVersion)
            field("Server protocol (ALPN)", server.protocols)
            field("Cipher suite", server.cipher)
        }
        if (client != null) {
            if (client.versions != null) field("Versions offered", client.versions)
            else field("Client version field", client.legacyVersion)
            field("Protocols offered (ALPN)", client.protocols)
        }
    }
}

private class Hello(val legacyVersion: String) {
    var name: String? = null
    var protocols: String? = null
    var versions: String? = null
    var cipher: String? = null
    var ech = false
}

private fun hexCode(value: Int) = "0x" + value.toString(16).padStart(4, '0')
private fun version(value: Int) = when (value) {
    0x0301 -> "TLS 1.0"
    0x0302 -> "TLS 1.1"
    0x0303 -> "TLS 1.2"
    0x0304 -> "TLS 1.3"
    else -> hexCode(value)
}

// Reassemble just the first handshake message, which can straddle TLS records.
// RFC 8446 §§4.1 and 5.1. A partial hello cannot establish a visible server name.
private fun handshake(bytes: ByteArray, client: Boolean): ByteBuffer {
    val stream = ByteBuffer.wrap(bytes)
    val message = ByteBuffer.allocate(bytes.size)
    var size = -1
    while (stream.hasRemaining()) {
        require(stream.u8() == 22 && stream.u16() in 0x0300..0x0303)
        val length = stream.u16()
        require(length in 1..16384)
        message.put(stream.takeBytes(minOf(length, stream.remaining())))
        if (size < 0 && message.position() >= 4) {
            val header = message.getInt(0)
            require((header ushr 24) == if (client) 1 else 2)
            size = (header and 0xffffff) + 4
            require(size <= bytes.size)
        }
        if (size in 4..message.position()) return message.apply { flip().limit(size).position(4) }
    }
    throw BufferUnderflowException()
}

private fun readHello(bytes: ByteArray, client: Boolean): Hello {
    val body = handshake(bytes, client)
    val legacy = body.u16()
    require(legacy in 0x0300..0x0303)
    val hello = Hello(version(legacy))
    body.takeBytes(32) // Random
    body.takeBytes(body.u8().also { require(it <= 32) })
    if (client) {
        body.takeBytes(body.u16().also { require(it >= 2 && it % 2 == 0) })
        body.takeBytes(body.u8().also { require(it > 0) })
    } else {
        val suite = body.u16()
        hello.cipher = when (suite) {
            0x1301 -> "TLS_AES_128_GCM_SHA256 (0x1301)"
            0x1302 -> "TLS_AES_256_GCM_SHA384 (0x1302)"
            0x1303 -> "TLS_CHACHA20_POLY1305_SHA256 (0x1303)"
            else -> hexCode(suite)
        }
        body.u8() // Compression
    }
    if (!body.hasRemaining()) return hello
    require(body.u16() == body.remaining())
    val seen = mutableSetOf<Int>()
    while (body.hasRemaining()) {
        val type = body.u16()
        require(seen.add(type))
        val data = body.takeBytes(body.u16())
        when (type) {
            0 -> if (client) { // RFC 6066 §3
                require(data.u16() == data.remaining() && data.u8() == 0)
                require(data.u16() == data.remaining() && data.remaining() in 1..253)
                hello.name = data.ascii()
            }
            16 -> { // RFC 7301 §3
                require(data.u16() == data.remaining() && data.hasRemaining())
                val protocols = mutableListOf<String>()
                while (data.hasRemaining()) {
                    val token = data.takeBytes(data.u8())
                    if (protocols.size < 12) protocols += readWire { token.ascii() }?.bounded() ?: "Binary"
                }
                hello.protocols = protocols.joinToString(", ").bounded()
            }
            43 -> {
                if (client) require(data.u8() == data.remaining() && data.hasRemaining())
                else require(data.remaining() == 2)
                val versions = mutableListOf<String>()
                while (data.hasRemaining()) versions += version(data.u16())
                hello.versions = versions.joinToString(", ").bounded()
            }
            0xfe0d -> hello.ech = true // RFC 9849. The outer value can also be GREASE.
        }
    }
    return hello
}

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
