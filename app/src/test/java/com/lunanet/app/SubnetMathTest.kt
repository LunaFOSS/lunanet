package com.lunanet.app

import java.math.BigInteger
import java.math.BigInteger.ONE
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class SubnetMathTest {
    private fun subnet(text: String) = requireNotNull(Subnet.parse(text))
    private fun ip(text: String) = requireNotNull(SubnetIp.parse(text))

    @Test fun masksAndHostBitsStillIdentifyTheSameNetwork() {
        val prefix = subnet("192.0.2.57/255.255.255.224")
        assertEquals("192.0.2.32/27", prefix.cidr)
        assertEquals("192.0.2.63", prefix.last.address)
        assertEquals("0.0.0.31", prefix.wildcard.address)
        val ends = subnet("192.0.2.63/31")
        assertEquals(BigInteger.valueOf(2), ends.count)
        assertTrue(ends.overlaps(prefix))
        assertTrue(prefix.overlaps(subnet("192.0.2.63")))
        assertFalse(prefix.overlaps(subnet("192.0.2.64/26")))
        assertFalse(prefix.overlaps(subnet("::/0")))
        assertEquals("0.0.0.0/0", subnet("203.0.113.90/0").cidr)
    }

    @Test fun ipv6UsesAll128BitsAndCompressesTheFirstLongestZeroRun() {
        val network = subnet("2001:db8:0:0:1:0:0:2/64")
        assertEquals("2001:db8::1:0:0:2", network.ip.address)
        assertEquals("2001:db8::/64", network.cidr)
        assertEquals("2001:db8::ffff:ffff:ffff:ffff", network.last.address)
        assertEquals("18446744073709551616", network.count.toString())
        assertTrue(network.overlaps(subnet("2001:db8::4/ffff:ffff:ffff:ffff:ffff::")))
        assertFalse(network.overlaps(subnet("2001:db8:0:1::/64")))
        assertEquals("::ffff:c000:200/120", subnet("::ffff:192.0.2.1/120").cidr)
    }

    @Test fun conversionsPreserveTheFamilyAndUnsignedValues() {
        for (text in listOf("0.0.0.0", "192.0.2.1", "::", "::1", "ff02::1", "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff")) {
            val address = ip(text)
            for (format in AddressFormat.entries)
                assertEquals(address, SubnetIp.parse(address.formatted(format), format, address.bits))
            assertEquals(address, ip(address.expanded))
        }
        assertEquals("0xc0000201", ip("192.0.2.1").formatted(AddressFormat.HEX))
        assertEquals("192.0.2.1", SubnetIp.parse("3221225985", AddressFormat.INTEGER)?.address)
    }

    @Test fun malformedAndOverflowingValuesCannotSilentlyBecomeAnotherRange() {
        for (value in listOf("example.org", "127.1", "192.0.2.010", "192.0.2.2/33", "2001:db8::/129",
                "::1/-1", "::/64/64", "::/abcd::", "0.0.0.0/255.254.255.0", "192.0.2.1/ffff::", "::1/")) {
            assertNull(value, Subnet.parse(value))
        }
        assertNull(SubnetIp.parse("4294967296", AddressFormat.INTEGER))
        assertNull(SubnetIp.parse("-1", AddressFormat.INTEGER))
        assertNull(SubnetIp.parse("1".repeat(129), AddressFormat.BINARY, 128))
        assertNull(SubnetIp.parse("0x", AddressFormat.HEX, 128))
        assertNull(SubnetIp.parse("1002", AddressFormat.BINARY))
    }

    @Test fun rangeCoverHonorsBothEndpointsAndCoalescesAlignedBlocks() {
        val first = ip("192.0.2.5")
        assertEquals(listOf("192.0.2.5/32", "192.0.2.6/31", "192.0.2.8/30", "192.0.2.12/32"),
            rangePrefixes(first, ip("192.0.2.12")))
        assertEquals(listOf("0.0.0.0/0"), rangePrefixes(ip("0.0.0.0"), ip("255.255.255.255")))
        val whole = subnet("::/0")
        assertEquals(listOf("::/0"), rangePrefixes(whole.first, whole.last))
        assertEquals(listOf("::1/128"), rangePrefixes(ip("::1"), ip("::1")))
        val almostAll = rangePrefixes(ip("::1"), ip("ffff:ffff:ffff:ffff:ffff:ffff:ffff:fffe")).map(::subnet)
        assertEquals(254, almostAll.size)
        assertEquals(ONE, almostAll.first().first.value)
        almostAll.zipWithNext().forEach { (a, b) -> assertEquals(a.last.value + ONE, b.first.value) }
        assertEquals(whole.last.value - ONE, almostAll.last().last.value)
    }
}
