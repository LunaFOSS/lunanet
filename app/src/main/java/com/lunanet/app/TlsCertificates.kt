package com.lunanet.app

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.coroutines.cancellation.CancellationException

private const val MAX_CERTIFICATES = 8
private const val MAX_CERTIFICATE_BYTES = 128 * 1024

// RFC 5246 §7.4.2. Each certificate has its own 24-bit length. A truncated
// chain can still contain a complete leaf, even in the last partial record.
internal fun ProtocolDetails.readCertificates(messages: ByteBuffer, peer: String) {
    if (!messages.hasRemaining() || messages.u8() != 11) return
    val complete = readWire {
        val length = messages.u24()
        val available = minOf(length, messages.remaining())
        val chain = messages.takeBytes(available)
        require(chain.u24() == length - 3)
        var index = 0
        while (chain.hasRemaining()) {
            if (index >= MAX_CERTIFICATES) {
                notes += "Showing the first $MAX_CERTIFICATES certificates from the ${peer.lowercase()}."
                return
            }
            val size = chain.u24()
            val data = chain.takeBytes(size)
            val title = "$peer certificate ${++index}"
            if (size > MAX_CERTIFICATE_BYTES) {
                notes += "$title exceeds the 128 KiB inspection limit."
                continue
            }
            val cert = certificateDetails(title, ByteArray(size).also { data.get(it) })
            if (cert == null) notes += "$title couldn’t be read."
            else sections += cert
        }
        available == length
    }
    if (complete != true) notes += "$peer certificate chain is incomplete or unreadable."
}

private fun certificateDetails(title: String, bytes: ByteArray): ProtocolSection? {
    if (bytes.firstOrNull()?.toInt() != 0x30) return null
    return try {
        val source = ByteArrayInputStream(bytes)
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(source) as X509Certificate
        if (source.available() != 0) return null
        val subject = certificate.subjectX500Principal.name.visible()
        val names = certificate.subjectAlternativeNames.orEmpty().asSequence()
            .filter { it.firstOrNull() == 2 || it.firstOrNull() == 7 }
            .mapNotNull { it.getOrNull(1) as? String }
            .map { it.visible() }
            .joinToString("\n", limit = 24)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val fields = buildList {
            if (subject.isNotBlank()) add("Subject" to subject)
            if (names.isNotBlank()) add("DNS names and IP addresses" to names)
            add("Issuer" to certificate.issuerX500Principal.name.visible())
            add("Valid from" to certificate.notBefore.toInstant().toString())
            add("Valid until" to certificate.notAfter.toInstant().toString())
            add("Serial number (hex)" to certificate.serialNumber.toString(16).visible())
            add("Signature algorithm" to certificate.sigAlgName.visible())
            add("SHA-256 fingerprint" to digest.joinToString(":") { (it.toInt() and 255).toString(16).padStart(2, '0') })
        }
        ProtocolSection(title, "Captured X.509 · Trust unchecked", fields)
    } catch (e: CancellationException) {
        throw e
    } catch (_: CertificateException) {
        null
    } catch (_: RuntimeException) {
        // Providers can reject malformed ASN.1 while reading individual fields.
        null
    }
}

private fun String.visible() = buildString {
    for (c in this@visible.take(512)) append(if (c.isISOControl() || c.category == CharCategory.FORMAT) '�' else c)
    if (this@visible.length > 512) append('…')
}
