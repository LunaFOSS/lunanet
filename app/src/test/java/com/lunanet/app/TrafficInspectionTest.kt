package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

internal abstract class InspectionSamples {
    protected fun octets(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }
    protected fun word(value: Int) = octets(value shr 8, value)
    protected fun vector(data: ByteArray) = word(data.size) + data
    protected fun ext(type: Int, data: ByteArray) = word(type) + vector(data)
    protected fun record(data: ByteArray) = octets(22, 3, 3) + vector(data)
    protected fun hello(client: Boolean, extensions: ByteArray): ByteArray {
        val setup = if (client) octets(0, 2, 0x13, 1, 1, 0) else octets(0x13, 1, 0)
        val body = octets(3, 3) + ByteArray(32) + octets(0) + setup + vector(extensions)
        return octets(if (client) 1 else 2, 0) + vector(body)
    }
    protected val sni = ext(0, vector(octets(0) + vector("cdn.example".encodeToByteArray())))
    protected val client = hello(true, sni + ext(43, octets(4, 3, 4, 3, 3)) +
        ext(16, vector(octets(2, 104, 50, 8) + "http/1.1".encodeToByteArray())))
    protected val server = hello(false, ext(43, octets(3, 4)))
    protected val question = octets(3) + "cdn".encodeToByteArray() + octets(7) + "example".encodeToByteArray() +
        octets(0, 0, 1, 0, 1)
    protected fun response(answers: Int, authority: Int = 0, extra: Int = 0) =
        octets(0, 1, 0x81, 0x80, 0, 1) + word(answers) + word(authority) + word(extra) + question
    protected fun answer(type: Int, data: ByteArray) =
        octets(0xc0, 12) + word(type) + octets(0, 1, 0, 0, 0, 127) + vector(data)
}

internal class TrafficInspectionTest : InspectionSamples() {
    private fun tcp(sent: ByteArray, reply: ByteArray = byteArrayOf(), name: String = "cdn.example") =
        inspectTraffic(false, "tcp", name, sent, reply)

    @Test fun tlsUsesVisibleNameAndSeparatesClientOffersFromServerChoices() {
        val report = tcp(record(client), record(server), "CDN.EXAMPLE.")
        val values = report.fields.toMap()
        assertEquals("cdn.example", values["Server name (SNI)"])
        assertTrue(report.notes.first().contains("matches"))
        assertEquals("TLS 1.3, TLS 1.2", values["Versions offered"])
        assertEquals("TLS 1.3", values["Server version"])
        assertEquals("h2, http/1.1", values["Protocols offered (ALPN)"])
        assertNull(values["Server protocol (ALPN)"])
        assertTrue(values.getValue("Cipher suite").contains("1301"))
        assertFalse(report.toString().contains("cdn.example"))
    }

    @Test fun fragmentedHandshakeAndTruncatedCapture() {
        val expected = tcp(record(client))
        for (cut in 1 until client.size) {
            val fragmented = record(client.copyOf(cut)) + record(client.copyOfRange(cut, client.size))
            assertEquals(expected.fields, tcp(fragmented).fields)
        }
        val bytes = record(client)
        for (cut in bytes.indices) assertTrue(tcp(bytes.copyOf(cut)).fields.isEmpty())
        assertTrue(tcp(bytes, name = "other.example").notes.first().contains("different"))
        assertFalse(tcp(bytes, name = "").notes.any { "inferred" in it })
    }

    @Test fun encryptedHelloExtensionDoesNotImplyVisibleNameIsTheDestination() {
        val message = hello(true, sni + ext(0xfe0d, octets(0, 1, 2)))
        val report = tcp(record(message))
        assertEquals("cdn.example", report.fields.toMap()["Outer name (SNI)"])
        assertEquals("Extension present", report.fields.toMap()["Encrypted ClientHello"])
        assertFalse(report.notes.any { "matches" in it })
        assertTrue(tcp(record(hello(true, sni + sni))).fields.isEmpty())
        assertTrue(tcp(record(hello(true, ext(0, octets(0xff, 0xff))))).fields.isEmpty())
    }

    @Test fun httpUsesTheFirstMessageAndReportsConflictingHosts() {
        val request = "GET /one HTTP/1.1\r\nhOSt: cdn.example:8080\r\nUser-Agent: Test\r\n\r\n"
        val reply = "HTTP/1.1 301 Moved\r\nLocation: /two\r\n\r\n"
        val report = tcp((request + request.replace("cdn", "new")).encodeToByteArray(), reply.encodeToByteArray())
        assertEquals("cdn.example:8080", report.fields.toMap()["HTTP Host"])
        assertTrue(report.notes.any { "matches" in it })
        assertEquals("Test", report.fields.toMap()["User agent"])
        assertEquals("/two", report.fields.toMap()["Location"])
        val conflict = tcp(request.replace("User-Agent", "Host").encodeToByteArray())
        assertFalse(conflict.fields.toMap().containsKey("HTTP Host"))
        assertTrue(conflict.notes.any { "more than one" in it })
        assertFalse(tcp(request.dropLast(2).encodeToByteArray()).fields.toMap().containsKey("HTTP Host"))
    }

    @Test fun quicRequiresAVersionAndCompleteConnectionIdentifiers() {
        val wire = octets(0xc1, 0, 0, 0, 1, 2, 0, 0x99, 0, 0)
        fun udp(bytes: ByteArray) = inspectTraffic(false, "udp", "other.example", bytes, byteArrayOf())
        assertEquals("0099", udp(wire).fields.toMap()["Destination ID"])
        assertTrue(udp(wire.copyOf(8)).fields.isEmpty())
        assertTrue(udp(wire.also { it[5] = 21 }).fields.isEmpty())
        assertTrue(udp(record(client)).fields.isEmpty())
    }

    @Test fun dnsRecordsPreserveCnameTtlAndSection() {
        val cname = octets(3) + "www".encodeToByteArray() + octets(0xc0, 16)
        val wire = response(2, 1, 1) + answer(5, cname) + answer(1, octets(192, 0, 2, 30)) +
            answer(2, cname) + answer(16, octets(2, 65, 66, 1, 67))
        val report = inspectDnsRecords(wire)
        assertTrue(report.notes.isEmpty())
        val fields = report.fields.toMap()
        assertEquals("cdn.example\nwww.example\nTTL 127 s", fields["Answer · CNAME"])
        assertTrue("192.0.2.30" in fields.getValue("Answer · A"))
        assertTrue("www.example" in fields.getValue("Authority · NS"))
        assertTrue("ABC" in fields.getValue("Additional · TXT"))
        for (cut in 1 until wire.size) assertTrue(inspectDnsRecords(wire.copyOf(cut)).notes.isNotEmpty())
    }

    @Test fun dnsHttpsRecordsKeepAddressHintsSeparate() {
        val data = octets(0, 1, 0) + ext(1, octets(2, 104, 51)) + ext(3, word(443)) +
            ext(4, octets(192, 0, 2, 22)) + ext(5, octets(1, 2, 3))
        val reply = inspectDnsRecords(response(1) + answer(65, data))
        val text = reply.fields.toMap().getValue("Answer · HTTPS")
        for (part in listOf("ALPN h3", "Port 443", "Address hints 192.0.2.22", "ECH configuration"))
            assertTrue(text, text.contains(part))
    }

    @Test fun dnsInvalidPointersAndLargeCountsAreBounded() {
        val base = response(1)
        val loop = base + octets(0xc0, base.size, 0, 1, 0, 1)
        assertTrue(inspectDnsRecords(loop).notes.single().contains("incomplete"))
        val many = (1..40).fold(response(40)) { acc, _ -> acc + answer(1, octets(10, 1, 1, 1)) }
        assertEquals(32, inspectDnsRecords(many).fields.size)
        assertTrue(inspectDnsRecords(response(65535)).fields.isEmpty())
        val invalid = response(2) + answer(1, octets(127)) + answer(12, octets(0xc0, 12))
        assertTrue(inspectDnsRecords(invalid).fields.last().second.contains("cdn.example"))
    }

    @Test fun malformedTrafficCannotClaimUnboundedFields() {
        val random = Random(54)
        val wire = record(client)
        repeat(500) {
            val changed = wire.clone().also { it[random.nextInt(it.size)] = random.nextInt(256).toByte() }
            assertTrue(tcp(changed).fields.size <= 10)
            val data = random.nextBytes(random.nextInt(256))
            val malformed = response(1) + answer(listOf(1, 16, 28, 65, 5, 12, 257, 6).random(random), data)
            assertTrue(inspectDnsRecords(malformed).fields.size <= 1)
        }
    }
}
