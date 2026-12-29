package com.lunanet.app

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NetworkDatabaseTest {
    @get:Rule val directory = TemporaryFolder()
    private val country = NetworkDatabase.COUNTRY
    private val asn = NetworkDatabase.ASN

    private fun text(value: String): ByteArray {
        val bytes = value.encodeToByteArray()
        val prefix = if (bytes.size < 29) byteArrayOf((0x40 + bytes.size).toByte())
            else byteArrayOf(0x5d, (bytes.size - 29).toByte())
        return prefix + bytes
    }

    private fun uint(value: Int) = byteArrayOf(0xc4.toByte(), (value ushr 24).toByte(),
        (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())

    private fun map(vararg pairs: Pair<String, ByteArray>) = ByteArrayOutputStream().apply {
        write(0xe0 + pairs.size)
        for ((key, value) in pairs) { write(text(key)); write(value) }
    }.toByteArray()

    // Branch left to data and right to no result. For IPv6, reserve ::/96 for IPv4.
    private fun database(type: String, data: ByteArray, width: Int = 24, ipv6: Boolean = false): ByteArray {
        val count = if (ipv6) 97 else 1
        val tree = ByteArrayOutputStream()
        repeat(count) { index ->
            val left = if (index == count - 1) count + 16 else index + 1
            val right = if (index == 0 && ipv6) count + 16 else count
            tree.write(ByteArray(width / 4 - 1).also { it[width / 8 - 1] = left.toByte() })
            tree.write(right)
        }
        val marker = byteArrayOf(0xab.toByte(), 0xcd.toByte(), 0xef.toByte()) + "MaxMind.com".encodeToByteArray()
        return tree.toByteArray() + ByteArray(16) + data + marker + map(
            "binary_format_major_version" to uint(2), "node_count" to uint(count),
            "record_size" to uint(width), "ip_version" to uint(if (ipv6) 6 else 4),
            "database_type" to text(type), "build_epoch" to uint(1700000000),
            "languages" to (byteArrayOf(1, 4) + text("en")))
    }

    @Test fun readsIpv4CountryAndMissingBranches() {
        for (width in listOf(24, 28, 32)) {
            val data = map("country" to map("iso_code" to text("NL")))
            val bytes = database("DBIP-Country-Lite (compat=GeoLite2-Country)", data, width)
            country.install(directory.root, bytes.inputStream())
            val reader = Mmdb(country.file(directory.root), country)
            val result = reader.read(byteArrayOf(8, 0, 0, 1))
            assertEquals("NL", result.country)
            assertEquals("DB-IP.com", result.provider)
            assertEquals(bytes.size.toLong(), result.size)
            assertNull(reader.read(byteArrayOf(-1, 0, 0, 1)).country)
            assertNull(reader.read(ByteArray(16)).country)
        }
    }

    @Test fun importsGzipAndFollowsPointersForBothFamilies() {
        val name = "Example network organization from ASN data"
        val data = byteArrayOf(0x20, 2) + map("autonomous_system_number" to uint(4000000001L.toInt()),
            "autonomous_system_organization" to text(name))
        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write(database("GeoLite2-ASN", data, width = 28, ipv6 = true)) }
        asn.install(directory.root, gz.toByteArray().inputStream())
        val reader = Mmdb(asn.file(directory.root), asn)
        val ipv4 = reader.read(byteArrayOf(1, 1, 1, 1))
        val ipv6 = reader.read(ByteArray(16).also { it[0] = -128 })
        assertEquals(ipv4, ipv6)
        assertEquals("MaxMind", ipv4.provider)
        assertEquals(4000000001L, ipv4.asn)
        assertEquals(name, ipv4.organization)
        assertEquals(NetworkOwnerRecord(name, "4000000001"), reader.networkOwner(byteArrayOf(1, 1, 1, 1)))
        assertEquals(NetworkOwnerRecord("?", "?"), reader.networkOwner(byteArrayOf(-1, 0, 0, 1)))
        assertNull(reader.read(byteArrayOf(-1, 0, 0, 1)).asn)
        assertEquals(1, reader.prefixLength(byteArrayOf(1, 1, 1, 1)))
        assertNull(reader.prefixLength(byteArrayOf(-1, 0, 0, 1)))
        val operator = ReportSubject(HistoryField.OPERATOR, name)
        val number = ReportSubject(HistoryField.ASN, "AS4000000001")
        val suggestions = reader.explore(ReportSubject(HistoryField.OPERATOR, "EXAMPLE"), true) {}
        assertEquals(setOf(operator), suggestions.related)
        val networks = reader.explore(number, false) {}
        assertEquals(setOf(operator), networks.related)
        assertEquals("0.0.0.0/1", networks.ipv4.sample.single().cidr)
        assertEquals("8000::/1", networks.ipv6.sample.single().cidr)
        assertEquals(setOf(number), reader.explore(operator, false) {}.related)
        assertTrue(reader.explore(operator.copy(value = "Example"), false) {}.related.isEmpty())
    }

    @Test fun reverseSearchRejectsACycleOutsideTheImportProbe() {
        val data = map("autonomous_system_number" to uint(1))
        val bytes = database("GeoLite2-ASN", data).also { it[5] = 0 }
        asn.install(directory.root, bytes.inputStream())
        val reader = Mmdb(asn.file(directory.root), asn)
        assertThrows(IllegalArgumentException::class.java) {
            reader.searchNetworks({}, { true }) { _, _ -> }
        }
    }

    @Test fun cityLookupKeepsRegistrationSeparateAndReplacementDoesNotChangeOpenReaders() {
        fun number(value: Double) = byteArrayOf(0x68) + ByteBuffer.allocate(8).putDouble(value).array()
        fun named(value: String) = map("names" to map("en" to text(value)))
        val ip = byteArrayOf(1, 1, 1, 1)
        val city = database("GeoLite2-City", map(
            "country" to map("iso_code" to text("FR")),
            "registered_country" to map("iso_code" to text("NL")),
            "city" to named("Paris"),
            "subdivisions" to (byteArrayOf(1, 4) + named("Île-de-France")),
            "location" to map("latitude" to number(48.86), "longitude" to number(2.35),
                "accuracy_radius" to uint(20), "time_zone" to text("Europe/Paris"))))
        country.install(directory.root, city.inputStream())
        val reader = Mmdb(country.file(directory.root), country)
        val data = reader.read(ip)
        assertTrue(data.cityData)
        assertEquals("NL", data.registeredCountry)
        assertEquals("FR", data.country)
        assertEquals("Paris", data.city)
        assertEquals("Île-de-France", data.region)
        assertEquals(48.86, data.latitude)
        assertEquals(2.35, data.longitude)
        assertEquals(20L, data.radiusKm)
        assertEquals("Europe/Paris", data.timeZone)
        val newer = database("DBIP-Country", map("country" to map("iso_code" to text("DE"))))
        country.install(directory.root, newer.inputStream())
        assertEquals("FR", reader.country(ip))
        assertEquals("DE", Mmdb(country.file(directory.root), country).country(ip))
    }

    @Test fun invalidOrMismatchedFilesCannotReplaceExistingData() {
        val type = "GeoLite2-Country"
        val valid = database(type, map("country" to map("iso_code" to text("DE"))))
        country.install(directory.root, valid.inputStream())
        for (bad in listOf(
            valid.copyOfRange(0, valid.size - 1),
            database("GeoLite2-ASN", map()),
            database(type, byteArrayOf(0x20, 0)), // recursive pointer
            database(type, byteArrayOf(0x38, 127, 127, 127, 127)), // outside data section
            database(type, byteArrayOf(0x5f, -1, -1, -1)), // long string
            database(type, byteArrayOf(0xff.toByte(), -1, -1, -1)), // oversized map
        )) {
            assertThrows(Exception::class.java) { country.install(directory.root, bad.inputStream()) }
            assertArrayEquals(valid, country.file(directory.root).readBytes())
            assertEquals(1, directory.root.list()?.size)
        }
    }
}
