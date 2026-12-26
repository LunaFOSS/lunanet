package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class HexDataTest {
    @Test fun hexAndTextAtTheSamePositionSelectTheSameBytes() {
        val grid = HexLayout(8, 4, 19)
        assertEquals(8..15, grid.hit(1, 3))
        assertEquals(13..13, grid.hit(1, grid.hex + 5 * 3 + 1))
        assertEquals(13..13, grid.hit(1, grid.ascii + 5))
        assertEquals(18..18, grid.hit(2, grid.ascii + 6))
        assertEquals(16..18, grid.hit(2, 2))
    }

    @Test fun absoluteOffsetsAcceptDecimalAndHexBeyondFourGiB() {
        val base = 4294967296L
        assertEquals(3, parseBytePosition("0x100000003", base, 4))
        assertEquals(1, parseBytePosition("4294967297", base, 4))
        assertNull(parseBytePosition("0XFFFFFFFF", base, 4))
        assertNull(parseBytePosition("4294967300", base, 4))
        assertNull(parseBytePosition("18446744073709551616", base, 4))
    }

    @Test fun copyAcrossRowsPreservesOnlySelectedBytesAndUsesAbsoluteAddresses() {
        val data = "0123456789abcdefg".encodeToByteArray()
        val range = 6..16
        fun copied(type: ByteFormat) = data.copyAs(type, range, 65536L, 8)
        assertEquals("6789abcdefg", copied(ByteFormat.TEXT))
        assertEquals("36 37 38 39 61 62 63 64 65 66 67", copied(ByteFormat.HEX_BYTES))
        assertEquals("Njc4OWFiY2RlZmc=", copied(ByteFormat.BASE64))
        val rows = requireNotNull(copied(ByteFormat.ROWS)).lines()
        assertTrue(rows.first().startsWith("10006  36 37"))
        assertTrue(rows.last().startsWith("1000e  65 66 67"))
        assertTrue(rows.last().endsWith(" efg"))
        assertNull(byteArrayOf(0xff.toByte()).copyAs(ByteFormat.TEXT, 0..0, 0, 8))
        val huge = ByteArray(512 * 1024)
        for (type in ByteFormat.entries) assertNull(huge.copyAs(type, huge.indices, 0, 8))
    }

    @Test fun searchFindsOverlapsAcrossRowsAndWrapsBothWays() = runBlocking {
        val data = "1234567aaaab".encodeToByteArray()
        val matches = data.findBytes(requireNotNull(bytePattern("61 61 61", true)))
        assertEquals(2, matches.count)
        assertEquals(7..9, matches.next(-1, true))
        assertEquals(8..10, matches.next(7, true))
        assertEquals(8..10, matches.next(7, false))
        assertEquals(7..9, matches.next(8, true))
        assertNull(data.findBytes("AAA".encodeToByteArray()).next(-1, true))
        assertNull(bytePattern("F", true))
        assertNull(bytePattern("tt", true))
        assertArrayEquals("Café".encodeToByteArray(), bytePattern("Café", false))
    }
}
