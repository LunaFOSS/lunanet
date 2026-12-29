package com.lunanet.app

import android.net.InetAddresses
import java.math.BigInteger
import java.math.BigInteger.ONE

internal enum class AddressFormat(val title: String, val radix: Int) {
    IP("IP address", 0), INTEGER("Unsigned integer", 10), HEX("Hexadecimal", 16), BINARY("Binary", 2)
}

// Keep the family even for small integers. For example, 1 can mean either 0.0.0.1 or ::1.
internal data class SubnetIp(val bits: Int, val value: BigInteger) {
    init {
        require((bits == 32 || bits == 128) && value.signum() >= 0 && value.bitLength() <= bits)
    }

    val family get() = if (bits == 32) "IPv4" else "IPv6"
    private val hex get() = value.toString(16).padStart(bits / 4, '0')
    val expanded get() = if (bits == 32) address else hex.chunked(4).joinToString(":")
    val address get() = if (bits == 32) hex.chunked(2).joinToString(".") { it.toInt(16).toString() }
        else compressIpv6(hex)

    fun formatted(format: AddressFormat): String = when (format) {
        AddressFormat.IP -> address
        AddressFormat.INTEGER -> value.toString()
        AddressFormat.HEX -> "0x$hex"
        AddressFormat.BINARY -> value.toString(2).padStart(bits, '0').chunked(8).joinToString(" ")
    }

    companion object {
        fun parse(input: String, format: AddressFormat = AddressFormat.IP, bits: Int = 32): SubnetIp? {
            val raw = input.trim()
            if (raw.isEmpty() || raw.length > 200) return null
            val digits = when (format) {
                AddressFormat.IP -> return literal(raw)
                AddressFormat.INTEGER -> raw
                AddressFormat.HEX -> raw.lowercase().removePrefix("0x").replace(" ", "")
                AddressFormat.BINARY -> raw.lowercase().removePrefix("0b").replace(" ", "")
            }
            if (digits.isEmpty() || digits.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
            val value = digits.toBigIntegerOrNull(format.radix) ?: return null
            return if (value.bitLength() > bits) null else SubnetIp(bits, value)
        }

        private fun literal(raw: String): SubnetIp? {
            if (raw.length > 45 || raw.any { it !in "0123456789abcdefABCDEF:." }) return null
            if ('.' in raw) {
                val octets = raw.substringAfterLast(':').split('.')
                if (octets.size != 4 || octets.any { it.toIntOrNull()?.toString() != it }) return null
            } else if (':' !in raw) return null
            val bytes = try { InetAddresses.parseNumericAddress(raw).address }
                catch (_: IllegalArgumentException) { return null }
            val value = BigInteger(1, bytes)
            // Android can return a four-byte address for an IPv4-mapped IPv6 literal.
            return if (bytes.size == 4 && ':' in raw) SubnetIp(128, BigInteger.valueOf(0xffff).shiftLeft(32) + value)
                else SubnetIp(bytes.size * 8, value)
        }
    }
}

private fun compressIpv6(hex: String): String {
    val parts = hex.chunked(4).map { it.trimStart('0').ifEmpty { "0" } }
    var first = -1
    var longest = 1
    var run = 0
    for ((index, part) in parts.withIndex()) {
        run = if (part == "0") run + 1 else 0
        if (run > longest) {
            first = index - run + 1
            longest = run
        }
    }
    return if (first < 0) parts.joinToString(":")
        else parts.take(first).joinToString(":") + "::" + parts.drop(first + longest).joinToString(":")
}

internal data class Subnet(val ip: SubnetIp, val prefix: Int) {
    init { require(prefix in 0..ip.bits) }

    val count: BigInteger = ONE.shiftLeft(ip.bits - prefix)
    val wildcard = SubnetIp(ip.bits, count - ONE)
    val mask = SubnetIp(ip.bits, ONE.shiftLeft(ip.bits) - count)
    val first = SubnetIp(ip.bits, ip.value.and(mask.value))
    val last = SubnetIp(ip.bits, first.value + wildcard.value)
    val cidr get() = "${first.address}/$prefix"

    fun overlaps(other: Subnet) = ip.bits == other.ip.bits && first.value <= other.last.value && other.first.value <= last.value

    companion object {
        fun parse(input: String): Subnet? {
            val ip = SubnetIp.parse(input.substringBefore('/')) ?: return null
            if ('/' !in input) return Subnet(ip, ip.bits)
            val suffix = input.substringAfter('/').trim()
            if (suffix.isEmpty()) return null
            if (suffix.all { it in '0'..'9' }) {
                val bits = suffix.toIntOrNull()?.takeIf { it in 0..ip.bits } ?: return null
                return Subnet(ip, bits)
            }
            val mask = SubnetIp.parse(suffix) ?: return null
            if (mask.bits != ip.bits) return null
            return Subnet(ip, mask.value.bitCount()).takeIf { it.mask == mask }
        }
    }
}

// Take the largest aligned block that fits. Even an IPv6 range spanning
// most of the address space takes at most two blocks per prefix length.
internal fun rangePrefixes(first: SubnetIp, last: SubnetIp): List<String> {
    require(first.bits == last.bits && first.value <= last.value)
    return buildList {
        var start = first.value
        while (start <= last.value) {
            val aligned = if (start.signum() == 0) first.bits else start.lowestSetBit
            val remaining = last.value - start + ONE
            val hostBits = minOf(aligned, remaining.bitLength() - 1)
            add("${SubnetIp(first.bits, start).address}/${first.bits - hostBits}")
            start += ONE.shiftLeft(hostBits)
        }
    }
}
