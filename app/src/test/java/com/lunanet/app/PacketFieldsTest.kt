package com.lunanet.app

import java.net.InetAddress
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

internal class PacketFieldsTest {
    private fun inspect(raw: ByteArray, remote: String = "192.0.2.17"): PacketInfo {
        val page = ByteArray(40) + raw + ByteArray(256)
        return PacketInfo(page, PacketSlice(0, 40, raw.size), remote)
    }

    @Test fun ipAndTcpOptionsShiftOffsetsWithoutIncludingPcapHeadersOrPadding() {
        val packet = ByteBuffer.allocate(55)
            .putInt(0x46000037).putInt(0).putInt(0x40060000)
            .putInt(0x0a000001).putInt(0xc0000211.toInt()).putInt(0)
            .putShort(12345).putShort(443).putInt(-1).putInt(1)
            .put(0x70).put(0x10).putShort(512).putInt(0)
            .putInt(0x020405b4).putInt(0x01030307).put(byteArrayOf(1, 2, 3)).array()
        val fields = inspect(packet).fields()
        assertEquals("12345", fields.fieldAt(24..24)?.value)
        assertEquals("4294967295", fields.fieldAt(28..31)?.value)
        assertEquals("1460 bytes", fields.fieldAt(44..47)?.value)
        assertEquals(49..51, fields.single { it.name == "Window scale shift" }.range)
        assertEquals(52..54, fields.single { it.name == "Payload" }.range)
        assertNull(fields.fieldAt(50..52))

        packet[45] = 0
        val malformed = inspect(packet).fields()
        assertEquals(44..51, malformed.single { it.name == "Invalid option length" }.range)
        assertEquals("Payload", malformed.fieldAt(52..54)?.name)
        packet[36] = 0x10
        assertFalse(inspect(packet).tcp)
    }

    @Test fun laterFragmentsDoNotInventTransportHeadersFromTheirPayload() {
        val bytes = ByteBuffer.allocate(56).putInt(0x60000000).putShort(16).put(44).put(64)
            .putLong(0).putLong(1).putLong(0).putLong(2)
            .put(17).put(0).putShort(8).putInt(17)
            .putShort(1234).putShort(53).putShort(8).putShort(0).array()
        val ip = InetAddress.getByAddress(bytes.copyOfRange(24, 40)).hostAddress!!
        val fragment = inspect(bytes, ip)
        assertFalse(fragment.udp)
        assertEquals(8, fragment.fragmentOffset)
        assertEquals("Fragment data", fragment.fields().fieldAt(48..55)?.name)
        bytes[43] = 0
        assertEquals("Destination port", inspect(bytes, ip).fields().fieldAt(50..51)?.name)

        val v4 = ByteBuffer.allocate(28).putInt(0x4500001c).putInt(1).putInt(0x40110000)
            .putInt(0x0a000001).putInt(0xc0000211.toInt()).put(bytes, 48, 8).array()
        assertFalse(inspect(v4).udp)
        v4[7] = 0
        v4[25] = 80
        assertFalse(inspect(v4).udp)
    }

    @Test fun compressedNamesDecodeWithinTheMessageButHighlightOnlyTheTransmittedBytes() {
        val reply = ByteBuffer.allocate(35).putShort(0x0123).putShort(0x8180.toShort())
            .putShort(1).putShort(1).putInt(0)
            .put(1).put('a'.code.toByte()).put(0).putShort(1).putShort(1)
            .putShort(0xc00c.toShort()).putShort(1).putShort(1).putInt(60).putShort(4)
            .putInt(0xc000022a.toInt()).array()
        val udp = ByteBuffer.allocate(63).putInt(0x4500003f).putInt(0).putInt(0x40110000)
            .putInt(0xc0000211.toInt()).putInt(0x0a000001)
            .putShort(53).putShort(1234).putShort(43).putShort(0).put(reply).array()
        val fields = inspect(udp).fields()
        assertEquals(40..42, fields.single { it.name == "Question name" }.range)
        assertEquals("a · TTL 60 s", fields.fieldAt(47..48)?.value)
        assertEquals(47..58, fields.fieldAt(47..48)?.range)
        assertEquals("192.0.2.42", fields.fieldAt(59..62)?.value)
        assertEquals("Payload", fields.fieldAt(28..62)?.name)
        udp[48] = 19 // Self-referential name.
        assertEquals("Payload", inspect(udp).fields().fieldAt(47..48)?.name)

        val tcp = ByteBuffer.allocate(77).putInt(0x4500004d).putInt(0).putInt(0x40060000)
            .putInt(0xc0000211.toInt()).putInt(0x0a000001)
            .putShort(53).putShort(1234).putLong(0).put(0x50).put(0x10).putShort(512).putInt(0)
            .putShort(35).put(reply).array()
        assertEquals("192.0.2.42", inspect(tcp).fields().fieldAt(73..76)?.value)
        tcp[41] = 39
        assertTrue(inspect(tcp).fields().none { it.layer == "DNS" })
    }
}
