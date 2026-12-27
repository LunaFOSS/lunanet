package com.lunanet.app

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

internal class TlsInspectionTest : InspectionSamples() {
    // Self-signed test certificate for leaf.example. No private key is retained.
    private val der = Base64.getDecoder().decode(
        "MIIBmzCCAUKgAwIBAgIBKjAKBggqhkjOPQQDAjApMRUwEwYDVQQDDAxsZWFmLmV4" +
        "YW1wbGUxEDAOBgNVBAoMB0V4YW1wbGUwHhcNMjYxMjI3MDQ0MTIxWhcNMjcxMjI3" +
        "MDQ0MTIxWjApMRUwEwYDVQQDDAxsZWFmLmV4YW1wbGUxEDAOBgNVBAoMB0V4YW1w" +
        "bGUwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAATkWY0y/ldT7kp3NfzN8VWrIgDd" +
        "4oLLMTZY9izzoEueQALP6yQBx5khAzlhAfVirAAhIVaXpeMeTXovhahXYL5Yo1sw" +
        "WTAdBgNVHQ4EFgQUrKy4M3mIus/n2Gcta0ULPmZMEn4wDwYDVR0TAQH/BAUwAwEB" +
        "/zAnBgNVHREEIDAeggxsZWFmLmV4YW1wbGWCDioubGVhZi5leGFtcGxlMAoGCCqG" +
        "SM49BAMCA0cAMEQCIGvWU7kLx/Y0ovbJ1rrGxNCD8z6o5rqnCTS9sXWuI84hAiBk" +
        "/c/OX2yo1stcC/wqI7pBH4WSQt8Nc5uLeyBTtFDsug=="
    )

    private fun longVector(bytes: ByteArray) = octets(bytes.size shr 16) + vector(bytes)
    private fun certificates(vararg certs: ByteArray) = octets(11) + longVector(longVector(
        certs.fold(byteArrayOf()) { all, cert -> all + longVector(cert) }
    ))

    private val alpn = ext(16, vector(octets(2, 104, 50)))
    private val prefix = octets(3, 3) + ByteArray(32) + octets(0)
    private val tls12 = octets(2) + longVector(prefix + word(0xc02b) + octets(0) + vector(alpn))
    private val changeCipher = octets(20, 3, 3, 0, 1, 1)
    private fun inspect(reply: ByteArray, sent: ByteArray = record(client)) =
        inspectTraffic(false, "tcp", "cdn.example", sent, reply)

    private fun ProtocolDetails.section(title: String) = sections.single { it.title == title }

    @Test fun listsOffersInOrderAndKeepsUnknownCodesWithoutExposingExtensionContents() {
        val suites = word(0x4a4a) + word(0x1301) + word(0xc02b) + word(0xdead)
        val extensions = sni + alpn + ext(0xface, "secret".encodeToByteArray()) + ext(0xeaea, octets(0))
        val offer = octets(1) + longVector(prefix + vector(suites) + octets(1, 0) + vector(extensions))
        val report = inspect(record(tls12), record(offer))
        assertEquals(listOf("GREASE (0x4a4a)", "TLS_AES_128_GCM_SHA256 (0x1301)",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 (0xc02b)", "0xdead"),
            report.section("Cipher suites offered").fields.single().second.lines())
        val visible = report.section("Client extensions").fields.single().second
        assertTrue("server_name (0x0000)" in visible && "0xface · 6 B" in visible && "GREASE (0xeaea)" in visible)
        assertFalse("secret" in visible)
        val chosen = report.fields.toMap()
        assertEquals("TLS 1.2", chosen["Server version"])
        assertEquals("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 (0xc02b)", chosen["Cipher suite"])
        assertEquals("h2", chosen["Server protocol (ALPN)"])
        assertTrue("0x0010" in report.section("Server extensions").fields.single().second)
    }

    @Test fun keepsWholeCertificatesWhenAChainSpansRecordsAndTheCaptureEndsMidChain() {
        val wire = certificates(der, der)
        val split = record(tls12 + wire.copyOf(2)) + record(wire.copyOfRange(2, 97)) +
            record(wire.copyOfRange(97, wire.size))
        val report = inspect(split.copyOf(split.size - 1))
        val leaf = report.section("Server certificate 1")
        val values = leaf.fields.toMap()
        assertTrue("CN=leaf.example" in values.getValue("Subject"))
        assertTrue("O=Example" in values.getValue("Issuer"))
        assertEquals("leaf.example\n*.leaf.example", values["DNS names and IP addresses"])
        assertEquals("2027-12-27T04:41:21Z", values["Valid until"])
        assertEquals("e2:36:26:19:ae:2f:68:8f:1b:88:05:01:b0:e1:2f:64:56:6f:1a:69:ca:02:a2:d0:b0:d9:5e:12:94:a6:04:b6",
            values["SHA-256 fingerprint"])
        assertFalse(leaf.toString().contains("leaf.example"))
        assertTrue(report.notes.any { "chain is incomplete" in it })
        assertFalse(report.sections.any { it.title == "Server certificate 2" })
        val full = inspect(split, record(client) + record(certificates(der)))
        assertEquals(leaf.fields, full.section("Server certificate 2").fields)
        assertEquals(leaf.fields, full.section("Client certificate 1").fields)
        assertFalse(full.notes.any { "incomplete" in it })
    }

    @Test fun ciphertextAndDataBeyondChangeCipherSpecCannotSupplyCertificateDetails() {
        val message = certificates(der)
        for (received in listOf(record(server + message), record(tls12) + changeCipher + record(message),
            record(tls12) + octets(23, 3, 3) + vector(message) + record(message))) {
            assertFalse(inspect(received).sections.any { it.title.contains("certificate") })
        }
        assertTrue(inspect(record(server)).notes.any { "encrypts certificates" in it })
    }

    @Test fun skipsAnOversizedEntryAcrossRecordBoundariesAndLimitsLongChains() {
        val chain = certificates(ByteArray(128 * 1024 + 1), *Array(8) { der })
        val bytes = tls12 + chain
        val records = java.io.ByteArrayOutputStream()
        for (start in bytes.indices step 16384) {
            records.write(record(bytes.copyOfRange(start, minOf(start + 16384, bytes.size))))
        }
        val report = inspect(records.toByteArray())
        assertTrue(report.notes.any { "128 KiB" in it })
        assertTrue(report.notes.any { "first 8 certificates" in it })
        val titles = report.sections.map { it.title }.filter { "certificate" in it }
        assertEquals((2..8).map { "Server certificate $it" }, titles)
    }

    @Test fun malformedCertificateOrLengthCannotEraseAReadableHelloOrInventAChain() {
        for (message in listOf(certificates(der + octets(0)), certificates(octets(0x30, 0xff)),
            octets(11, 255, 255, 255, 255, 255, 252, 255, 255, 255), certificates(der).apply { this[6]++ })) {
            val report = inspect(record(tls12 + message))
            assertEquals("h2", report.fields.toMap()["Server protocol (ALPN)"])
            assertTrue(report.notes.any { "certificate" in it })
            assertFalse(report.sections.any { "certificate" in it.title })
        }
    }

    @Test fun retryIsNotAFinalServerSelection() {
        val random = ("cf21ad74e59a6111be1d8c021e65b891c2a211167abb8c5e079e09e2c8a8339c")
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val retry = server.clone().apply { random.copyInto(this, 6) }
        val partial = inspect(record(retry))
        assertNull(partial.fields.toMap()["Cipher suite"])
        assertTrue(partial.notes.any { "another ClientHello" in it })
        for (between in listOf(changeCipher, byteArrayOf())) {
            val complete = inspect(record(retry) + between + record(server))
            assertEquals("TLS 1.3", complete.fields.toMap()["Server version"])
            assertTrue(complete.sections.any { it.title == "HelloRetryRequest extensions" })
        }
    }

    @Test fun limitsOnlyDisplayedEntriesAndStillRecognizesLateEch() {
        val extensions = (1..70).fold(sni) { all, i -> all + ext(0x2000 + i, byteArrayOf()) } +
            ext(0xfe0d, octets(0, 1, 2))
        val suites = ByteArray(2 * 200)
        val request = octets(1) + longVector(prefix + vector(suites) + octets(1, 0) + vector(extensions))
        val report = inspect(byteArrayOf(), record(request))
        assertEquals("cdn.example", report.fields.toMap()["Outer name (SNI)"])
        assertFalse(report.notes.any { "matches" in it })
        assertEquals("First 64 of 72", report.section("Client extensions").summary)
        assertEquals("First 128 of 200", report.section("Cipher suites offered").summary)
    }
}
