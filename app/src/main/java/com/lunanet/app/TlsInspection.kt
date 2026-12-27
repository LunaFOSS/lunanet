package com.lunanet.app

import java.nio.ByteBuffer
import java.security.MessageDigest

private const val MAX_SUITES = 128
private const val MAX_EXTENSIONS = 64
private val retryRandom = MessageDigest.getInstance("SHA-256").digest("HelloRetryRequest".encodeToByteArray())

internal class TlsClientName(val name: String, val outer: Boolean)

internal fun tlsClientName(prefix: ByteBuffer): TlsClientName? {
    val client = prefix.handshakes().hello(client = true) ?: return null
    return TlsClientName(client.name.orEmpty(), client.ech)
}

internal fun inspectTls(sent: ByteArray, received: ByteArray, inferred: String): ProtocolDetails {
    fun prefix(bytes: ByteArray) = ByteBuffer.wrap(bytes, 0, minOf(bytes.size, MAX_INLINE_CAPTURE_KIB * 1024))
    val outgoing = prefix(sent).handshakes()
    val incoming = prefix(received)
    val replies = incoming.handshakes()
    val client = outgoing.hello(client = true)
    val first = replies.hello(client = false)
    if (client == null && first == null) return ProtocolDetails("Likely TLS").apply {
        notes += "No readable handshake. The captured bytes may be incomplete or encrypted."
    }
    val retry = first?.takeIf { it.retry }
    val server = if (retry == null) first else {
        val next = if (replies.hasRemaining()) replies else incoming.afterRetry()
        next?.hello(client = false)?.takeUnless { it.retry }
    }
    return ProtocolDetails("TLS handshake").apply {
        val name = client?.name
        if (client?.ech == true) {
            field("Outer name (SNI)", name)
            field("Encrypted ClientHello", "Extension present")
            notes += "ECH can be a placeholder. The outer name may differ from the destination."
        } else if (name != null) {
            field("Server name (SNI)", name)
            compareName(name, inferred)
        } else {
            notes += if (client == null) "No complete, readable ClientHello" else "No visible server name"
        }
        if (retry != null) {
            notes += "Server requested another ClientHello."
            if (client != null) notes += "Offers shown are from the first ClientHello."
        }
        if (server != null) {
            field("Server version", tlsVersion(server.version))
            field("Cipher suite", server.cipher)
            if (server.version == 0x0304) {
                notes += "TLS 1.3 encrypts certificates and the server’s ALPN choice."
            } else {
                field("Server protocol (ALPN)", server.protocols)
            }
        } else notes += "No complete, readable ServerHello"
        if (client != null) {
            if (client.versions != null) field("Versions offered", client.versions)
            else field("Client version field", tlsVersion(client.version))
            field("Protocols offered (ALPN)", client.protocols)
            client.suites?.let { sections += it }
            client.extensions?.let { sections += it }
        }
        retry?.extensions?.let { sections += it }
        server?.extensions?.let { sections += it }
        if (retry == null && (server == null || server.version <= 0x0303)) {
            if (server != null) readCertificates(replies, "Server")
            if (client != null) readCertificates(outgoing, "Client")
        }
    }
}

// TLS 1.3 permits a dummy ChangeCipherSpec between HelloRetryRequest and
// ServerHello. Never cross that record boundary for certificates.
private fun ByteBuffer.afterRetry(): ByteBuffer? {
    if (remaining() >= 6 && get(position()).toInt() == 20) {
        u8()
        if (u16() != 0x0303 || u16() != 1 || u8() != 1) return null
    }
    return handshakes()
}

// A handshake header can span records and a single record can carry several
// messages. Copy only the contiguous plaintext prefix, including a partial tail.
private fun ByteBuffer.handshakes(): ByteBuffer {
    val messages = ByteBuffer.allocate(remaining())
    while (remaining() >= 5 && get(position()).toInt() == 22) {
        u8()
        if (u16() !in 0x0300..0x0303) break
        val length = u16()
        if (length !in 1..16384) break
        messages.put(takeBytes(minOf(length, remaining())))
    }
    return messages.apply { flip() }
}

internal fun ByteBuffer.u24() = (u8() shl 16) or u16()

private class Hello(var version: Int, val retry: Boolean) {
    var name: String? = null
    var protocols: String? = null
    var versions: String? = null
    var cipher: String? = null
    var suites: ProtocolSection? = null
    var extensions: ProtocolSection? = null
    var ech = false
}

// Read the entire hello before using its name. A missing suffix could contain
// an ECH extension or a duplicate extension that makes the message invalid.
private fun ByteBuffer.hello(client: Boolean): Hello? = readWire {
    require(u8() == if (client) 1 else 2)
    val body = takeBytes(u24())
    val legacy = body.u16()
    require(legacy in 0x0300..0x0303)
    val random = body.takeBytes(32)
    val hello = Hello(legacy, !client && random == ByteBuffer.wrap(retryRandom))
    body.takeBytes(body.u8().also { require(it <= 32) })
    if (client) {
        val length = body.u16()
        require(length >= 2 && length % 2 == 0)
        val data = body.takeBytes(length)
        val suites = List(minOf(MAX_SUITES, length / 2)) { cipherName(data.u16()) }
        hello.suites = listSection("Cipher suites offered", "Client order", suites, length / 2)
        body.takeBytes(body.u8().also { require(it > 0) })
    } else {
        hello.cipher = cipherName(body.u16())
        body.u8() // Compression
    }
    if (body.hasRemaining()) hello.readExtensions(body, client)
    hello
}

private fun Hello.readExtensions(body: ByteBuffer, client: Boolean) {
    require(body.u16() == body.remaining())
    val seen = mutableSetOf<Int>()
    val items = mutableListOf<String>()
    while (body.hasRemaining()) {
        val type = body.u16()
        require(seen.add(type))
        val data = body.takeBytes(body.u16())
        if (items.size < MAX_EXTENSIONS) items += "${extensionName(type)} · ${data.remaining()} B"
        when (type) {
            0 -> if (client) {
                require(data.u16() == data.remaining() && data.u8() == 0)
                require(data.u16() == data.remaining() && data.remaining() in 1..253)
                name = data.ascii()
            }
            16 -> {
                require(data.u16() == data.remaining() && data.hasRemaining())
                val values = mutableListOf<String>()
                while (data.hasRemaining()) {
                    val token = data.takeBytes(data.u8().also { require(it > 0) })
                    if (values.size < 16) values += readWire { token.ascii() } ?: "Binary"
                    else if (values.size == 16) values += "…"
                    require(client || !data.hasRemaining())
                }
                protocols = values.joinToString(", ")
            }
            43 -> if (client) {
                require(data.u8() == data.remaining() && data.hasRemaining())
                val values = mutableListOf<String>()
                while (data.hasRemaining()) values += tlsVersion(data.u16())
                versions = values.joinToString(", ")
            } else {
                require(data.remaining() == 2)
                version = data.u16()
            }
            0xfe0d -> ech = true
        }
    }
    val title = when {
        client -> "Client extensions"
        retry -> "HelloRetryRequest extensions"
        else -> "Server extensions"
    }
    if (items.isNotEmpty()) extensions = listSection(title, "Type and data length", items, seen.size)
}

private fun listSection(title: String, label: String, items: List<String>, total: Int): ProtocolSection {
    val count = if (items.size < total) "First ${items.size} of $total" else total.toString()
    return ProtocolSection(title, count, listOf("$label · $count" to items.joinToString("\n")))
}

private fun ByteBuffer.ascii() = buildString {
    while (hasRemaining()) {
        val c = u8().toChar()
        require(c in '!'..'~')
        append(c)
    }
}
