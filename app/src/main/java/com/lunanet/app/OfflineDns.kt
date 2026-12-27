package com.lunanet.app

import java.net.InetAddress
import java.nio.ByteBuffer

internal data class CapturedQuestion(val id: Int, val name: String, val type: Int)

internal class CapturedDns(
    val question: CapturedQuestion,
    val code: String = "",
    val result: String = "",
    val answers: List<String> = emptyList(),
    val ttlSeconds: Int = 0,
) {
    val reply get() = code.isNotEmpty()
}

private val replyCodes = listOf("NOERROR", "FORMERR", "SERVFAIL", "NXDOMAIN", "NOTIMP", "REFUSED",
    "YXDOMAIN", "YXRRSET", "NXRRSET", "NOTAUTH", "NOTZONE", "DSOTYPENI", null, null, null, null,
    "BADVERS", "BADKEY", "BADTIME", "BADMODE", "BADNAME", "BADALG", "BADTRUNC", "BADCOOKIE")

// Keep pointers relative to the DNS message, including when it follows a TCP length field.
internal fun PacketInfo.capturedDns(): CapturedDns? {
    if (more || ipSize > slice.size || srcPort != 53 && dstPort != 53) return null
    val payload = dataStart ?: return null
    if (tcp && (dataEnd - payload < 2 || u16(payload) != dataEnd - payload - 2)) return null
    val wire = bytes(if (tcp) payload + 2 else payload, dataEnd)
    return readWire { wire.questionAndAnswers() }
}

private fun ByteBuffer.questionAndAnswers(): CapturedDns {
    val id = u16()
    val flags = u16()
    require(flags and 0x7800 == 0 && u16() == 1)
    val answers = u16()
    val authority = u16()
    val extra = u16()
    val name = dnsName().lowercase()
    val question = CapturedQuestion(id, name, u16())
    require(name.length <= 253 && u16() == 1)
    if (flags and 0x8000 == 0) return CapturedDns(question)

    val aliases = mutableMapOf<String, String>()
    val records = mutableMapOf<String, MutableList<String>>()
    var code = flags and 15
    var ttl = 300
    var referral = false
    var negative = false
    require(answers + authority + extra <= 128)
    repeat(answers + authority + extra) { index ->
        val owner = dnsName().lowercase()
        val type = u16()
        val family = u16()
        val seconds = int
        val data = takeBytes(u16())
        when {
            index >= answers + authority -> if (type == 41) code = code or ((seconds ushr 24) shl 4)
            family != 1 -> Unit
            index >= answers -> when (type) {
                2 -> referral = true
                6 -> negative = true
            }
            type == question.type || question.type == 255 -> {
                val ips = records.getOrPut(owner) { mutableListOf() }
                if (type == 1 || type == 28) {
                    ttl = minOf(ttl, seconds)
                    if (ips.size < 16) ips += requireNotNull(data.recordValue(type))
                }
            }
            type == 5 -> {
                aliases[owner] = requireNotNull(data.recordValue(type)).lowercase()
                ttl = minOf(ttl, seconds)
            }
        }
    }
    // Ignore unrelated answers and glue. Only the terminal RRset for this
    // question can explain a later address, regardless of answer order.
    var terminal = name
    for (i in 0 until aliases.size) {
        terminal = aliases[terminal] ?: break
    }
    val codeName = replyCodes.getOrNull(code) ?: "RCODE $code"
    val ips = records[terminal]
    val result = when {
        flags and 0x200 != 0 -> "TRUNCATED"
        code > 5 -> "OTHER_ERROR"
        code != 0 -> codeName
        ips != null -> "NOERROR"
        negative -> "NODATA"
        referral -> "REFERRAL"
        answers == 0 -> "NODATA"
        else -> "OTHER_RESPONSE"
    }
    return CapturedDns(question, codeName, result,
        if (result == "NOERROR") ips.orEmpty().distinct() else emptyList(), ttl)
}

internal class OfflineDns {
    private data class Key(val iface: Int, val client: InetAddress, val ip: String)
    internal class Match(val flow: Int, val name: String, val micros: Long, val expires: Long, val ambiguousUntil: Long)
    private val hints = linkedMapOf<Key, Match>()
    private var remaining = 32_768

    fun remember(iface: Int, client: InetAddress, index: Int, time: Long?, dns: CapturedDns): List<String> {
        if (remaining == 0) return emptyList()
        val answers = dns.answers.take(remaining)
        remaining -= answers.size
        // Once we stop tracking answers, new names may invalidate any old match.
        if (remaining == 0) {
            hints.clear()
            return answers
        }
        for (ip in answers) {
            val key = Key(iface, client, ip)
            val prior = hints.remove(key)
            if (time == null || dns.ttlSeconds <= 0) continue
            val expires = time + dns.ttlSeconds * 1_000_000L
            val ambiguous = when {
                prior == null -> Long.MIN_VALUE
                prior.name == dns.question.name -> prior.ambiguousUntil
                else -> maxOf(prior.ambiguousUntil, prior.expires)
            }
            hints[key] = Match(index, dns.question.name, time, expires, ambiguous)
            if (hints.size > 4_096) hints.remove(hints.keys.first())
        }
        return answers
    }

    fun lookup(iface: Int, client: InetAddress, peer: InetAddress, time: Long?): Match? {
        if (time == null || hints.isEmpty()) return null
        val match = hints[Key(iface, client, peer.hostAddress ?: return null)] ?: return null
        return match.takeIf { time in it.micros until it.expires && time >= it.ambiguousUntil }
    }
}
